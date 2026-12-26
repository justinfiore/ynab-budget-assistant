#!/usr/bin/env python3
"""Machine-readable, non-interactive adapter for amazon-orders history."""
import argparse
import base64
import datetime as dt
import getpass
import importlib
import importlib.metadata
import json
import logging
import os
import re
import hashlib
import stat
import tempfile
import time
from decimal import Decimal, InvalidOperation
import sys
from urllib.parse import parse_qs, urljoin, urlsplit

SCHEMA_VERSION = 4
LOGIN_REQUIRED_EXIT_CODE = 3
TRANSACTION_LOAD_FAILURE_EXIT_CODE = 4
ADJUSTMENTS = {
    "shipping_total": "shipping", "free_shipping": "discount",
    "promotion_applied": "discount", "coupon_savings": "discount",
    "subscription_discount": "discount", "multibuy_discount": "discount",
    "amazon_discount": "discount", "estimated_tax": "tax", "gift_wrap": "fee",
}


class TransactionLoadFailure(Exception):
    """The transactions refresh-required page persisted after one refresh."""


class RetrievalLimitExceeded(ValueError):
    """A retrieval budget was exhausted; no partial result may qualify."""


class CaptureStopped(ValueError):
    """A bounded payment traversal stopped without proving history coverage."""

    def __init__(self, reason):
        self.reason = reason
        super().__init__(reason)


class RawPaymentCache:
    """Owner-only, source-dated JSON rows; never authoritative payment evidence."""
    LIMIT = 32 * 1024 * 1024

    def __init__(self, path, config_path, config, retention_days, account_only=False):
        if retention_days <= 0:
            raise ValueError('Invalid raw cache retention')
        self.path = os.path.abspath(path)
        self.config = config
        self.retention_days = retention_days
        self.scope = hashlib.sha256(json.dumps([os.path.realpath(config_path),
            os.path.realpath(os.path.expanduser(config.cookie_jar_path)), config.constants.BASE_URL,
            account_only], separators=(',', ':')).encode()).hexdigest()

    def access(self, incoming=None):
        import fcntl

        def opened(path, flags):
            fd = os.open(path, flags | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077 or info.st_nlink != 1:
                os.close(fd)
                raise ValueError('Unsafe raw cache file')
            return fd

        if incoming is not None:
            os.makedirs(os.path.dirname(self.path), mode=0o700, exist_ok=True)
        lock = opened(self.path + '.lock', os.O_RDONLY if incoming is None else os.O_RDWR | os.O_CREAT)
        temporary = None
        try:
            fcntl.lockf(lock, (fcntl.LOCK_SH if incoming is None else fcntl.LOCK_EX) | fcntl.LOCK_NB)
            document = dict(version=1, scope=self.scope, records={})
            try:
                fd = opened(self.path, os.O_RDONLY)
            except FileNotFoundError:
                if incoming is None:
                    raise
            else:
                with os.fdopen(fd, 'rb') as stream:
                    content = stream.read(self.LIMIT + 1)
                if len(content) > self.LIMIT:
                    raise ValueError('Raw cache size limit')
                document = json.loads(content)
            if (not isinstance(document, dict) or set(document) != {'version', 'scope', 'records'} or
                    document['version'] != 1 or document['scope'] != self.scope or
                    not isinstance(document['records'], dict) or len(document['records']) > 4000):
                raise ValueError('Incompatible raw cache')
            today = dt.datetime.now(dt.timezone.utc).date()
            cutoff = today - dt.timedelta(days=self.retention_days)
            retained = {}
            for key, record in document['records'].items():
                if (not isinstance(record, dict) or set(record) != {'source_date', 'row', 'multiplicity'} or
                        not isinstance(record['row'], dict) or type(record['multiplicity']) is not int or
                        not 1 <= record['multiplicity'] <= 1000 or
                        key != hashlib.sha256(json.dumps(record['row'], sort_keys=True, separators=(',', ':')).encode()).hexdigest()):
                    raise ValueError('Invalid raw cache record')
                date = dt.date.fromisoformat(record['source_date'])
                if cutoff < date <= today:
                    retained[key] = record
            if incoming is not None:
                if not isinstance(incoming, list) or len(incoming) > 1000:
                    raise ValueError('Invalid raw payment rows')
                counts = {}
                for row in incoming:
                    if not isinstance(row, dict):
                        continue
                    try:
                        date = date_value(self.config.constants.parse_date(row.get('formattedDate')))
                    except Exception:
                        date = None
                    if not date or not cutoff < date <= today:
                        continue
                    key = hashlib.sha256(json.dumps(row, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
                    counts[key] = counts.get(key, 0) + 1
                    retained[key] = dict(source_date=str(date), row=row,
                        multiplicity=max(counts[key], retained.get(key, {}).get('multiplicity', 0)))
                document['records'] = retained
                content = json.dumps(document, separators=(',', ':')).encode()
                if sum(record['multiplicity'] for record in retained.values()) > 1000 or len(content) > self.LIMIT:
                    raise ValueError('Raw cache size limit')
                fd, temporary = tempfile.mkstemp(prefix='.amazon-raw-', dir=os.path.dirname(self.path))
                with os.fdopen(fd, 'wb') as stream:
                    stream.write(content)
                    stream.flush()
                    os.fsync(stream.fileno())
                os.replace(temporary, self.path)
                temporary = None
            if sum(record['multiplicity'] for record in retained.values()) > 1000:
                raise ValueError('Raw cache row limit')
            return [record['row'] for record in retained.values() for _ in range(record['multiplicity'])]
        finally:
            if temporary is not None:
                os.unlink(temporary)
            os.close(lock)


class PaymentCapture:
    """Account-local observations, never authoritative events or raw response data."""

    def __init__(self, days, mode="history", requested=True, timeout=300, ledger_failure_limit=5):
        self.ledger_failure_limit = ledger_failure_limit
        self.deadline = time.monotonic() + max(0, timeout - min(5, timeout / 5))
        self.observations = {}
        self.histories = {}
        self.events = {}
        self.acquisition = {source: dict(successful=False, failure='none', stage='not_requested')
                            for source in ('orders', 'payments')}
        self.data = dict(mode=mode, requested_start=str(dt.date.today() - dt.timedelta(days=days + 14)),
                         requested_end=str(dt.date.today()), observed_start=None, observed_end=None,
                         page_count=0, validated_rows=0, rejected_rows=0, coverage="unknown",
                         order_ledgers_complete=False, terminal_stage="not_requested",
                         stop_reason="not_requested", health="unavailable" if requested else "not_requested")

    def cache_raw(self, rows):
        if getattr(self, 'raw_cache', None) is None:
            return
        try:
            self.raw_cache.access(rows)
        except Exception:
            # Diagnostic storage must not prevent independent acquisition. Leave
            # unsafe/incompatible files untouched and stop recording for this run.
            self.raw_cache = None
            print('Amazon raw payment cache unavailable; continuing retrieval without raw recording.', file=sys.stderr)

    def check_deadline(self):
        if time.monotonic() >= self.deadline:
            raise CaptureStopped("time_budget")

    def retain(self, rows, history, stage):
        counts = {}
        for row in rows:
            key = json.dumps(row, sort_keys=True, separators=(",", ":"))
            counts[key] = counts.get(key, 0) + 1
        if len(self.observations.keys() | counts.keys()) > 4000:
            raise CaptureStopped("page_budget")
        for key, count in counts.items():
            histories = self.histories.setdefault(key, {})
            histories[history] = histories.get(history, 0) + count
            observation = self.observations.setdefault(key, dict(json.loads(key), version=1,
                parser_version="requests-v3", multiplicity=1, ambiguous=False, stages=[]))
            observation["multiplicity"] = max(histories.values())
            observation["ambiguous"] = observation["multiplicity"] > 1
            observation["stages"] = sorted(set(observation["stages"] + [stage]))
        dates = [o["date"] for o in self.observations.values() if o["date"]]
        self.data.update(observed_start=min(dates) if dates else None, observed_end=max(dates) if dates else None)

    def rows(self):
        return [dict(row, stop_reason=self.data["stop_reason"]) for row in self.observations.values()]

    def failure(self, error):
        from requests.exceptions import RequestException
        from amazonauth.exception import AmazonAuthRedirectError
        reason = ("load_failure" if isinstance(error, TransactionLoadFailure) else
                  "authentication" if isinstance(error, (LoginRequired, AmazonAuthRedirectError)) else
                  "transport_failure" if isinstance(error, RequestException) else
                  error.reason if isinstance(error, CaptureStopped) else "schema_failure")
        self.data.update(health="load_failed" if reason == "load_failure" else "auth_required" if reason == "authentication" else "unavailable",
                         stop_reason=reason, coverage="partial" if self.observations else "unknown",
                         order_ledgers_complete=False)


def payment_diagnostic(capture, status=None, layout="unknown", validated=0, rejected=0, details=None, error=None):
    # Fixed keys and enums only. Never log exceptions, URLs, input state or row facts.
    data = capture.data
    error_kind = type(error).__name__ if error else "none"
    if error_kind not in {"none", "KeyError", "TypeError", "ValueError", "AttributeError", "JSONDecodeError",
                          "AmazonAuthError", "AmazonAuthRedirectError", "LoginRequired", "TransactionLoadFailure",
                          "CaptureStopped", "ConnectionError", "Timeout", "HTTPError"}:
        error_kind = "other"
    print(json.dumps(dict(transport="requests", stage=data["terminal_stage"], method="POST",
                          status=status, layout=layout, page_count=data["page_count"],
                          validated_rows=validated, rejected_rows=rejected,
                          observations=sum(o["multiplicity"] for o in capture.observations.values()),
                          health=data["health"], stop_reason=data["stop_reason"], error_kind=error_kind,
                          **(details or {})), separators=(",", ":")), file=sys.stderr)


def cents(raw):
    if raw is None or isinstance(raw, bool):
        return None
    try:
        amount = Decimal(str(raw)) * 100
        return int(amount) if amount.is_finite() and amount == amount.to_integral_value() else None
    except (InvalidOperation, ValueError, OverflowError):
        return None


def financial_evidence(order):
    """Versioned allowlist. Unknown layout/absence is not a zero adjustment."""
    fields = {name: cents(value(order, name)) for name in
              (*ADJUSTMENTS, "subtotal", "total_before_tax", "grand_total", "gift_card", "reward_points", "refund_total")}
    items = []
    for index, item in enumerate(value(order, "items") or []):
        quantity = value(item, "quantity")
        price = cents(value(item, "price"))
        items.append({"itemId": str(index), "productId": value(item, "asin"), "title": value(item, "title"),
                      "quantity": quantity, "cents": price * quantity if price is not None and
                      isinstance(quantity, int) and not isinstance(quantity, bool) and quantity > 0 else None})
    # The library strips currency and can retain history grand_total when cloning.
    # Retain both totals; qualify only explicit, nonoverlapping detail labels.
    detail_total = None
    parsed = value(order, "parsed")
    config = value(order, "config")
    rows = []
    if parsed is not None and config is not None:
        from amazonauth.util import select
        rows = select(parsed, config.selectors.FIELD_ORDER_SUBTOTALS_TAG_ITERATOR_SELECTOR)
        # The current totals selector includes this nonfinancial section heading.
        rows = [row for row in rows if not (row.select_one('h5') is not None and
                row.get_text(' ', strip=True) == 'Order Summary')]
        try:
            detail_total = cents(order._parse_grand_total())
        except Exception:
            pass
    # This is a qualified US detail layout, not substring-based permission for
    # arbitrary future labels. A missing/unparseable known field is not zero.
    label_fields = {"item(s) subtotal": "subtotal", "subtotal": "subtotal", "shipping & handling": "shipping_total",
                    "shipping": "shipping_total", "free shipping": "free_shipping", "promotion applied": "promotion_applied",
                    "coupon savings": "coupon_savings", "your coupon savings": "coupon_savings", "subscribe & save": "subscription_discount",
                    "subscription discount": "subscription_discount", "multibuy discount": "multibuy_discount",
                    "amazon discount": "amazon_discount", "estimated tax": "estimated_tax", "tax collected": "estimated_tax",
                    "estimated tax to be collected": "estimated_tax",
                    "gift wrap": "gift_wrap", "total before tax": "total_before_tax", "grand total": "grand_total",
                    "total for this order": "grand_total", "gift card amount": "gift_card", "gift card": "gift_card",
                    "reward points": "reward_points", "refund total": "refund_total"}
    observed = []
    labels_known = bool(rows)
    for row in rows:
        text = row.get_text(" ", strip=True).lower()
        match = re.fullmatch(r"(.+?)\s*:?\s+(-?\$[0-9,]+\.[0-9]{2})", text)
        label = match[1].rstrip(": ") if match else None
        amount = cents(match[2].replace("$", "").replace(",", "")) if match else None
        # This exact informational subtotal is not an adjustment or payment.
        # Still reject duplicate, malformed, negative or non-USD rows.
        if label == "fsa or hsa eligible: (inc. tax and shipping)":
            if label in observed or amount is None or amount < 0:
                labels_known = False
            observed.append(label)
            continue
        field = label_fields.get(label)
        if not field or field in observed or amount is None or (field != "grand_total" and fields[field] != amount):
            labels_known = False
        observed.append(field)
    usd = bool(config and urlsplit(config.constants.BASE_URL).hostname == "www.amazon.com" and rows and
               all("$" in row.get_text() and not re.search(r"(?:CAD|AUD|EUR|GBP|CDN|CA\$)", row.get_text()) for row in rows))
    failures = bool(value(order, "parse_failures") or any(value(item, "parse_failures") for item in value(order, "items") or []))
    prices_usd = bool(config and all(value(item, "parsed") is not None and
                      re.fullmatch(r"\$[0-9,]+\.[0-9]{2}", item.simple_parse(config.selectors.FIELD_ITEM_PRICE_SELECTOR) or "")
                      for item in value(order, "items") or []))
    count = value(order, "item_count")
    # Only the observed blank quantity layout on a single whole-unit item may
    # infer one, backed by an exact unit-price/subtotal match. Unknown layouts,
    # weighted items and malformed explicit quantity badges remain unknown.
    if (len(items) == 1 and items[0]["quantity"] is None and labels_known and usd and prices_usd and
            not failures and count in (None, 1)):
        item = value(order, "items")[0]
        blank = item.parsed.select('[data-component="quantity"]')
        badges = select(item.parsed, config.selectors.FIELD_ITEM_QUANTITY_SELECTOR)
        price = cents(value(item, "price"))
        if (len(blank) == 1 and len(blank[0].select('span.a-size-small')) == 1 and
                not blank[0].get_text(strip=True) and all(not badge.get_text(strip=True) for badge in badges) and
                not re.search(r"\bQty\s*:", item.parsed.get_text(" ", strip=True), re.IGNORECASE) and
                price is not None and price > 0 and price == fields["subtotal"]):
            items[0].update(quantity=1, cents=price, quantity_source="single_item_subtotal")
    count_matches = count is None or (all(isinstance(i["quantity"], int) for i in items) and count == sum(i["quantity"] for i in items))
    adjustments = [{"id": name, "kind": kind, "cents": fields[name]} for name, kind in ADJUSTMENTS.items()
                   if fields[name] is not None and fields[name] != 0]
    discounts = [a for a in adjustments if a["kind"] == "discount" and a["id"] != "free_shipping"]
    # Multiple promotion fields can overlap; never use a reconciliation coincidence to bless them.
    distinct = len(discounts) <= 1
    full_total = (fields["subtotal"] + sum(a["cents"] for a in adjustments)) if fields["subtotal"] is not None else None
    gift = abs(fields["gift_card"] or 0) if labels_known else None
    rewards = abs(fields["reward_points"] or 0) if labels_known else None
    item_sum = sum(i["cents"] for i in items) if items and all(i["cents"] is not None for i in items) else None
    # Qualify the original purchase, never a purchase net of refunds. Original
    # item costs/totals must still reconcile; each credit needs its own payment
    # and item evidence downstream, not the order's cumulative refund total.
    complete = (value(order, "full_details") is True and not value(order, "cancelled") and not value(order, "bridge_conflicting_summary") and labels_known and usd and prices_usd and count_matches and
                not failures and distinct and item_sum is not None and item_sum == fields["subtotal"] and
                fields["estimated_tax"] is not None and fields["total_before_tax"] is not None and full_total is not None and
                fields["total_before_tax"] + fields["estimated_tax"] == full_total and
                detail_total in (full_total, full_total - (gift or 0) - (rewards or 0)) and
                fields["grand_total"] in (full_total, detail_total) and
                (fields["refund_total"] is None or 0 <= fields["refund_total"] <= full_total))
    method = re.sub(r"\s*\*+\s*\d+.*$", "", value(order, "payment_method") or "").strip().lower()
    last4 = value(order, "payment_method_last_4")
    identity = "python:" + method + ":" + str(last4) if re.fullmatch(r"[a-z0-9 -]+", method) and re.fullmatch(r"\d{4}", str(last4)) else None
    return {"version": 1, "source": "python", "currency": "USD" if usd else None, "complete": bool(complete),
            "payment_identity": identity, "purchase_eligible": value(order, "bridge_purchase_eligible") is True,
            "reason": "incomplete_source" if not complete else None, "items": items, "adjustments": adjustments,
            "adjustments_distinct": distinct, "full_total_cents": full_total if complete else None, "gift_cents": gift, "reward_cents": rewards,
            "payments_complete": value(order, "bridge_payments_complete") is True,
            "history_total_cents": fields["grand_total"], "details_total_cents": detail_total,
            "fields": fields, "parse_failed": failures,
            "conflicting_source": value(order, "bridge_conflicting_summary") is True}


def payment_history(session, days, order_id=None, replay_rows=None):
    """Bound pages locally and inspect orderData BEFORE upstream first-reference flattening."""
    from amazonorders.transactions import TransactionsPage
    from types import SimpleNamespace
    capture = getattr(session, "bridge_capture", None) or PaymentCapture(days)
    history_key = order_id or "global"
    if replay_rows is None:
        capture.acquisition['payments']['stage'] = 'ledger' if order_id else 'global'

    class ObservedPage(TransactionsPage):
        qualified = True
        refreshed = False
        status = None
        layout = "unknown"
        raw_observations = None
        rejected = 0
        validated = 0
        stop_after = None

        def response(self, amazon_session, url, **kwargs):
            capture.check_deadline()
            self.details["operation"] = "request"
            try:
                response = amazon_session.post(url, **kwargs)
            except Exception as error:
                self.status = getattr(getattr(error, 'response', None), 'status_code', None)
                capture.last_status = self.status
                raise
            self.status = getattr(response.response, 'status_code', None)
            capture.last_status = self.status
            if self.status == 429:
                raise CaptureStopped('transport_failure')
            self.details["operation"] = "response_structure"
            parsed = getattr(response, "parsed", None)
            selectors = self.config.selectors
            if parsed is not None:
                self.details["structure"] = {name: min(10000, len(parsed.select(selector))) for name, selector in {
                    "form": selectors.TRANSACTION_HISTORY_FORM_SELECTOR,
                    "data": selectors.TRANSACTION_HISTORY_DATA_SELECTOR,
                    "container": selectors.TRANSACTION_HISTORY_CONTAINER_SELECTOR,
                    "rows": "div.apx-transactions-line-item-component-container",
                    "signin": "form[name='signIn'], form#signIn",
                    "password": "input[type='password']",
                    "captcha": "input#captchacharacters, form[action*='validateCaptcha']",
                    "alerts": ".a-alert-container",
                }.items()}
            path = urlsplit(getattr(response.response, "url", "") or "").path
            self.details["location"] = ("unknown" if not path else "signin" if path.startswith("/ap/signin") else
                "challenge" if path.startswith(("/ap/cvf", "/errors/validateCaptcha")) else
                "payments" if path == urlsplit(self.config.constants.TRANSACTION_HISTORY_URL).path else "other")
            self.details["operation"] = "check_response"
            # A followed sign-in redirect can finish at a generic HTTP-200 page.
            # Inspect routing evidence, never the URL's query or exception text.
            signin_path = urlsplit(self.config.constants.SIGN_IN_URL).path.rstrip("/")
            for hop in [*getattr(response.response, "history", []), response.response]:
                hop_url = getattr(hop, "url", "") or ""
                paths = [urlsplit(hop_url).path]
                if 300 <= hop.status_code < 400:
                    target = getattr(hop, "headers", {}).get("Location", "")
                    if target:
                        paths.append(urlsplit(urljoin(hop_url, target)).path)
                if any(p == signin_path or p.startswith(signin_path + "/") for p in paths):
                    self.details["location"] = "signin_redirect" if path != signin_path else "signin"
                    raise LoginRequired("Amazon payments requires sign-in confirmation")
            amazon_session.check_response(response, meta=None)
            if self.status is not None and self.status != 200:
                raise CaptureStopped("transport_failure")
            return response

        def _is_load_failure(self, response):
            from amazonauth.util import select_one

            selectors = self.config.selectors
            if (response.response.status_code != 200 or
                    select_one(response.parsed, selectors.TRANSACTION_HISTORY_FORM_SELECTOR) is not None or
                    select_one(response.parsed, selectors.TRANSACTION_HISTORY_DATA_SELECTOR) is not None):
                return False
            return any(
                alert.select_one('.a-alert-heading') is not None and
                ' '.join(alert.select_one('.a-alert-heading').get_text().split()) == 'Oops. Something went wrong.' and
                alert.select_one('.a-alert-content') is not None and
                ' '.join(alert.select_one('.a-alert-content').get_text().split()) ==
                'We encountered an error. Please refresh your page.'
                for alert in response.parsed.select('.a-alert-container'))

        def _get_form_page(self, amazon_session, url, next_page_data):
            response = self.response(amazon_session, url, data=next_page_data)
            self.details["operation"] = "load_check"
            # Amazon sometimes returns HTTP 200 with its refresh-required error
            # page instead of a ledger. Refresh once per history, never certify
            # that response as empty or relax parsing of the replacement page.
            if self._is_load_failure(response):
                if not self.refreshed:
                    self.refreshed = True
                    response = self.response(amazon_session, url, data=next_page_data)
                    self.details["operation"] = "load_check"
                if self._is_load_failure(response):
                    raise TransactionLoadFailure()
            self.layout = "html"
            self.details["operation"] = "parse_page"
            return self.parse_page(response.parsed)

        def _parse_transaction_data_tag(self, tag):
            self.layout = "json"
            self.details["operation"] = "embedded_decode"
            data = json.loads(tag.string or "")
            self.details["operation"] = "embedded_state"
            state = data["props"]["pageProps"]["state"]["transactionResponseState"]
            if not isinstance(state.get("hasMore"), bool):
                raise CaptureStopped("schema_failure")
            self.details["operation"] = "embedded_fields"
            result = super()._parse_transaction_data_tag(tag)
            if state.get("hasMore") and not state.get("lastEvaluatedPageKey"):
                self.stop_after = 'missing_cursor'
            return result

        def _get_data_page(self, amazon_session, next_page_data):
            self.layout = "json"
            response = self.response(amazon_session, self.config.constants.TRANSACTION_DATA_URL,
                json=dict(type="GetTransactions", **{k: next_page_data[k] for k in ("locale", "exclusiveStartKey", "widgetName")}),
                headers={"Accept": "application/json", "Referer": self.config.constants.TRANSACTION_HISTORY_URL,
                         "x-amzn-upx-token": next_page_data["token"]})
            self.details["operation"] = "continuation_decode"
            data = response.response.json()["displayResponse"]
            transactions = self._parse_transaction_list(data["transactionsList"])
            cursor = data.get("lastEvaluatedKey")
            if data.get("hasMore") is True and not cursor:
                self.stop_after = 'missing_cursor'
            # Unlike upstream, an empty continuing page is not terminal evidence.
            return transactions, dict(next_page_data, exclusiveStartKey=cursor) if cursor else None

        def _parse_transaction_list(self, records):
            self.details["operation"] = "rows"
            if not isinstance(records, list) or len(records) > 1000:
                raise CaptureStopped("schema_failure")
            # Save unchanged JSON records before normalizing any financial facts.
            if self.layout == 'json' and replay_rows is None and getattr(capture, 'raw_cache', None):
                capture.cache_raw(records)
            fields = dict.fromkeys(('date_missing', 'date_invalid', 'date_future', 'amount_missing',
                'amount_invalid', 'currency_unknown', 'currency_unsupported', 'status_missing',
                'status_unrecognized', 'method_missing', 'method_invalid', 'digits_missing',
                'digits_invalid', 'order_missing', 'order_multiple'), 0)
            result, self.raw_observations = [], []
            for row in records:
                if not isinstance(row, dict):
                    self.rejected += 1
                    self.qualified = False
                    continue
                references = row.get("orderData")
                references = references if isinstance(references, list) else []
                ids = sorted(set(number for reference in references if isinstance(reference, dict)
                    for number in re.findall(r"\b(?:[0-9]{3}|D[0-9]{2})-[0-9]{7}-[0-9]{7}\b", str(reference.get("orderDisplayString", "")))))
                if len(ids) > 50:
                    self.rejected += 1
                    self.qualified = False
                    continue
                raw_amount = row.get("formattedAmount")
                parsed_amount = re.fullmatch(r"([+-]?)\$([0-9,]+\.[0-9]{2})(?: ([A-Z]{3}))?", raw_amount) if isinstance(raw_amount, str) else None
                currency = (parsed_amount[3] or ('USD' if urlsplit(self.config.constants.BASE_URL).hostname == 'www.amazon.com' else None)) if parsed_amount else None
                amount = cents(parsed_amount[1] + parsed_amount[2].replace(',', '')) if parsed_amount else None
                if amount is not None and abs(amount) > 2**63 - 1:
                    amount = None
                try:
                    date = date_value(self.config.constants.parse_date(row.get("formattedDate"))) if isinstance(row.get("formattedDate"), str) else None
                except Exception:
                    date = None
                payment = row.get("paymentMethodDisplayStringData")
                payment = payment if isinstance(payment, dict) else {}
                method = payment.get("paymentMethodName")
                method = method.strip().lower() if isinstance(method, str) else ""
                digits = payment.get("paymentMethodNumber")
                digits = digits.get("lastDigits") if isinstance(digits, dict) else None
                masked = re.fullmatch(r'([a-z][a-z0-9 -]{0,79}) •{4} ([0-9]{4})', method)
                if masked:
                    method = masked[1].strip()
                    digits = masked[2] if digits is None or digits == masked[2] else ''
                identity = "python:" + method + ":" + digits if re.fullmatch(r"[a-z0-9 -]{1,80}", method) and isinstance(digits, str) and re.fullmatch(r"\d{4}", digits) else None
                status_info = row.get('statusInfo')
                raw_status = status_info.get('status') if isinstance(status_info, dict) else (None if 'statusInfo' in row else row.get('status'))
                # Approved qualifies by user policy; settled is the existing
                # internal eligibility label, not a bank-settlement assertion.
                status = {'Approved': 'settled', 'Completed': 'settled', 'Settled': 'settled',
                          'Pending': 'pending'}.get(raw_status, 'unknown') if isinstance(raw_status, str) else 'unknown'
                if isinstance(status_info, dict) and row.get('status') is not None and row['status'] != raw_status:
                    status = 'unknown'
                checks = dict(date_missing=row.get('formattedDate') is None,
                    date_invalid=row.get('formattedDate') is not None and date is None,
                    date_future=date is not None and date > dt.date.today(),
                    amount_missing=raw_amount is None, amount_invalid=raw_amount is not None and amount is None,
                    currency_unknown=currency is None, currency_unsupported=currency is not None and currency != 'USD',
                    status_missing=raw_status is None, status_unrecognized=raw_status is not None and status == 'unknown',
                    method_missing=payment.get('paymentMethodName') is None,
                    method_invalid=payment.get('paymentMethodName') is not None and re.fullmatch(r'[a-z0-9 -]{1,80}', method) is None,
                    digits_missing=digits is None,
                    digits_invalid=digits is not None and (not isinstance(digits, str) or re.fullmatch(r'\d{4}', digits) is None),
                    order_missing=not ids, order_multiple=len(ids) > 1 or len(references) > 1)
                for key, invalid in checks.items():
                    fields[key] += int(invalid)
                source_id = row.get("transactionId")
                source_id = source_id if isinstance(source_id, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,128}", source_id) else None
                observation = dict(order_ids=ids, date=str(date) if date else None, signed_cents=amount,
                                   currency=currency, status=status, payment_identity=identity, source_id=source_id)
                self.raw_observations.append(observation)
                valid = bool(len(ids) == 1 and len(references) == 1 and date and date <= dt.date.today() and amount and currency == 'USD' and identity and status in ('settled', 'pending'))
                if not valid:
                    self.rejected += 1
                    self.qualified = False
                elif status == 'settled':
                    self.validated += 1
                if valid and status == 'pending':
                    continue  # Retain the observation, never a matching event.
                result.append(SimpleNamespace(completed_date=date, grand_total=Decimal(amount) / 100 if amount is not None else None,
                    order_number=ids[0] if len(ids) == 1 else None, payment_method=method, payment_method_last_4=digits,
                    bridge_pending=not valid))
            print(json.dumps(dict(transport='requests', operation='payment_fields', rows=len(records), fields=fields),
                             separators=(',', ':')), file=sys.stderr)
            return result

        def _parse_transaction_form_tag(self, tag):
            from amazonauth.util import select

            self.details["operation"] = "form_fields"
            selectors = self.config.selectors
            rows = tag.select('div.apx-transactions-line-item-component-container')
            if not rows or len(rows) > 1000:
                raise ValueError("Unqualified transaction history layout")
            controls_by_name = []
            for selector in (selectors.TRANSACTIONS_NEXT_PAGE_INPUT_STATE_SELECTOR,
                             selectors.TRANSACTIONS_NEXT_PAGE_INPUT_IE_SELECTOR):
                controls = select(tag, selector)
                if len(controls) != 1 or not controls[0].get('value'):
                    raise ValueError("Unqualified transaction history layout")
                controls_by_name.append(controls[0])
            next_buttons = select(tag, selectors.TRANSACTIONS_NEXT_PAGE_INPUT_SELECTOR)
            if len(next_buttons) > 1 or (next_buttons and not next_buttons[0].get('name')):
                raise ValueError("Unqualified transaction history layout")
            cursor = {control['name']: control['value'] for control in controls_by_name} if next_buttons else None
            if cursor is not None:
                cursor[next_buttons[0]['name']] = ''
            dates = {}
            for group in select(tag, selectors.TRANSACTION_DATE_CONTAINERS_SELECTOR):
                labels = select(group, selectors.FIELD_TRANSACTION_COMPLETED_DATE_SELECTOR)
                container = group.find_next_sibling(selectors.TRANSACTIONS_CONTAINER_SELECTOR)
                if container:
                    for row in select(container, selectors.TRANSACTIONS_SELECTOR):
                        dates[id(row)] = labels[0].get_text(strip=True) if len(labels) == 1 else None
            records = []
            for row in rows:
                amounts = select(row, selectors.FIELD_TRANSACTION_GRAND_TOTAL_SELECTOR)
                payments = select(row, selectors.FIELD_TRANSACTION_PAYMENT_METHOD_SELECTOR)
                links = select(row, selectors.FIELD_TRANSACTION_ORDER_LINK_SELECTOR)
                statuses = row.select(':scope > div:nth-child(2)')
                references = sorted(set(re.findall(r'\b\d{3}-\d{7}-\d{7}\b', row.get_text(' ', strip=True))))
                status = statuses[0].get_text(' ', strip=True) if len(statuses) == 1 else None
                known = len(links) == len(references) == 1
                label = links[0].get_text(strip=True) if len(links) == 1 else None
                for link_tag in links:
                    link = urlsplit(link_tag.get('href', ''))
                    known = known and link.scheme in ('', 'https') and link.hostname in (None, 'www.amazon.com') and \
                        parse_qs(link.query).get(self.config.constants.ORDER_ID_QUERY_PARAM) == references and \
                        label in ('Order #' + references[0], 'Refund: Order #' + references[0])
                amount = amounts[0].get_text(strip=True) if len(amounts) == 1 else None
                # Refund labels must describe credits, never authorize a purchase
                # charge. Zero and malformed amounts still fail shared validation.
                if known and label.startswith('Refund: '):
                    known = bool(amount and re.fullmatch(r'\+?\$[0-9,]+\.[0-9]{2}(?: USD)?', amount))
                method = re.fullmatch(r'([A-Za-z0-9 -]+) \*{4}(\d{4})', payments[0].get_text(strip=True)) if len(payments) == 1 else None
                records.append(dict(formattedDate=dates.get(id(row)), formattedAmount=amount,
                    orderData=[dict(orderDisplayString='Order #' + number) for number in references],
                    status='Pending' if status == 'Pending' and known else 'Completed' if known and status == label else None,
                    paymentMethodDisplayStringData=dict(paymentMethodName=method[1] if method else None,
                        paymentMethodNumber=dict(lastDigits=method[2] if method else None))))
            return self._parse_transaction_list(records), cursor

    page = ObservedPage(session.config)
    url = session.config.constants.TRANSACTION_HISTORY_URL
    if order_id:
        url += "?transactionTag=" + order_id
    cursor = None
    seen = set()
    events = []
    capture.events[history_key] = events
    previous_oldest = None
    # Bank parents at the lookback edge can match source events 14 days earlier.
    cutoff = dt.date.today() - dt.timedelta(days=days + 14)
    stop_reason = "source_terminal"
    for index in range(20):
        stage = ("order_ledger" if order_id else "global") + ("_continuation" if index else "_bootstrap")
        capture.data["terminal_stage"] = stage
        page.status, page.layout, page.raw_observations, page.rejected, page.validated = None, "unknown", None, 0, 0
        page.stop_after = None
        page.details = dict(operation="request", location="unknown", structure={
            key: 0 for key in ("form", "data", "container", "rows", "signin", "password", "captcha", "alerts")})
        try:
            capture.check_deadline()
            if replay_rows is not None:
                page.layout = 'json'
                loaded, cursor = page._parse_transaction_list(replay_rows), {'offline': True}
            else:
                loaded, cursor = page.get_page(session, url, cursor)
        except Exception as error:
            capture.failure(error)
            payment_diagnostic(capture, page.status, page.layout, details=page.details, error=error)
            raise
        page_rows, page_events = [], []
        for transaction in loaded:
            date = date_value(value(transaction, "completed_date"))
            amount = cents(value(transaction, "grand_total"))
            number = value(transaction, "order_number")
            method = value(transaction, "payment_method") or ""
            last4 = value(transaction, "payment_method_last_4")
            method = re.sub(r"\s*\*+\s*\d+.*$", "", method).strip().lower()
            identity = "python:" + method + ":" + str(last4) if re.fullmatch(r"[a-z0-9 -]{1,80}", method) and re.fullmatch(r"\d{4}", str(last4)) else None
            facts = [number, str(date), amount, identity]
            key = hashlib.sha256(json.dumps(facts, separators=(",", ":")).encode()).hexdigest()
            valid = bool(date and amount and re.fullmatch(r"(?:[0-9]{3}|D[0-9]{2})-[0-9]{7}-[0-9]{7}", str(number)) and identity and
                         not value(transaction, "parse_failures") and not value(transaction, "bridge_pending") and
                         urlsplit(session.config.constants.BASE_URL).hostname == 'www.amazon.com')
            page_events.append({"key": key, "order_id": number, "date": str(date) if date else None,
                           "signed_cents": amount, "payment_identity": identity, "currency": "USD",
                           "complete": valid, "source": "python"})
            page_rows.append(dict(order_ids=[number] if number else [], date=str(date) if date else None,
                signed_cents=amount, currency="USD" if urlsplit(session.config.constants.BASE_URL).hostname == "www.amazon.com" else None,
                status="pending" if value(transaction, "bridge_pending") else "settled", payment_identity=identity, source_id=None))
        rows = page.raw_observations if page.raw_observations is not None else page_rows
        capture.retain(rows, history_key, stage)
        events.extend(page_events)
        capture.data["page_count"] += 1
        validated = page.validated
        capture.data["validated_rows"] += validated
        capture.data["rejected_rows"] += page.rejected
        if replay_rows is None and (validated > 0 or (page.qualified and not rows)):
            capture.acquisition['payments']['successful'] = True
        capture.data.update(health="loaded", stop_reason="source_terminal" if not cursor else
                            "intentional_first_page" if capture.data['mode'] == 'first_page' else "continuing")
        if not page.qualified:
            capture.failure(CaptureStopped('schema_failure'))
        elif page.stop_after:
            capture.failure(CaptureStopped(page.stop_after))
        payment_diagnostic(capture, page.status, page.layout, validated, page.rejected, page.details)
        if not page.qualified:
            raise CaptureStopped("schema_failure")
        if page.stop_after:
            raise CaptureStopped(page.stop_after)
        if not cursor:
            break
        if capture.data["mode"] == "first_page":
            stop_reason = "intentional_first_page"
            break
        signature = json.dumps(cursor, sort_keys=True)
        if signature in seen:
            raise CaptureStopped("repeated_cursor")
        seen.add(signature)
        if not order_id:
            # Rows can be reordered within a page. Require newest-first page
            # ranges and a wholly older page before stopping, keeping the full
            # inclusive boundary. Order ledgers must instead reach their end.
            dates = [date_value(row['date']) for row in rows]
            if (any(d is None for d in dates) or
                    (previous_oldest and dates and max(dates) > previous_oldest)):
                raise CaptureStopped("unordered_history")
            if dates:
                previous_oldest = min(dates)
                if index > 0 and max(dates) < cutoff:
                    stop_reason = "date_boundary"
                    break
    else:
        raise CaptureStopped("page_budget")
    if not order_id:
        capture.data["coverage"] = ("exhausted" if stop_reason == "source_terminal" else
                                    "requested_range" if stop_reason == "date_boundary" else "partial")
    capture.data["stop_reason"] = stop_reason
    if not page.qualified:
        # Qualification belongs to the retrieval, not just its rows: an unknown
        # empty layout must not look like a successfully observed empty ledger.
        raise CaptureStopped("schema_failure")
    counts = {}
    for event in events:
        counts[event["key"]] = counts.get(event["key"], 0) + 1
    for event in events:
        event["complete"] = (event["complete"] and page.qualified and counts[event["key"]] == 1 and
                             urlsplit(session.config.constants.BASE_URL).hostname == "www.amazon.com")
    return [e for e in events if order_id or (date_value(e["date"]) and date_value(e["date"]) >= cutoff)]


class LoginRequired(Exception):
    pass


class LoginUnverified(Exception):
    """A fixed, non-sensitive reason that login could not be verified."""


def verify_order_session(session):
    """Require positive order-history evidence; cookies and greetings are insufficient."""
    from amazonauth.util import select_one

    response = session.get(session.config.constants.SESSION_CHECK_URL, allow_redirects=False)
    http, parsed = response.response, response.parsed
    target = urlsplit(urljoin(http.url, http.headers.get('Location', http.url)))
    if target.path.startswith('/ap/signin'):
        return False
    if http.status_code != 200:
        raise LoginUnverified('verification_http_status')
    selectors = session.config.selectors
    if any(select_one(parsed, selector) is not None for selector in
           (selectors.SIGN_IN_FORM_SELECTOR, selectors.CLAIM_FORM_SELECTOR,
            selectors.MFA_FORM_SELECTOR)):
        return False
    greeting = select_one(parsed, selectors.NAV_GREETING_SELECTOR)
    if greeting is not None and session.config.constants.SIGNED_OUT_TEXT in greeting.get_text():
        return False
    # Challenge detection must precede positive markup; never execute a form here.
    from amazonauth.forms import CaptchaForm, AcicAuthBlocker, JSAuthBlocker
    from amazonauth.exception import AmazonAuthSignInError
    for form in session.default_auth_forms(session.config):
        if isinstance(form, (CaptchaForm, AcicAuthBlocker, JSAuthBlocker)):
            try:
                challenge = form.select_form(session, parsed)
            except AmazonAuthSignInError:
                challenge = True
            if challenge:
                raise LoginRequired('challenge_required')
    expected = urlsplit(session.config.constants.SESSION_CHECK_URL)
    if ((target.scheme, target.netloc, target.path.rstrip('/')) !=
            (expected.scheme, expected.netloc, expected.path.rstrip('/')) or
            not any(select_one(parsed, selector) is not None for selector in
                    (selectors.ORDER_HISTORY_ENTITY_SELECTOR, selectors.ORDER_HISTORY_COUNT_SELECTOR))):
        raise LoginUnverified('unrecognized_order_history')
    return True


def manual_login(config_path, browser_login=False, fresh=False, debug=False):
    session = None
    stage = 'configuration'
    try:
        session = create_session(config_path, interactive=True, browser_login=browser_login)
        session.bridge_login_debug = debug
        print('Amazon login cookie file: ' + json.dumps(session.config.cookie_jar_path), file=sys.stderr)
        stage = 'verify_existing'
        verified = False
        if not fresh and session.session.cookies:
            try:
                verified = verify_order_session(session)
            except LoginRequired:
                # A recognized challenge needs the explicit manual login handlers.
                pass
        if verified:
            print('Amazon existing order-history session verified; no fresh sign-in was needed.', file=sys.stderr)
        if not verified:
            stage = 'sign_in'
            print('Amazon sign-in starting with fresh in-memory cookies; saved cookies are unchanged.', file=sys.stderr)
            session.session.cookies.clear()
            session.username = session.config.username or input('Amazon email: ')
            session.password = session.config.password or getpass.getpass('Amazon password: ')
            session.login()
            stage = 'verify_final'
            if not verify_order_session(session):
                raise LoginRequired('sign_in_required')
        stage = 'save'
        # Login requests never persist cookies. Publish only after verification,
        # and refuse to overwrite a session another process saved in the meantime.
        if not session._cookie_jar_unchanged_on_disk():
            raise LoginUnverified('cookie_file_changed')
        session._write_cookie_jar()
        print('Amazon order-history session verified and saved; payment access was not checked. '
              'Protect its cookie file as a password.')
        return 0
    except Exception as error:
        reason = (str(error) if isinstance(error, LoginUnverified) else
                  {'Amazon browser challenge': 'browser_challenge_required',
                   'Amazon CAPTCHA challenge': 'human_challenge_required',
                   'challenge_required': 'challenge_required'}.get(str(error), 'authentication_required')
                  if isinstance(error, LoginRequired) else 'operation_failed')
        error_kind = type(error).__name__
        if error_kind not in {'LoginRequired', 'LoginUnverified', 'AmazonAuthSignInError', 'AmazonAuthError',
                              'HTTPError', 'Timeout', 'TimeoutError', 'Error', 'EOFError', 'OSError'}:
            error_kind = 'other'
        browser_stage = getattr(session, 'bridge_browser_stage', None)
        if browser_stage == 'browser_start':
            reason = 'browser_sandbox_unavailable' if 'No usable sandbox' in str(error) else 'browser_start_failed'
        response = getattr(error, 'response', None)
        verifying = stage in ('verify_existing', 'verify_final')
        if response is None and verifying:
            response = getattr(getattr(session, 'last_response', None), 'response', None)
        status = getattr(response, 'status_code', None)
        diagnostic = dict(operation='login', stage=browser_stage or stage, reason=reason,
                          error_kind=error_kind, status=status if isinstance(status, int) else None)
        if verifying:
            diagnostic['redirect'] = 'unavailable' if response is None else 'none'
            if isinstance(status, int) and 300 <= status < 400:
                diagnostic['redirect'] = 'missing_location'
                if response.headers.get('Location'):
                    diagnostic['redirect'] = 'invalid_location'
                    try:
                        destination = urlsplit(urljoin(response.url, response.headers['Location']))
                        origin = urlsplit(session.config.constants.BASE_URL)
                        if (destination.scheme != 'https' or destination.username is not None or
                                destination.password is not None or destination.port not in (None, 443)):
                            diagnostic['redirect'] = 'unsafe_destination'
                        elif destination.hostname != origin.hostname:
                            diagnostic['redirect'] = 'cross_origin'
                        elif destination.path.startswith('/ap/signin'):
                            diagnostic['redirect'] = 'same_origin_signin'
                        else:
                            diagnostic['redirect'] = 'same_origin_other'
                    except ValueError:
                        pass  # Malformed URLs stay classified; never log their text.
        if debug:
            print(json.dumps(diagnostic), file=sys.stderr)
        else:
            detail = f"HTTP {status}" if isinstance(status, int) else error_kind
            print(f"Amazon login failed during {browser_stage or stage} ({detail}). "
                  'Use --debug with the same login command for safe diagnostic details.', file=sys.stderr)
        print('Amazon login did not complete; saved cookies were not replaced. Payment access was not checked.',
              file=sys.stderr)
        return LOGIN_REQUIRED_EXIT_CODE if isinstance(error, LoginRequired) else 1
    finally:
        if session is not None:
            session.session.close()


class NonInteractiveIO:
    def echo(self, msg, **kwargs):
        # Upstream messages can contain page text or account information.
        pass

    def prompt(self, msg, **kwargs):
        raise LoginRequired("Amazon authentication requires interactive input")


def value(source, *names):
    for name in names:
        if isinstance(source, dict):
            if source.get(name) is not None:
                return source[name]
            continue
        if hasattr(source, name) and getattr(source, name) is not None:
            return getattr(source, name)
    return None


def date_value(raw):
    if isinstance(raw, dt.datetime):
        return raw.date()
    if isinstance(raw, dt.date):
        return raw
    if isinstance(raw, str):
        try:
            return dt.date.fromisoformat(raw[:10])
        except ValueError:
            return None
    return None


def serialize(order):
    items = []
    for item in value(order, "items", "order_items") or []:
        items.append({
            "title": value(item, "title", "name"),
            "asin": value(item, "asin"),
            "price": value(item, "price", "item_price"),
            "quantity": value(item, "quantity"),
        })
    return {
        "order_number": value(order, "order_number", "order_id", "id"),
        "order_placed_date": str(date_value(value(order, "order_placed_date", "order_date", "date")) or ""),
        "grand_total": value(order, "grand_total", "total"),
        "payment_method": value(order, "payment_method", "payment_method_name"),
        "payment_method_last_4": value(order, "payment_method_last_4", "payment_last_four"),
        "cancelled": bool(value(order, "cancelled", "is_cancelled")),
        "items": items,
        "financial_evidence": financial_evidence(order),
        "payment_events": value(order, "bridge_payment_events") or [],
    }


def verify_runtime():
    if sys.version_info < (3, 11, 5):
        raise RuntimeError("Use a maintained Python runtime")
    for package, version in (("amazon-orders", "6.0.4"), ("amazon-auth", "1.1.5")):
        if importlib.metadata.version(package) != version:
            raise RuntimeError("Install the reviewed requirements lock")


def browser_auth_forms(config, session_class, origin):
    # Imports and browser startup are reachable only through explicit manual login.
    from amazonauth.contrib.browser.playwright import PlaywrightAcicForm, PlaywrightJSAuthForm

    class GuardedBrowserForm:
        def submit(self, last_response):
            from playwright.sync_api import sync_playwright

            started = time.monotonic()
            page = None
            counts = dict(requests=0, completed=0, blocked_origin=0, blocked_redirect=0,
                          http_errors=0, fetch_failures=0, allowed_cross_origin=0, allowed_redirect=0)
            last_status = None
            redirect_stop = 'none'
            redirect_chains = {}
            destinations = []
            destinations_truncated = False
            browser_response = None
            self._credentials_entered = False

            def diagnostic(event, inspect_page=False):
                if not getattr(self.amazon_session, 'bridge_login_debug', False):
                    return
                # Keep stage failures precise, but print destination details only
                # once per browser cycle rather than on every transition.
                summary = event == 'failed' or self.amazon_session.bridge_browser_stage == 'browser_cookie_transfer'
                if not summary and not (event == 'start' and self.amazon_session.bridge_browser_stage in
                                        ('browser_start', 'browser_sign_in')):
                    return
                # Destination metadata excludes URL paths, queries and credentials.
                # Other fields are fixed enums, counts and booleans. Never emit a URL,
                # exception/console text, HTML, form values or request payloads.
                location = 'unavailable'
                state = {}
                probe = 'not_requested'
                try:
                    if page is not None:
                        path = urlsplit(page.url).path
                        location = ('signin' if path.startswith('/ap/signin') else
                                    'acic' if path.startswith('/ax/aaut/verify') else
                                    'browser_verification' if path.startswith('/nojavascript') else
                                    'order_history' if path.startswith('/your-orders/orders') else 'other')
                        if inspect_page:
                            handle = page.wait_for_function(
                                "([textPattern, markupPattern]) => ({"
                                "body_present: !!document.body,"
                                "body_nonempty: !!(document.body && document.body.innerText.trim()),"
                                "js_challenge: new RegExp(textPattern, 'i').test(document.body?.innerText || ''),"
                                "challenge_markup: new RegExp(markupPattern).test(document.documentElement.innerHTML),"
                                "password_form: !!document.querySelector('input[type=password]'),"
                                "acic: !!document.querySelector('#aa-challenge-page-captcha-container')})",
                                arg=[getattr(self, 'regex', config.constants.JS_ROBOT_TEXT_REGEX),
                                     getattr(self, 'markup_regex', config.constants.AKAMAI_INTERSTITIAL_REGEX)],
                                timeout=1000)
                            try:
                                result = handle.json_value()
                                if isinstance(result, dict):
                                    state = {key: result[key] for key in ('body_present', 'body_nonempty',
                                        'js_challenge', 'challenge_markup', 'password_form', 'acic')
                                        if type(result.get(key)) is bool}
                                probe = 'available' if state else 'unavailable'
                            finally:
                                handle.dispose()
                except Exception:
                    probe = 'unavailable'
                print(json.dumps(dict(operation='browser_login', event=event,
                    stage=self.amazon_session.bridge_browser_stage,
                    challenge='js' if isinstance(self, PlaywrightJSAuthForm) else 'acic',
                    elapsed_ms=round((time.monotonic() - started) * 1000),
                    timeout_seconds=config.browser_timeout, location=location,
                    last_status=last_status, requests=counts, redirect_stop=redirect_stop,
                    page_probe=probe, page_state=state,
                    destinations=destinations if summary else [],
                    destinations_truncated=destinations_truncated if summary else False)), file=sys.stderr)

            def allowed(url, same_origin=True):
                target = urlsplit(url)
                return (target.scheme == "https" and bool(target.hostname) and
                        (not same_origin or target.hostname == origin.hostname) and
                        target.port in (None, 443) and target.username is None and target.password is None)

            if not allowed(last_response.url):
                raise ValueError("Refused a browser challenge outside the configured Amazon HTTPS origin")

            # Do not inherit account credentials, proxy settings or browser overrides.
            environment = {key: val for key, val in os.environ.items()
                           if key in {"PATH", "HOME", "USERPROFILE", "SYSTEMROOT", "WINDIR",
                                      "TEMP", "TMP", "TMPDIR", "LANG", "LC_ALL", "TZ"}}

            def forward(event):
                nonlocal last_status, destinations_truncated, redirect_stop
                request = event['request']
                request_id = event['requestId']
                url, method = request['url'], request['method']
                navigation = event['resourceType'] == 'Document'
                resource = event['resourceType'].lower()
                hops, deadline = redirect_chains.pop(event.get('redirectedRequestId'),
                    (0, time.monotonic() + config.browser_timeout))
                counts['requests'] += 1
                # Challenge resources may live on other HTTPS hosts. Initial and
                # final URLs, and all requests-based credentials, remain Amazon-only.
                permitted = allowed(url, same_origin=(self._credentials_entered or navigation or hops > 0))
                target = urlsplit(url)
                if permitted and target.hostname != origin.hostname:
                    counts['allowed_cross_origin'] += 1
                if not permitted or target.hostname != origin.hostname:
                    destination = dict(allowed=permitted,
                        method=method if method in
                            ('GET', 'HEAD', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS') else 'other',
                        scheme=target.scheme if target.scheme in ('http', 'https') else 'other',
                        hostname=target.hostname,
                        port=target.port if target.port is not None else {'http': 80, 'https': 443}.get(target.scheme),
                        resource_type=resource if resource in {'document', 'stylesheet', 'image', 'media', 'font',
                            'script', 'texttrack', 'xhr', 'fetch', 'eventsource', 'websocket', 'manifest'} else 'other',
                        navigation=navigation)
                    if destination not in destinations:
                        if len(destinations) < 10:
                            destinations.append(destination)
                        else:
                            destinations_truncated = True
                if not permitted:
                    counts['blocked_origin'] += 1
                    cdp.send('Fetch.failRequest', {'requestId': request_id, 'errorReason': 'BlockedByClient'})
                    return
                # CDP pauses every hop, unlike context.route. Chromium retains
                # normal URL, cookie and POST/GET redirect semantics, but only
                # the driver can make network requests, one checked hop at a time.
                try:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        redirect_stop = 'deadline'
                        raise TimeoutError('Browser redirect deadline exceeded')
                    data = None
                    if request.get('hasPostData'):
                        if 'postData' not in request:
                            raise ValueError('Browser request body unavailable')
                        data = request['postData'].encode('utf-8')
                    response = context.request.fetch(url, method=method, headers=request['headers'], data=data,
                        max_redirects=0, max_retries=0, ignore_https_errors=False, timeout=remaining * 1000)
                except Exception:
                    counts['fetch_failures'] += 1
                    raise
                counts['completed'] += 1
                last_status = response.status
                if response.status >= 400:
                    counts['http_errors'] += 1
                try:
                    if 300 <= response.status < 400:
                        location = response.headers.get('location')
                        reason = ('unsupported_status' if response.status not in (301, 302, 303, 307, 308) else
                            'missing_location' if not location else
                            'hop_limit' if hops >= 10 else
                            'origin' if not allowed(url) or not allowed(urljoin(url, location)) else 'none')
                        if reason != 'none':
                            redirect_stop = reason
                            counts['blocked_redirect'] += 1
                            cdp.send('Fetch.failRequest', {'requestId': request_id, 'errorReason': 'BlockedByClient'})
                            return
                        redirect_chains[request_id] = (hops + 1, deadline)
                        counts['allowed_redirect'] += 1
                    # APIRequestContext returns decoded bytes. Do not tell Chromium
                    # to decompress them again or use the compressed wire length.
                    headers = [header for header in response.headers_array if header['name'].lower() not in
                               ('content-encoding', 'content-length', 'transfer-encoding')]
                    cdp.send('Fetch.fulfillRequest', dict(requestId=request_id, responseCode=response.status,
                        responseHeaders=headers, body=base64.b64encode(response.body()).decode('ascii')))
                finally:
                    response.dispose()

            # The Playwright Node driver also performs HTTP requests and must
            # not inherit executable overrides, NODE_OPTIONS or TLS overrides.
            previous_environment = dict(os.environ)
            try:
                os.environ.clear()
                os.environ.update(environment)
                self.amazon_session.bridge_browser_stage = 'browser_start'
                print('Amazon headless challenge browser starting; no visible browser window will open.', file=sys.stderr)
                diagnostic('start')
                with sync_playwright() as pw:
                    browser = pw.chromium.launch(
                        headless=True, chromium_sandbox=True, env=environment,
                        args=["--proxy-server=http://127.0.0.1:9", "--proxy-bypass-list=<-loopback>",
                              "--force-webrtc-ip-handling-policy=disable_non_proxied_udp", "--disable-quic"])
                    try:
                        self.amazon_session.bridge_browser_stage = 'browser_context'
                        # Chromium's own traffic has a dead-end proxy; only the
                        # guarded driver fetches above can reach HTTPS origins.
                        context = browser.new_context(service_workers="block", accept_downloads=False,
                                                      user_agent=config.constants.BASE_HEADERS.get('User-Agent'))
                        context.set_default_timeout(config.browser_timeout * 1000)
                        context.set_default_navigation_timeout(config.browser_timeout * 1000)
                        context.route_web_socket("**/*", lambda socket: socket.close())
                        self._inject_cookies(context, last_response.url)
                        page = context.new_page()
                        cdp = context.new_cdp_session(page)
                        cdp.on('Fetch.requestPaused', forward)
                        cdp.send('Fetch.enable', {'patterns': [{'urlPattern': '*', 'requestStage': 'Request'}]})
                        self._document = None
                        page.on('response', lambda document: self._remember_document(page, document))
                        self.amazon_session.bridge_browser_stage = 'browser_navigation'
                        diagnostic('start')
                        page.goto(last_response.url)
                        diagnostic('complete', inspect_page=True)
                        self.amazon_session.bridge_browser_stage = 'browser_challenge_content'
                        diagnostic('start')
                        self._on_challenge_page(page, context, None)
                        diagnostic('complete')
                        self.amazon_session.bridge_browser_stage = 'browser_challenge_url'
                        diagnostic('start')
                        page.wait_for_url(lambda url: not self._is_challenge_url(url, last_response.url))
                        diagnostic('complete', inspect_page=True)
                        self.amazon_session.bridge_browser_stage = 'browser_sign_in'
                        diagnostic('start')
                        if not allowed(page.url):
                            raise ValueError("Refused browser sign-in outside the configured Amazon HTTPS origin")
                        browser_response = self._continue_in_browser(page, None)
                        self.amazon_session.bridge_browser_stage = 'browser_cookie_transfer'
                        final_url = page.url
                        if not allowed(final_url):
                            raise ValueError("Refused a browser redirect outside the configured Amazon HTTPS origin")
                        self._harvest_cookies(context)
                        diagnostic('complete', inspect_page=True)
                    except Exception:
                        diagnostic('failed', inspect_page=True)
                        raise
                    finally:
                        browser.close()
            finally:
                os.environ.clear()
                os.environ.update(previous_environment)
            self.amazon_session.bridge_browser_stage = 'browser_requests_resume'
            diagnostic('start')
            response = browser_response if browser_response is not None else self.amazon_session.get(final_url, persist_cookies=False)
            diagnostic('complete')
            self.amazon_session.bridge_browser_stage = None
            self.clear_form()
            return response

    class BrowserAcicForm(GuardedBrowserForm, PlaywrightAcicForm):
        pass

    class BrowserJSForm(GuardedBrowserForm, PlaywrightJSAuthForm):
        def _select_browser_form(self, page, response):
            from amazonauth.forms import CaptchaForm

            for form in self.amazon_session.auth_forms:
                if isinstance(form, CaptchaForm) and form.select_form(self.amazon_session, response.parsed):
                    raise LoginRequired('Amazon CAPTCHA challenge')
            return super()._select_browser_form(page, response)

        def _submit_in_browser(self, form, index, page, output_dir):
            # Check the actual DOM action before filling fields. Once credentials
            # enter the page, no cross-host traffic may leave this browser context.
            target = urlsplit(page.url)
            action = urlsplit(page.locator('form').nth(index).evaluate('(form) => form.action'))
            for destination in (target, action):
                if (destination.scheme != 'https' or destination.hostname != origin.hostname or
                        destination.port not in (None, 443) or destination.username is not None or
                        destination.password is not None):
                    raise ValueError('Refused browser credentials outside the configured Amazon HTTPS origin')
            self._credentials_entered = True
            return super()._submit_in_browser(form, index, page, output_dir)

        def _on_challenge_page(self, page, context, output_dir):
            # The challenge may already have resolved during goto(). Unlike
            # upstream, do not require a successful page to grow again.
            page.wait_for_function(
                "([pattern, markupPattern]) => {"
                "  const text = document.body && document.body.innerText || '';"
                "  return text.trim().length > 0 && !new RegExp(pattern, 'i').test(text) &&"
                "    !new RegExp(markupPattern).test(document.documentElement.innerHTML);"
                "}", arg=[self.regex, self.markup_regex])

    forms = session_class.default_auth_forms(config)
    # Keep the library's normal password/OTP chain and its fail-closed blockers.
    forms[-2:-2] = [BrowserAcicForm(config), BrowserJSForm(config)]
    return forms


def create_session(config_path, interactive=False, browser_login=False):
    config_class = getattr(importlib.import_module("amazonorders.conf"), "AmazonOrdersConfig")
    session_class = getattr(importlib.import_module("amazonorders.session"), "AmazonSession")
    from requests.adapters import HTTPAdapter
    from amazonauth.exception import AmazonAuthSignInError
    from amazonauth.forms import CaptchaForm, AcicAuthBlocker, JSAuthBlocker
    from amazonauth.session import IODefault

    class BridgeConfig(config_class):
        def _validate_bs4_parser(self):
            # This is the first validation hook, before configured modules load.
            defaults = self.default_data()
            for key in (*[k for k in defaults if k.endswith("_class")],
                        "auth_forms_classes", "language_package", "bs4_parser"):
                if self._get(key) != defaults[key]:
                    raise ValueError("Custom Python classes/parsers are disabled in the bridge")
            super()._validate_bs4_parser()

    config = BridgeConfig(config_path=config_path)
    origin = urlsplit(config.constants.BASE_URL)

    class AmazonOnlyAdapter(HTTPAdapter):
        def send(self, request, **kwargs):
            target = urlsplit(request.url)
            if (target.scheme != "https" or target.hostname != origin.hostname or
                    target.port not in (None, 443) or target.username is not None or target.password is not None):
                raise ValueError("Refused a request outside the configured Amazon HTTPS origin")
            # Covers direct form/image requests and every redirect, not just the
            # public AmazonSession.request wrapper. No unlimited network waits.
            kwargs["timeout"] = (10, 30)
            capture = getattr(self.bridge_session, 'bridge_capture', None)
            if capture:
                from urllib3.util import Timeout
                capture.check_deadline()
                remaining = capture.deadline - time.monotonic()
                kwargs['timeout'] = Timeout(total=max(0.001, remaining), connect=min(10, max(0.001, remaining)), read=min(30, max(0.001, remaining)))
            kwargs["verify"] = True
            kwargs["proxies"] = {}
            return super().send(request, **kwargs)

    class ObservedSession(session_class):
        # SignInError has no response metadata. Keep the structured response
        # from the public request API, not exception text, for classification.
        last_response = None

        def _create_session(self):
            client = super()._create_session()
            # Ignore ambient proxy/CA settings and .netrc authentication.
            client.trust_env = False
            adapter = AmazonOnlyAdapter()
            adapter.bridge_session = self
            client.mount("https://", adapter)
            client.mount("http://", adapter)
            return client

        def _process_forms(self, response):
            for form in self.auth_forms:
                if isinstance(form, CaptchaForm) or (not browser_login and isinstance(form, (AcicAuthBlocker, JSAuthBlocker))):
                    try:
                        selected = form.select_form(self, response.parsed)
                    except AmazonAuthSignInError as error:
                        # The pinned JS/ACIC blockers raise on recognized markup.
                        raise LoginRequired("Amazon browser challenge") from error
                    if selected:
                        # Do not open image viewers/browsers or contact paid solvers.
                        raise LoginRequired("Amazon CAPTCHA challenge")
            return super()._process_forms(response)

        def request(self, *args, **kwargs):
            self.last_response = None
            capture = getattr(self, 'bridge_capture', None)
            if capture:
                capture.last_status = None
            if interactive:
                kwargs['persist_cookies'] = False
            self.last_response = super().request(*args, **kwargs)
            if capture:
                capture.last_status = self.last_response.response.status_code
            # login() processes forms without checking the HTTP status first.
            # Do not prompt or treat error-page markup as authentication evidence.
            self.last_response.response.raise_for_status()
            return self.last_response

    forms = browser_auth_forms(config, session_class, origin) if browser_login else None
    return ObservedSession(config=config, io=IODefault() if interactive else NonInteractiveIO(),
                           debug=False, auth_forms=forms)


def order_summaries(orders, year, account_only, capture):
    # get_orders is eager: use the supported cursor API with one page per call.
    cursor = None
    cursors = set()
    for _ in range(200):
        capture.auth_stage = 'order_list'
        capture.acquisition['orders']['stage'] = 'order_list'
        capture.check_deadline()
        page = orders.get_orders_page(year=year, full_details=False, limit=1, cursor=cursor,
                                      family_member_id='self' if account_only else None)
        capture.acquisition['orders']['successful'] = True
        yield from page.items
        cursor = page.cursor
        if not cursor:
            return
        signature = json.dumps(cursor, sort_keys=True)
        if signature in cursors:
            raise CaptureStopped('repeated_cursor')
        cursors.add(signature)
    raise CaptureStopped('page_budget')


def acquisition_failure(capture, source, stage, error):
    from amazonauth.exception import AmazonAuthRedirectError, AmazonAuthSignInError
    # SignInError also represents upstream HTTP/unknown-layout failures. It is
    # a stop signal, not evidence of a named refresh-required page.
    auth = isinstance(error, (LoginRequired, AmazonAuthRedirectError))
    rate_limited = getattr(capture, 'last_status', None) == 429 or getattr(getattr(error, 'response', None), 'status_code', None) == 429
    reason = ('authentication' if auth else 'rate_limited' if rate_limited else 'load_failure' if isinstance(error, TransactionLoadFailure)
              else error.reason if isinstance(error, CaptureStopped) else 'source_failure')
    capture.acquisition[source].update(failure=reason, stage=stage)
    if source == 'orders':
        error_kind = type(error).__name__
        if error_kind not in {'KeyError', 'TypeError', 'ValueError', 'AttributeError', 'JSONDecodeError',
                              'AmazonAuthError', 'AmazonAuthRedirectError', 'LoginRequired', 'CaptureStopped',
                              'ConnectionError', 'Timeout', 'HTTPError', 'RetrievalLimitExceeded'}:
            error_kind = 'other'
        status = getattr(getattr(error, 'response', None), 'status_code', None) or getattr(capture, 'last_status', None)
        print(json.dumps(dict(operation='order_failure', stage=stage, reason=reason, error_kind=error_kind,
                              status=status, prior_success=capture.acquisition[source]['successful']),
                         separators=(',', ':')), file=sys.stderr)
    if auth:
        capture.auth_error = LoginRequired('Amazon sign-in is required') if isinstance(error, AmazonAuthRedirectError) else error
    return auth or isinstance(error, AmazonAuthSignInError) or reason == 'rate_limited'


def authentication_diagnostic(error, stage):
    # Fixed signals only; never forward exception or upstream prompt text.
    trigger = {
        'Amazon authentication requires interactive input': 'interactive_input',
        'Amazon browser challenge': 'browser_challenge',
        'Amazon CAPTCHA challenge': 'captcha',
        'Amazon payments requires sign-in confirmation': 'payment_signin_redirect',
        'Amazon sign-in is required': 'signin_redirect',
        'Amazon rejected sign-in': 'signin_rejected',
    }.get(str(error), 'unknown')
    if stage not in {'session_login', 'order_list', 'order_detail', 'payment_history', 'order_payment_ledger'}:
        stage = 'unknown'
    print(json.dumps(dict(operation='authentication_required', stage=stage, trigger=trigger)), file=sys.stderr)


def retained_events(capture, key):
    events = capture.events.get(key, [])
    counts = {}
    for event in events:
        counts[event['key']] = counts.get(event['key'], 0) + 1
    return [dict(event, complete=event['complete'] and counts[event['key']] == 1) for event in events]


def load_history(config_path, look_back_days, account_only=False, transaction_evidence=False, outcomes=None, cancellations=None, capture=None, skip_orders=False):
    session = create_session(config_path)
    capture = capture or PaymentCapture(look_back_days, requested=transaction_evidence)
    session.bridge_capture = capture
    config = session.config
    orders_class = getattr(importlib.import_module("amazonorders.orders"), "AmazonOrders")
    auth_errors = importlib.import_module("amazonauth.exception")
    try:
        if getattr(capture, 'raw_cache_settings', None):
            path, retention = capture.raw_cache_settings
            capture.raw_cache = RawPaymentCache(path, config_path, config, retention, account_only)
            capture.cache_raw([])  # Validate/prune optional storage before acquisition.
        capture.auth_stage = 'session_login'
        session.login()
        orders = orders_class(session, config=config)
        cutoff = dt.date.today() - dt.timedelta(days=look_back_days)
        # Fetch all calendar years covering the window, then filter locally.
        # None selects the whole Household; "self" selects only this account.
        history = []
        seen = set()
        summary_facts = {}
        detail_attempts = 0
        stopped = False
        try:
            for year in ([] if skip_orders else range(cutoff.year, dt.date.today().year + 1)):
                capture.auth_stage = 'order_list'
                summaries = order_summaries(orders, year, account_only, capture)
                for order in summaries:
                    placed = date_value(value(order, "order_placed_date"))
                    number = value(order, "order_number")
                    if not placed or placed < cutoff or not number:
                        continue
                    if value(order, "cancelled"):
                        if cancellations is not None:
                            existing = cancellations.get(number)
                            if not existing and len(cancellations) >= 200:
                                raise RetrievalLimitExceeded("Cancellation bound")
                            cancellations[number] = min(existing, str(placed)) if existing else str(placed)
                        continue
                    facts = [str(placed), cents(value(order, "grand_total"))]
                    if number in seen:
                        if summary_facts[number] != facts:
                            next(o for o in history if value(o, "order_number") == number).bridge_conflicting_summary = True
                        continue
                    summary_facts[number] = facts
                    if detail_attempts >= 200:
                        raise RetrievalLimitExceeded("Order detail bound")
                    detail_attempts += 1
                    capture.auth_stage = 'order_detail'
                    capture.acquisition['orders']['stage'] = 'order_detail'
                    history.append(orders._build_order(order.parsed, full_details=True, current_index=order.index))
                    seen.add(number)
                    capture.acquisition['orders']['successful'] = True
        except Exception as error:
            if outcomes is None:
                raise
            stopped = acquisition_failure(capture, 'orders', capture.auth_stage, error)
            if stopped and not capture.acquisition['orders']['successful']:
                raise
            outcomes['orders'] = 'partial' if history or cancellations else 'failed'
        if skip_orders:
            outcomes['orders'] = 'skipped'
        if cancellations:
            history = [order for order in history if value(order, "order_number") not in cancellations]
            seen.difference_update(cancellations)
        if transaction_evidence and not stopped:
            payment_failed = False
            try:
                capture.auth_stage = 'payment_history'
                recent = payment_history(session, look_back_days)
            except Exception as error:
                stopped = acquisition_failure(capture, 'payments', 'global', error)
                capture.failure(error)
                if stopped and not (history or cancellations or capture.acquisition['payments']['successful']):
                    raise
                recent = retained_events(capture, 'global')
                payment_failed = True
                outcomes['payments'] = 'partial' if capture.observations or capture.acquisition['payments']['successful'] else 'failed'
            if not payment_failed and capture.data['mode'] == 'first_page':
                outcomes['payments'] = 'partial'
            by_id = {value(order, "order_number"): order for order in history}
            for event in recent:
                number = event["order_id"]
                if number not in by_id and re.fullmatch(r"(?:[0-9]{3}|D[0-9]{2})-[0-9]{7}-[0-9]{7}", str(number)):
                    # Recent charges outside purchase lookback still compete, but do
                    # not trigger purchase-detail backfill or authorize historical writes.
                    by_id[number] = {"order_number": number}
                    if detail_attempts < 200 and not skip_orders and outcomes['orders'] == 'success' and not payment_failed and not stopped and capture.data['mode'] == 'history' and re.fullmatch(r"\d{3}-\d{7}-\d{7}", str(number)) and any(e["order_id"] == number and (e["signed_cents"] or 0) > 0 and
                           date_value(e["date"]) >= cutoff for e in recent):
                        detail_attempts += 1
                        try:
                            capture.auth_stage = 'order_detail'
                            capture.acquisition['orders']['stage'] = 'order_detail'
                            by_id[number] = orders.get_order(number)
                            capture.acquisition['orders']['successful'] = True
                        except Exception as error:
                            stopped = acquisition_failure(capture, 'orders', 'order_detail', error)
                            outcomes['orders'] = 'partial' if any(value(o, 'order_placed_date') for o in by_id.values()) else 'failed'
            qualified_orders = {e['order_id'] for e in recent if e['complete']}
            ledger_attempts = 0
            ledger_load_failures = 0
            ledger_stopped = payment_failed
            ledger_error = None
            for number, order in sorted(by_id.items(), key=lambda entry: entry[0] not in qualified_orders):
                observed = [e for e in recent if e["order_id"] == number]
                charges = []
                complete = False
                if not stopped and not ledger_stopped and number in seen and capture.data['mode'] == 'history':
                    ledger_attempts += 1
                    try:
                        capture.auth_stage = 'order_payment_ledger'
                        ledger = payment_history(session, look_back_days, number)
                        complete = bool(ledger) and all(e["complete"] and e["order_id"] == number for e in ledger)
                        complete = complete and not any(number in row['order_ids'] and row['status'] != 'settled'
                                                        for row in capture.observations.values())
                        charges = [e for e in ledger if e['order_id'] == number]
                    except Exception as error:
                        stopped = acquisition_failure(capture, 'payments', 'ledger', error)
                        capture.failure(error)
                        ledger_error = error
                        if isinstance(error, TransactionLoadFailure):
                            ledger_load_failures += 1
                        ledger_stopped = stopped or not isinstance(error, TransactionLoadFailure) or ledger_load_failures >= capture.ledger_failure_limit
                        payment_failed = True
                        outcomes['payments'] = 'partial' if capture.observations or capture.acquisition['payments']['successful'] else 'failed'
                        charges = [e for e in retained_events(capture, number) if e['order_id'] == number]
                        print(json.dumps(dict(operation='ledger_policy', action='stop' if ledger_stopped else 'continue_bounded',
                                              reason='failure_budget' if ledger_load_failures >= capture.ledger_failure_limit else capture.acquisition['payments']['failure'],
                                              attempts=ledger_attempts, load_failures=ledger_load_failures,
                                              limit=capture.ledger_failure_limit, qualified_global=number in qualified_orders, cooldown='unchanged')), file=sys.stderr)
                # A single charge in each source can corroborate despite date
                # differences. Never collapse repeated occurrences within a source.
                observed_charges = [e for e in observed if (e["signed_cents"] or 0) < 0]
                if (len(observed_charges) == len(charges) == 1 and
                        all(observed_charges[0][field] == charges[0][field] for field in
                            ("order_id", "signed_cents", "payment_identity", "currency"))):
                    global_charge, ledger_charge = observed_charges[0], charges[0]
                    charges = [dict(ledger_charge, key=global_charge["key"], date=global_charge["date"],
                                    matching_dates=sorted({global_charge["date"], ledger_charge["date"]}))]
                complete = complete and all(any(c["key"] == e["key"] for c in charges) for e in observed_charges)
                # Corroborating histories describe the same occurrences. Retain the
                # larger multiplicity for each key; indistinguishable duplicates stay unsafe.
                versions = {}
                for source, events in enumerate((observed, charges)):
                    for event in events:
                        versions.setdefault(event["key"], [[], []])[source].append(event)
                combined = []
                for global_copies, order_copies in versions.values():
                    copies = max((global_copies, order_copies), key=len)
                    valid = len(copies) == 1 and all(e["complete"] for e in global_copies + order_copies)
                    for event in copies:
                        merged = dict(event, complete=valid)
                        dates = {date for e in global_copies + order_copies for date in e.get("matching_dates", [e["date"]])}
                        if len(dates) > 1:
                            merged["matching_dates"] = sorted(dates)
                        if ((event["signed_cents"] or 0) < 0 and event["order_id"] not in seen or
                                (event["signed_cents"] or 0) > 0 and date_value(event["date"]) < cutoff):
                            merged["competition_only"] = True
                            if outcomes is not None:
                                if (event["signed_cents"] or 0) > 0:
                                    merged["competition_reason"] = "historical_refund"
                                elif cancellations and event["order_id"] in cancellations:
                                    merged["competition_reason"] = "cancelled_order"
                                elif outcomes['orders'] != 'success':
                                    merged["competition_reason"] = "order_traversal_failed"
                                else:
                                    merged["competition_reason"] = "outside_purchase_scope"
                        combined.append(merged)
                complete = complete and all(e["complete"] for e in combined if (e["signed_cents"] or 0) < 0)
                if isinstance(order, dict):
                    order["bridge_payment_events"] = combined
                    order["bridge_payments_complete"] = complete
                else:
                    order.bridge_payment_events = combined
                    order.bridge_payments_complete = complete
            if ledger_error is not None:
                capture.failure(ledger_error)
            history = list(by_id.values())
            capture.data['order_ledgers_complete'] = not stopped and not skip_orders and not payment_failed and capture.data['mode'] == 'history' and all(value(o, 'bridge_payments_complete') is True for o in history if value(o, 'order_number') in seen)
        elif transaction_evidence:
            outcomes['payments'] = 'failed'
            capture.failure(LoginRequired('Amazon sign-in is required') if capture.acquisition['orders']['failure'] == 'authentication'
                            else CaptureStopped('transport_failure'))
            capture.data['terminal_stage'] = 'global_bootstrap'
        for order in history:
            eligible = value(order, "order_number") in seen
            if isinstance(order, dict):
                order["bridge_purchase_eligible"] = eligible
            else:
                order.bridge_purchase_eligible = eligible
        return history
    except auth_errors.AmazonAuthRedirectError as error:
        raise LoginRequired("Amazon sign-in is required") from error
    except auth_errors.AmazonAuthSignInError as error:
        # Upstream also raises SignInError for HTTP failures, unknown HTML,
        # exhausted retries and unsupported flows. Only a successful response
        # with both a credential form and its error box is a recognized rejection.
        response = session.last_response
        if response is not None and response.response.ok and response.parsed is not None:
            select_one = importlib.import_module("amazonauth.util").select_one
            selectors = config.selectors
            if (select_one(response.parsed, selectors.DEFAULT_ERROR_TAG_SELECTOR) is not None and
                    (select_one(response.parsed, selectors.SIGN_IN_FORM_SELECTOR) is not None or
                     select_one(response.parsed, selectors.CLAIM_FORM_SELECTOR) is not None)):
                raise LoginRequired("Amazon rejected sign-in") from error
        raise
    finally:
        session.session.close()


def preflight(config_path):
    module = importlib.import_module("amazonorders")
    print(json.dumps({"schema_version": SCHEMA_VERSION, "package_version": getattr(module, "__version__", "unknown"), "config_path": config_path}))


def history_records(history, look_back_days, outcomes, capture):
    cutoff = dt.date.today() - dt.timedelta(days=look_back_days)
    unique = {}
    for order in history:
        record = serialize(order)
        order_date = date_value(record["order_placed_date"])
        if record["payment_events"] and record["order_number"]:
            unique[record["order_number"]] = record
        elif (order_date and order_date >= cutoff and record["order_number"] and
                isinstance(record["grand_total"], (int, float)) and record["grand_total"] > 0 and
                not record["cancelled"] and record["order_number"] not in unique):
            unique[record["order_number"]] = record
    return list(unique.values())


def main(argv=None):
    parser = argparse.ArgumentParser(description="Emit amazon-orders history as schema-v4 JSON.")
    parser.add_argument("--config-path", required=True)
    parser.add_argument("--look-back-days", type=int, default=30)
    parser.add_argument("--account-only", action="store_true", help="Exclude other Amazon Household members' orders.")
    parser.add_argument("--transaction-evidence", action="store_true", help="Retrieve bounded payment events in this authenticated session.")
    parser.add_argument('--skip-orders', action='store_true', help='Do not request order lists, details, or payment-driven detail backfill.')
    parser.add_argument("--capture-mode", choices=("history", "first_page"), default="history")
    parser.add_argument('--ledger-failure-limit', type=int, default=5, help='Stop ledger requests after this many refresh-required failures; successes do not count.')
    parser.add_argument("--timeout-seconds", type=int, default=300, help="Hard caller budget; reserve time for result serialization.")
    parser.add_argument('--raw-payment-cache', help='Protected raw JSON transaction cache; no page-level auth or cursor tokens.')
    parser.add_argument('--cache-retention-days', type=int, default=10, help='Expire raw rows by source date, matching the parsed cache.')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--preflight", action="store_true", help="Verify package/schema without fetching account data.")
    mode.add_argument("--login", action="store_true", help="Interactive password/OTP login with the bridge's network restrictions.")
    mode.add_argument("--browser-login", action="store_true", help="Manual login with fixed Chromium ACIC/JS handlers and cross-host HTTPS challenge resources.")
    mode.add_argument('--replay-payments', action='store_true', help='Offline parser report from raw cache; no login, network or cache writes.')
    parser.add_argument("--fresh-login", action="store_true", help="With a login mode, skip session reuse and sign in with fresh in-memory cookies; preserve the saved file on failure.")
    parser.add_argument('--debug', action='store_true', help='With a login mode, emit safe structured diagnostics; never enable upstream page or credential logging.')
    args = parser.parse_args(argv)
    if not 1 <= args.ledger_failure_limit <= 2147483647:
        parser.error('--ledger-failure-limit must be a positive 32-bit whole number')
    if args.fresh_login and not (args.login or args.browser_login):
        parser.error('--fresh-login requires --login or --browser-login')
    if args.debug and not (args.login or args.browser_login):
        parser.error('--debug requires --login or --browser-login')
    previous_logging_level = logging.root.manager.disable
    logging.disable(logging.CRITICAL)  # Upstream diagnostics can include account/page data.
    try:
        verify_runtime()
        if args.preflight:
            preflight(args.config_path)
            return 0
        if args.browser_login:
            if not sys.stdin.isatty():
                print("Amazon browser login requires an interactive terminal", file=sys.stderr)
                return 1
            for package, version in (("playwright", "1.65.2"), ("greenlet", "3.5.6")):
                try:
                    installed = importlib.metadata.version(package)
                except importlib.metadata.PackageNotFoundError:
                    installed = None
                if installed != version:
                    print(f'Amazon browser login requires {package}=={version} in the selected interpreter; '
                          'use the environment installed from requirements-amazon-browser.txt.', file=sys.stderr)
                    return 1
        if args.login or args.browser_login:
            return manual_login(args.config_path, args.browser_login, args.fresh_login, args.debug)
        if args.look_back_days <= 0:
            raise ValueError("look-back-days must be positive")
        if args.replay_payments:
            if not args.raw_payment_cache:
                raise ValueError('Offline replay requires a raw payment cache')
            session = create_session(args.config_path)
            cache = RawPaymentCache(args.raw_payment_cache, args.config_path, session.config,
                                    args.cache_retention_days, args.account_only)
            capture = PaymentCapture(args.look_back_days, 'first_page', True, args.timeout_seconds)
            session.bridge_capture = capture
            try:
                payment_history(session, args.look_back_days, replay_rows=cache.access())
            except CaptureStopped as error:
                capture.failure(error)
            # Deliberately not an acquisition envelope: an offline replay
            # cannot become new production payment authority or clear cooldown.
            print(json.dumps(dict(replay=True, payment_capture=capture.data,
                                  payment_observations=capture.rows()), separators=(',', ':')))
            return 0
        outcomes = {'orders': 'success', 'payments': 'success' if args.transaction_evidence else 'not_requested'}
        cancellations = {}
        capture = PaymentCapture(args.look_back_days, args.capture_mode, args.transaction_evidence, args.timeout_seconds, args.ledger_failure_limit)
        if args.raw_payment_cache and args.transaction_evidence:
            capture.raw_cache_settings = (args.raw_payment_cache, args.cache_retention_days)
        history = load_history(args.config_path, args.look_back_days, args.account_only, args.transaction_evidence, outcomes, cancellations, capture, args.skip_orders)
        if getattr(capture, 'auth_error', None) is not None:
            authentication_diagnostic(capture.auth_error, capture.auth_stage)
        envelope = {'schema_version': SCHEMA_VERSION, 'orders': history_records(history, args.look_back_days, outcomes, capture),
                    'outcomes': outcomes, 'payment_capture': capture.data, 'payment_observations': capture.rows(),
                    'acquisition': capture.acquisition,
                    'cancellations': [{'order_number': key, 'order_placed_date': date} for key, date in cancellations.items()]}
        print(json.dumps(envelope, default=str, separators=(",", ":")))
        if capture.acquisition['payments']['failure'] == 'load_failure' and capture.acquisition['payments']['stage'] == 'global':
            print('Amazon transaction_load_failure; transactions did not load after one refresh', file=sys.stderr)
            return TRANSACTION_LOAD_FAILURE_EXIT_CODE
        return 0
    except LoginRequired as error:
        authentication_diagnostic(error, getattr(locals().get('capture'), 'auth_stage', 'unknown'))
        print("Amazon login required; use --login or the optional --browser-login with the same --config-path; unattended browser/CAPTCHA flows are disabled", file=sys.stderr)
        return LOGIN_REQUIRED_EXIT_CODE
    except TransactionLoadFailure:
        print("Amazon transaction_load_failure; transactions did not load after one refresh", file=sys.stderr)
        return TRANSACTION_LOAD_FAILURE_EXIT_CODE
    except Exception:
        if args.browser_login:
            print("Amazon browser login failed; check the browser requirements lock, Chromium sandbox and supported challenge restrictions", file=sys.stderr)
        else:
            print("amazon-orders bridge failed; check runtime configuration and Amazon availability", file=sys.stderr)
        return 1
    finally:
        logging.disable(previous_logging_level)


if __name__ == "__main__":
    sys.exit(main())
