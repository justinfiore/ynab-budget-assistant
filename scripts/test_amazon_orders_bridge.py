import datetime as dt
import importlib.util
import io
import json
import logging
import os
import tempfile
import sys
import types
import unittest
from contextlib import ExitStack, redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import AsyncMock, MagicMock, patch

SPEC = importlib.util.spec_from_file_location("bridge", "scripts/amazon_orders_bridge.py")
bridge = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(bridge)


class SignInError(Exception):
    pass


class RedirectError(SignInError):
    pass


class Order:
    def __init__(self, number, date, total, items=None, cancelled=False, payment_method=None, last_four=None):
        self.order_number = number
        self.order_placed_date = date
        self.grand_total = total
        self.items = items or []
        self.cancelled = cancelled
        self.payment_method = payment_method
        self.payment_method_last_4 = last_four
        self.recipient = "must-not-be-serialized"
        self.shipping_address = "must-not-be-serialized"
        self.parsed = self
        self.index = 0


class Item:
    def __init__(self, title, asin, price, quantity=None):
        self.title, self.asin, self.price, self.quantity = title, asin, price, quantity


class BridgeTests(unittest.TestCase):
    def run_bridge(self, history_by_year=None, arguments=(), session_error=None, history_error=None, household_orders=(), challenge=False, detail_error_after=None, payment_session=None, detail_error=None):
        calls = []
        self.details = []
        root = types.ModuleType("amazonorders")
        root.__version__ = "6.0.4"
        conf = types.ModuleType("amazonorders.conf")
        conf.AmazonOrdersConfig = lambda **_: object()
        session = types.ModuleType("amazonorders.session")
        closed = []
        class Session:
            def __init__(self, **kwargs):
                self.is_authenticated = False
                self.io = kwargs.get("io")
                self.config = object()
                self.session = types.SimpleNamespace(close=lambda: closed.append(True))
                if payment_session:
                    self.config = payment_session.config
                    self.post = payment_session.post
                    self.check_response = payment_session.check_response

            def login(self):
                if challenge:
                    self.io.echo("Authentication challenge")
                    logging.getLogger("amazonauth.fixture").warning("sensitive challenge data")
                    self.io.prompt("sensitive challenge data", type=str)
                if session_error:
                    raise session_error
                self.is_authenticated = True

        session.AmazonSession = Session
        orders = types.ModuleType("amazonorders.orders")

        def history(**kwargs):
            calls.append(kwargs)
            if history_error:
                raise history_error
            own_orders = (history_by_year or {}).get(kwargs["year"], [])
            return own_orders + (list(household_orders) if kwargs["family_member_id"] is None else [])

        def order_client(amazon_session, **kwargs):
            def authenticated_history(**filters):
                if not amazon_session.is_authenticated:
                    raise RuntimeError("Call AmazonSession.login() to authenticate first.")
                return types.SimpleNamespace(cursor=None, items=history(**{k: v for k, v in filters.items() if k not in ('limit', 'cursor')}))
            def details(parsed, **kwargs):
                self.details.append(parsed.order_number)
                if len(self.details) == detail_error_after:
                    raise detail_error or RuntimeError('fixture detail failure')
                return parsed
            def old_details(number):
                self.details.append(number)
                return Order(number, dt.date.today() - dt.timedelta(days=500), 65)
            return types.SimpleNamespace(get_orders_page=authenticated_history, _build_order=details, get_order=old_details)

        orders.AmazonOrders = order_client
        output, errors = io.StringIO(), io.StringIO()
        auth_errors = types.ModuleType("amazonauth.exception")
        auth_errors.AmazonAuthSignInError = SignInError
        auth_errors.AmazonAuthRedirectError = RedirectError
        modules = {"amazonorders": root, "amazonorders.conf": conf, "amazonorders.session": session,
                   "amazonorders.orders": orders, "amazonauth.exception": auth_errors}
        with patch.dict(sys.modules, modules), patch.object(bridge, "verify_runtime"), \
                patch.object(bridge, "create_session", return_value=Session(io=bridge.NonInteractiveIO())), \
                redirect_stdout(output), redirect_stderr(errors):
            code = bridge.main(["--config-path", "/safe/config.yml", *arguments])
        self.assertEqual([] if '--preflight' in arguments else [True], closed)
        return code, output.getvalue(), errors.getvalue(), calls

    def test_auth_exit_reports_fixed_stage_and_trigger_without_exception_text(self):
        for kwargs, stage, trigger in [
                ({'challenge': True}, 'session_login', 'interactive_input'),
                ({'session_error': RedirectError('private-url?secret')}, 'session_login', 'signin_redirect'),
                ({'history_error': RedirectError('private-url?secret')}, 'order_list', 'signin_redirect'),
                ({'session_error': bridge.LoginRequired('Amazon browser challenge')}, 'session_login', 'browser_challenge'),
                ({'session_error': bridge.LoginRequired('Amazon CAPTCHA challenge')}, 'session_login', 'captcha'),
                ({'session_error': bridge.LoginRequired('private-exception')}, 'session_login', 'unknown')]:
            with self.subTest(stage=stage, trigger=trigger):
                code, output, errors, _ = self.run_bridge(**kwargs)
                self.assertEqual(3, code)
                self.assertEqual('', output)
                self.assertEqual(dict(operation='authentication_required', stage=stage, trigger=trigger),
                                 next(json.loads(line) for line in errors.splitlines() if line.startswith('{')
                                      and json.loads(line).get('operation') == 'authentication_required'))
                self.assertNotIn('private-', errors)
                self.assertNotIn('sensitive challenge data', errors)

    def test_exact_inclusive_boundaries_across_years_and_deduplicates(self):
        for today, expected_years in [(dt.date(2026, 11, 21), [2025, 2026]),
                                      (dt.date(2027, 1, 1), [2025, 2026, 2027])]:
            with self.subTest(today=today):
                class FrozenDate(dt.date):
                    @classmethod
                    def today(cls):
                        return cls(today.year, today.month, today.day)
                cutoff = today - dt.timedelta(days=400)
                history = {
                    cutoff.year: [Order("first", cutoff.isoformat(), 1),
                                  Order("outside", (cutoff - dt.timedelta(days=1)).isoformat(), 1)],
                    today.year: [Order("last", today.isoformat(), 2), Order("first", today.isoformat(), 9)],
                }
                clock = types.SimpleNamespace(date=FrozenDate, datetime=dt.datetime, timedelta=dt.timedelta)
                with patch.object(bridge, "dt", clock):
                    code, output, errors, calls = self.run_bridge(history, ["--look-back-days", "400"])
                self.assertEqual((0, ""), (code, errors))
                self.assertEqual(expected_years, [call["year"] for call in calls])
                self.assertTrue(all(not call["full_details"] for call in calls))
                self.assertTrue(all(call["family_member_id"] is None for call in calls))
                self.assertEqual(["first", "last"], self.details)
                self.assertEqual(["first", "last"], [record["order_number"] for record in json.loads(output)["orders"]])

    def test_household_orders_are_included_by_default_and_can_be_excluded(self):
        today = dt.date.today()
        own = {today.year: [Order("own", today, 12.34)]}
        household = [Order("partner", today, 56.78)]
        for arguments, expected in [((), ["own", "partner"]), (["--account-only"], ["own"])]:
            with self.subTest(arguments=arguments):
                code, output, errors, _ = self.run_bridge(own, arguments, household_orders=household)
                self.assertEqual((0, ""), (code, errors))
                self.assertEqual(expected, [order["order_number"] for order in json.loads(output)["orders"]])

    def test_serializes_complete_items_payment_and_missing_quantity(self):
        today = dt.date.today()
        order = Order("complete", today, 42.17, [Item("First", "ASIN1", 1.25, 2), Item("Second", "ASIN2", 40.92)], payment_method="Visa", last_four="0012")
        code, output, errors, _ = self.run_bridge({today.year: [order]})
        record = json.loads(output)["orders"][0]
        self.assertEqual(0, code)
        self.assertEqual("", errors)
        self.assertEqual("Visa", record["payment_method"])
        self.assertEqual("0012", record["payment_method_last_4"])
        self.assertEqual([{"title": "First", "asin": "ASIN1", "price": 1.25, "quantity": 2}, {"title": "Second", "asin": "ASIN2", "price": 40.92, "quantity": None}], record["items"])
        self.assertIsNone(record["financial_evidence"]["items"][1]["cents"])
        self.assertFalse(record["financial_evidence"]["complete"])
        self.assertEqual("python:visa:0012", record["financial_evidence"]["payment_identity"])
        self.assertTrue(record["financial_evidence"]["purchase_eligible"])
        self.assertNotIn("recipient", json.dumps(record))
        self.assertNotIn("shipping_address", json.dumps(record))

    def test_excludes_cancelled_invalid_duplicate_and_returns_empty_successfully(self):
        today = dt.date.today()
        history = {today.year: [Order("kept", today, 1), Order("kept", today, 2), Order("cancelled", today, 1, cancelled=True), Order(None, today, 1), Order("zero", today, 0), Order("missing-date", None, 2), Order("invalid-date", "not-a-date", 3), Order("cancelled-no-date", None, 4, cancelled=True), Order("after-invalid", today, 5)]}
        code, output, errors, _ = self.run_bridge(history)
        self.assertEqual(0, code)
        self.assertEqual("", errors)
        self.assertEqual(["kept", "after-invalid"], [record["order_number"] for record in json.loads(output)["orders"]])
        code, output, errors, _ = self.run_bridge({today.year: []})
        self.assertEqual((0, ""), (code, errors))
        self.assertEqual(4, json.loads(output)['schema_version'])
        self.assertEqual([], json.loads(output)['orders'])

    def test_authentication_challenge_fails_without_prompting_or_stdout(self):
        with patch("builtins.input", side_effect=AssertionError("must not prompt")):
            code, output, errors, _ = self.run_bridge(challenge=True)
        self.assertEqual((3, ""), (code, output))
        self.assertNotIn("Authentication challenge", errors)
        self.assertIn("Amazon login required", errors)
        self.assertNotIn("sensitive challenge data", errors)

    def test_negotiated_cancellations_survive_display_filter_and_override_active_duplicate(self):
        today = dt.date.today()
        number = '113-8849250-2919462'
        history = {today.year: [Order(number, today, 5), Order(number, today, 5, cancelled=True)]}
        code, output, _, _ = self.run_bridge(history)
        result = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual([{'order_number': number, 'order_placed_date': str(today)}], result['cancellations'])
        self.assertEqual([], result['orders'])
        self.assertEqual({'orders': 'success', 'payments': 'not_requested'}, result['outcomes'])

    def test_only_explicit_redirect_errors_require_login_without_response_evidence(self):
        for error in [RedirectError('redirect'), SignInError('rejected'),
                      SignInError('Amazon login required'), RuntimeError('network unavailable'), ValueError('parse failed')]:
            for stage in ['session_error', 'history_error']:
                with self.subTest(error=error, stage=stage):
                    code, output, errors, _ = self.run_bridge(**{stage: error})
                    independent = stage == 'history_error' and not isinstance(error, SignInError)
                    self.assertEqual(0 if independent else 3 if isinstance(error, RedirectError) else 1, code)
                    if not independent:
                        self.assertEqual('', output)
                    self.assertEqual(isinstance(error, RedirectError), 'Amazon login required' in errors)

    def test_negotiated_outcomes_keep_independent_results(self):
        today = dt.date.today()
        number = '113-8849250-2919462'
        event = {'key': 'fixture', 'order_id': number, 'date': str(today), 'signed_cents': -100,
                 'payment_identity': 'python:visa:1234', 'currency': 'USD', 'complete': True, 'source': 'python'}
        with patch.object(bridge, 'payment_history', return_value=[event]) as payments:
            code, output, _, _ = self.run_bridge(arguments=['--transaction-evidence'],
                                                  history_error=RuntimeError('order failure'))
        result = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual({'orders': 'failed', 'payments': 'success'}, result['outcomes'])
        self.assertEqual(1, payments.call_count)
        self.assertTrue(result['orders'][0]['payment_events'][0]['competition_only'])
        self.assertEqual('order_traversal_failed', result['orders'][0]['payment_events'][0]['competition_reason'])
        self.assertFalse(result['orders'][0]['financial_evidence']['purchase_eligible'])

        with patch.object(bridge, 'payment_history', side_effect=RuntimeError('payment failure')):
            code, output, _, _ = self.run_bridge({today.year: [Order(number, today, 1)]},
                                                  ['--transaction-evidence'])
        result = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual({'orders': 'success', 'payments': 'failed'}, result['outcomes'])
        self.assertEqual([], result['orders'][0]['payment_events'])
        self.assertFalse(result['orders'][0]['financial_evidence']['payments_complete'])

        code, output, _, _ = self.run_bridge()
        self.assertEqual(0, code)
        self.assertEqual({'orders': 'success', 'payments': 'not_requested'}, json.loads(output)['outcomes'])

    def test_negotiated_partial_failure_cannot_reset_the_detail_budget(self):
        today = dt.date.today()
        refund_id = '113-9999999-9999999'
        event = {'key': 'refund', 'order_id': refund_id, 'date': str(today), 'signed_cents': 100,
                 'payment_identity': 'python:visa:1234', 'currency': 'USD', 'complete': True, 'source': 'python'}
        for count, fail_after, expected_code, expected_calls in [(201, None, 0, 200), (200, 200, 0, 200), (199, None, 0, 200)]:
            with self.subTest(count=count, fail_after=fail_after):
                history = {today.year: [Order(f'113-{i:07d}-0000000', today, 1) for i in range(count)]}
                with patch.object(bridge, 'payment_history', side_effect=lambda session, days, order_id=None: [] if order_id else [event]):
                    code, output, _, _ = self.run_bridge(history, ['--transaction-evidence'],
                                                        detail_error_after=fail_after)
                self.assertEqual(expected_calls, len(self.details))
                self.assertEqual(expected_code, code)
                if code:
                    self.assertEqual('', output)

    def test_negotiated_load_failure_retains_only_order_facts(self):
        today = dt.date.today()
        number = '113-8849250-2919462'
        with patch.object(bridge, 'payment_history', side_effect=bridge.TransactionLoadFailure()) as payments:
            code, output, _, _ = self.run_bridge({today.year: [Order(number, today, 1)]},
                                                  ['--transaction-evidence'])
        result = json.loads(output)
        self.assertEqual(4, code)
        self.assertEqual(1, payments.call_count)
        self.assertEqual({'orders': 'success', 'payments': 'failed'}, result['outcomes'])
        self.assertEqual(number, result['orders'][0]['order_number'])
        self.assertEqual([], result['orders'][0]['payment_events'])
        self.assertFalse(result['orders'][0]['financial_evidence']['payments_complete'])

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install requirements-amazon-orders.txt for the real-library contract test")
    def test_real_library_classifies_response_evidence_not_sign_in_exception_text(self):
        from amazonorders.orders import AmazonOrders
        from requests import Response

        sign_in = '''<form name="signIn" method="post" action="/ap/signin">
            <input name="email" value=""><input name="password" value=""></form>'''
        rejected = '<div id="auth-error-message-box">Fixture rejected credentials</div>' + sign_in
        greeting = '<span id="nav-link-accountList-nav-line-1">Hello, Fixture</span>'
        otp = '<form id="auth-mfa-form"><input name="otpCode" value=""></form>'

        def response(status, html, path="/ap/signin"):
            result = Response()
            result.status_code = status
            result.url = "https://www.amazon.com" + path
            result._content = html.encode()
            return result

        cases = [
            ("503", [response(503, "Service unavailable")], False, 1),
            ("unknown HTML", [response(200, "Unknown page: Amazon login required")], False, 1),
            ("error box without credential form", [response(200, rejected.split('<form')[0])], False, 1),
            ("interactive OTP", [response(200, otp)], False, 3),
            ("CAPTCHA", [response(200, '<form action="/errors/validateCaptcha"><input id="captchacharacters"></form>')], False, 3),
            ("browser challenge", [response(200, '<div id="aa-challenge-page-captcha-container"></div>')], False, 3),
            ("rejected credentials", [response(200, sign_in), response(200, rejected)], True, 3),
            ("503 with auth markup", [response(200, sign_in), response(503, rejected)], True, 1),
            ("503 with OTP markup", [response(503, otp)], False, 1),
            ("403 with auth markup", [response(403, rejected)], True, 1),
            ("unknown HTML after submission", [response(200, sign_in), response(200, "Unknown page")], True, 1),
            ("history redirect", [response(200, greeting, "/"), response(200, sign_in)], False, 3),
            ("history 503", [response(200, greeting, "/"), response(503, sign_in)], False, 0),
        ]
        for name, responses, credentials, expected in cases:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                config_path = os.path.join(directory, "config.yml")
                with open(config_path, "w") as config:
                    json.dump({"cookie_jar_path": os.path.join(directory, "cookies.json"),
                               "output_dir": directory, "max_auth_attempts": 2,
                               "auth_reattempt_wait": 0,
                               "username": "fixture@example.invalid" if credentials else None,
                               "password": "fixture-password" if credentials else None}, config)
                output, errors = io.StringIO(), io.StringIO()

                async def history_redirect(client, *args, **kwargs):
                    # Use the real check_response, as real order-page retrieval does.
                    client.amazon_session.check_response(client.amazon_session.get("https://www.amazon.com/orders"))

                with patch.dict(os.environ, {}, clear=True), \
                        patch("requests.sessions.Session.request",
                              side_effect=[response(200, "Fixture home", "/"), *responses]) as http, \
                        patch.object(AmazonOrders, "_build_orders_async", history_redirect), \
                        patch("builtins.input", side_effect=AssertionError("must not prompt")), \
                        redirect_stdout(output), redirect_stderr(errors):
                    code = bridge.main(["--config-path", config_path])
                self.assertEqual(expected, code, errors.getvalue())
                if expected:
                    self.assertEqual("", output.getvalue())
                else:
                    self.assertEqual('failed', json.loads(output.getvalue())['outcomes']['orders'])
                self.assertEqual(expected == 3, "Amazon login required" in errors.getvalue())
                self.assertNotIn("Fixture rejected credentials", errors.getvalue())
                self.assertNotIn("fixture-password", errors.getvalue())
                self.assertEqual(1 + len(responses), http.call_count)

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install requirements-amazon-orders.txt for the real-library contract test")
    def test_real_library_fetches_details_only_inside_the_window(self):
        from requests import Response

        today = dt.date.today()
        cutoff = today - dt.timedelta(days=30)

        def card(number, placed):
            return f'''<div class="order-card">
                <span data-component="orderId">{number}</span>
                <span data-component="orderDate">{placed.isoformat()}</span>
                <div class="yohtmlc-order-total"><span class="value">$12.34</span></div>
                </div>'''

        first, last, old = "123-1234567-1234567", "234-2345678-2345678", "345-3456789-3456789"
        history = card(old, cutoff - dt.timedelta(days=1)) + card(first, cutoff) + card(last, today) + card(first, cutoff)
        requested_details = []

        def network(adapter, request, **kwargs):
            result = Response()
            result.status_code, result.url, result.request = 200, request.url, request
            if "/your-orders/orders" in request.url:
                html = history
            elif "/gp/your-account/order-details" in request.url:
                number = request.url.split("orderID=")[1]
                requested_details.append(number)
                html = '''<div id="orderDetails">
                    <span data-testid="payment-instrument-name">Visa</span>
                    <span data-testid="payment-instrument-number">ending in 0012</span>
                    </div>'''
            else:
                html = '<span id="nav-link-accountList-nav-line-1">Hello, Fixture</span>'
            result._content = html.encode()
            return result

        output, errors = io.StringIO(), io.StringIO()
        with tempfile.TemporaryDirectory() as directory:
            config_path = os.path.join(directory, "config.yml")
            with open(config_path, "w") as config:
                json.dump({"cookie_jar_path": os.path.join(directory, "cookies.json"), "output_dir": directory}, config)
            # Real login, history/summary/detail parsing, transport and output;
            # only the network is replaced. No real account or credentials.
            with patch.dict(os.environ, {}, clear=True), \
                    patch("requests.adapters.HTTPAdapter.send", autospec=True, side_effect=network), \
                    redirect_stdout(output), redirect_stderr(errors):
                code = bridge.main(["--config-path", config_path])
        self.assertEqual((0, ""), (code, errors.getvalue()))
        self.assertEqual([first, last], requested_details)
        records = json.loads(output.getvalue())["orders"]
        self.assertEqual([first, last], [order["order_number"] for order in records])
        self.assertEqual([12.34, 12.34], [order["grand_total"] for order in records])
        self.assertEqual(["0012", "0012"], [order["payment_method_last_4"] for order in records])

    def test_preflight_is_stdout_only_and_never_constructs_session(self):
        code, output, errors, calls = self.run_bridge(arguments=["--preflight"], session_error=RuntimeError("should not run"))
        self.assertEqual(0, code)
        self.assertEqual("", errors)
        self.assertEqual([], calls)
        payload = json.loads(output)
        self.assertEqual(4, payload["schema_version"])
        self.assertEqual("6.0.4", payload["package_version"])

    def test_import_session_and_upstream_failures_are_stderr_only(self):
        output, errors = io.StringIO(), io.StringIO()
        with patch("importlib.import_module", side_effect=ImportError("missing")), redirect_stdout(output), redirect_stderr(errors):
            code = bridge.main(["--config-path", "/safe/config.yml"])
        self.assertEqual((1, ""), (code, output.getvalue()))
        self.assertIn("bridge failed", errors.getvalue())
        for session_error, history_error in [(RuntimeError("authentication failed"), None), (None, RuntimeError("upstream failed"))]:
            code, output, errors, _ = self.run_bridge(session_error=session_error, history_error=history_error)
            if session_error:
                self.assertEqual((1, ""), (code, output))
                self.assertIn("bridge failed", errors)
            else:
                self.assertEqual(0, code)
                self.assertEqual('failed', json.loads(output)['outcomes']['orders'])

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_manual_login_verifies_reuses_and_recovers_without_losing_saved_cookies(self):
        from requests import Response

        greeting = '<span id="nav-link-accountList-nav-line-1">Hello, Fixture</span>'
        orders = '<div class="js-yo-container"><span class="num-orders">0 orders</span></div>'
        sign_in = '<form name="signIn" method="post" action="/ap/signin"><input name="email" value=""><input name="password" value=""></form>'
        cases = [
            ('reuse', 200, orders, None, 0, 0),
            ('fresh', 200, orders, None, 0, 1),
            ('recover', 200, orders, None, 0, 1),
            ('false_success', 200, sign_in, None, 3, 0),
            ('rejected', 200, sign_in, None, 3, 1),
            ('redirect', 302, '', '/ap/signin?private-token', 3, 1),
            ('unrelated_redirect', 302, orders, '/other', 1, 1),
            ('unknown', 200, greeting, None, 1, 1),
            ('503', 503, orders, None, 1, 1),
            ('challenge', 200, orders + '<div id="aa-challenge-page-captcha-container"></div>', None, 3, 1),
            ('signed_out', 200, orders + '<span id="nav-link-accountList-nav-line-1">Hello, sign in</span>', None, 3, 1),
            ('concurrent_save', 200, orders, None, 1, 1),
            ('existing_unavailable', 503, orders, None, 1, 0),
        ]
        for mode in ('--login', '--browser-login'):
            for name, status, html, location, expected, posts in cases:
                with self.subTest(mode=mode, case=name), tempfile.TemporaryDirectory() as directory:
                    cookie_path = os.path.join(directory, 'cookies.json')
                    config_path = os.path.join(directory, 'config.yml')
                    original = json.dumps({'x-main': 'stale-private-cookie'})
                    with open(cookie_path, 'w') as cookies:
                        cookies.write(original)
                    with open(config_path, 'w') as config:
                        json.dump({'cookie_jar_path': cookie_path,
                                   'username': None if name == 'reuse' else 'fixture@example.invalid',
                                   'password': None if name == 'reuse' else 'fixture-password', 'max_auth_attempts': 3,
                                   'auth_reattempt_wait': 0}, config)
                    requests = []
                    checks = []

                    def network(adapter, request, **kwargs):
                        requests.append(request)
                        result = Response()
                        result.status_code, result.url, result.request = 200, request.url, request
                        if '/your-orders/orders' in request.url:
                            checks.append(request)
                            if len(checks) == 1 and name not in ('reuse', 'fresh', 'existing_unavailable'):
                                result.status_code = 302
                                result.headers['Location'] = '/ap/signin?private-token'
                                body = ''
                            else:
                                result.status_code = status
                                body = html
                                if location:
                                    result.headers['Location'] = location
                                if name == 'concurrent_save':
                                    with open(cookie_path, 'w') as cookies:
                                        cookies.write('newer-private-cookie')
                                    os.utime(cookie_path, (2000000000, 2000000000))
                        elif request.method == 'POST':
                            self.assertNotIn('stale-private-cookie', request.headers.get('Cookie', ''))
                            body = greeting
                        elif '/ap/signin' in request.url:
                            if name != 'false_success':
                                self.assertNotIn('stale-private-cookie', request.headers.get('Cookie', ''))
                            body = greeting if name == 'false_success' else sign_in
                        else:
                            if name != 'false_success':
                                self.assertNotIn('stale-private-cookie', request.headers.get('Cookie', ''))
                            body = 'Fixture home'
                        result._content = body.encode()
                        return result

                    output, errors = io.StringIO(), io.StringIO()
                    versions = {'amazon-orders': '6.0.4', 'amazon-auth': '1.1.5',
                                'playwright': '1.65.2', 'greenlet': '3.5.6'}
                    # No challenge is executed here. The separate browser contract
                    # test covers actual handlers with a simulated browser engine.
                    with patch.dict(os.environ, {}, clear=True), \
                            patch.object(bridge.importlib.metadata, 'version', side_effect=versions.__getitem__), \
                            patch.object(bridge, 'browser_auth_forms', side_effect=lambda config, cls, origin: cls.default_auth_forms(config)), \
                            patch.object(sys.stdin, 'isatty', return_value=True), \
                            patch('requests.adapters.HTTPAdapter.send', autospec=True, side_effect=network), \
                            patch('builtins.input', side_effect=AssertionError('unexpected prompt')), \
                            patch.object(bridge.getpass, 'getpass', side_effect=AssertionError('unexpected password prompt')), \
                            redirect_stdout(output), redirect_stderr(errors):
                        code = bridge.main(['--config-path', config_path, mode,
                                            *(['--fresh-login'] if name == 'fresh' else [])])
                    self.assertEqual(expected, code, errors.getvalue())
                    self.assertFalse(any(line.startswith('{') for line in errors.getvalue().splitlines()))
                    self.assertEqual(posts, sum(request.method == 'POST' for request in requests))
                    self.assertFalse(any('/yourpayments/' in request.url for request in requests))
                    with open(cookie_path) as cookies:
                        saved = cookies.read()
                    if expected:
                        self.assertEqual('', output.getvalue())
                        self.assertEqual('newer-private-cookie' if name == 'concurrent_save' else original, saved)
                        self.assertIn('saved cookies were not replaced', errors.getvalue())
                    else:
                        self.assertIn('order-history session verified and saved', output.getvalue())
                        self.assertIn('payment access was not checked', output.getvalue())
                        self.assertEqual(0o600, os.stat(cookie_path).st_mode & 0o777)
                        self.assertEqual(name == 'reuse', 'stale-private-cookie' in saved)
                    for secret in ('stale-private-cookie', 'newer-private-cookie', 'fixture-password', 'private-token'):
                        self.assertNotIn(secret, output.getvalue() + errors.getvalue())

    def test_login_flags_are_rejected_outside_manual_login(self):
        for flag in ('--fresh-login', '--debug'):
            for mode in ([], ['--preflight'], ['--replay-payments']):
                with self.subTest(flag=flag, mode=mode), \
                        patch.object(bridge, 'create_session', side_effect=AssertionError('session accessed')), \
                        redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as error:
                    bridge.main(['--config-path', 'unused.yml', flag, *mode])
                self.assertEqual(2, error.exception.code)

    @unittest.skipUnless(importlib.util.find_spec('amazonorders'), 'install the reviewed requirements lock')
    def test_checkpoint_continues_with_guarded_amazon_requests(self):
        from requests import Response

        with tempfile.TemporaryDirectory() as directory:
            config_path = os.path.join(directory, 'config.yml')
            with open(config_path, 'w') as config:
                json.dump({'cookie_jar_path': os.path.join(directory, 'cookies.json')}, config)
            calls = []

            def network(adapter, request, **kwargs):
                calls.append((request.method, request.url))
                self.assertTrue(request.url.startswith('https://www.amazon.com/'))
                result = Response()
                result.status_code, result.request = 200, request
                if len(calls) == 1:
                    result.url = 'https://www.amazon.com/checkpoint/continue'
                    result._content = b'<input name="token" value="fixture">'
                else:
                    result.url, result._content = request.url, b'fixture'
                return result

            with patch.dict(os.environ, {}, clear=True), \
                    patch('requests.adapters.HTTPAdapter.send', autospec=True, side_effect=network):
                session = bridge.create_session(config_path)
                try:
                    response = session.get('https://www.amazon.com/your-orders/orders')
                finally:
                    session.session.close()
            self.assertEqual(200, response.response.status_code)
            self.assertEqual([('GET', 'https://www.amazon.com/your-orders/orders'),
                              ('POST', 'https://www.amazon.com/checkpoint/validate'),
                              ('GET', 'https://www.amazon.com/your-orders/orders')], calls)

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_credentials_and_otp_never_reach_unsafe_form_destinations(self):
        from amazonorders.orders import AmazonOrders
        from requests import Response

        destinations = ["https://collector.invalid/steal", "https://www.amazon.com.evil.invalid/steal",
                        "https://seller.amazon.com/steal", "http://www.amazon.com/steal",
                        "https://www.amazon.com:8443/steal", "https://user:pass@www.amazon.com/steal",
                        "https://www.amazon.co.uk/steal", "/ap/signin"]
        for kind in ("password", "otp", "interactive"):
            for destination in destinations:
                with self.subTest(kind=kind, destination=destination), tempfile.TemporaryDirectory() as directory:
                    config_path = os.path.join(directory, "config.yml")
                    with open(config_path, "w") as config:
                        json.dump({"cookie_jar_path": os.path.join(directory, "cookies.json")}, config)
                    sent = []

                    def network(adapter, request, **kwargs):
                        sent.append(request)
                        self.assertTrue(request.url.startswith("https://www.amazon.com/"))
                        if kind == 'interactive':
                            self.assertEqual((10, 30), kwargs['timeout'])
                        else:
                            self.assertLessEqual(kwargs['timeout'].connect_timeout, 10)
                            self.assertLessEqual(kwargs['timeout'].read_timeout, 30)
                            self.assertGreater(kwargs['timeout'].total, 0)
                            self.assertLessEqual(kwargs['timeout'].total, 295)
                        self.assertIs(True, kwargs["verify"])
                        self.assertEqual({}, kwargs["proxies"])
                        result = Response()
                        result.status_code, result.url, result.request = 200, request.url, request
                        if "/your-orders/orders" in request.url:
                            html = '<div class="js-yo-container"><span class="num-orders">0 orders</span></div>'
                        elif request.method == "POST":
                            html = '<span id="nav-link-accountList-nav-line-1">Hello, Fixture</span>'
                        elif "/ap/signin" in request.url:
                            attrs = 'id="auth-mfa-form"' if kind == "otp" else 'name="signIn"'
                            fields = '<input name="otpCode" value="">' if kind == "otp" else '<input name="email" value=""><input name="password" value="">'
                            html = f'<form {attrs} method="post" action="{destination}">{fields}</form>'
                        else:
                            html = "Fixture home"
                        result._content = html.encode()
                        return result

                    output, errors = io.StringIO(), io.StringIO()
                    env = {"AMAZON_USERNAME": "fixture@example.invalid", "AMAZON_PASSWORD": "fixture-password",
                           "AMAZON_OTP_SECRET_KEY": "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP", "HTTPS_PROXY": "http://proxy.invalid",
                           "REQUESTS_CA_BUNDLE": "/nonexistent/ca.pem"}
                    if kind == "interactive":
                        env = {}
                    with patch.dict(os.environ, env, clear=True), \
                            patch("requests.adapters.HTTPAdapter.send", autospec=True, side_effect=network), \
                            patch.object(AmazonOrders, "_build_orders_async", new_callable=AsyncMock, return_value=([], None, None, None)), \
                            patch("builtins.input", return_value="fixture@example.invalid"), \
                            patch.object(bridge.getpass, "getpass", return_value="fixture-password"), \
                            redirect_stdout(output), redirect_stderr(errors):
                        code = bridge.main(["--config-path", config_path, *(["--login"] if kind == "interactive" else [])])
                    allowed = destination == "/ap/signin"
                    self.assertEqual(0 if allowed else 1, code, errors.getvalue())
                    self.assertEqual(1 if allowed else 0, sum(r.method == "POST" for r in sent))
                    if allowed:
                        if kind == "interactive":
                            self.assertIn("Amazon order-history session verified and saved", output.getvalue())
                            cookies = os.path.join(directory, "cookies.json")
                            self.assertTrue(os.path.exists(cookies))
                            if os.name == "posix":
                                self.assertEqual(0o600, os.stat(cookies).st_mode & 0o777)
                            with open(cookies) as saved:
                                self.assertNotIn("fixture-password", saved.read())
                        else:
                            self.assertEqual([], json.loads(output.getvalue())["orders"])
                        submitted = next(request for request in sent if request.method == 'POST')
                        self.assertIn("otpCode=" if kind == "otp" else "password=fixture-password", submitted.body)
                    else:
                        self.assertEqual("", output.getvalue())
                    self.assertNotIn("fixture-password", errors.getvalue())
                    self.assertNotIn("JBSWY3DPEHPK3PXP", errors.getvalue())

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    @patch.dict(os.environ, {}, clear=True)
    def test_login_verification_reports_status_and_safe_redirect_without_saving_cookies(self):
        from requests import Response

        cases = [(429, None, 'none'), (503, None, 'none'),
                 (302, None, 'missing_location'),
                 (302, '/ap/signin?private-query', 'same_origin_signin'),
                 (307, '/private-path?private-query#private-fragment', 'same_origin_other'),
                 (302, 'https://www.amazon.com:443/private-path', 'same_origin_other'),
                 (302, 'https://collector.invalid/private-path', 'cross_origin'),
                 (302, 'http://www.amazon.com/private-path', 'unavailable'),
                 (302, 'https://www.amazon.com:8443/private-path', 'unsafe_destination'),
                 (302, 'https://private-user:private-pass@www.amazon.com/', 'unsafe_destination')]
        for status, location, classification in cases:
            with self.subTest(status=status, location=location), tempfile.TemporaryDirectory() as directory:
                config_path = os.path.join(directory, 'config.yml')
                cookie_path = Path(directory) / 'cookies.json'
                cookie_path.write_text('{}')
                with open(config_path, 'w') as config:
                    json.dump(dict(cookie_jar_path=str(cookie_path), username='fixture@example.invalid',
                                   password='fixture-password'), config)
                session = bridge.create_session(config_path, interactive=True)
                calls = []

                def network(adapter, request, **kwargs):
                    calls.append(request.url)
                    response = Response()
                    response.status_code, response.url, response.request = status, request.url, request
                    response._content = b'private-page-content'
                    if location:
                        response.headers['Location'] = location
                    return response

                output, errors = io.StringIO(), io.StringIO()
                before = cookie_path.stat().st_mtime_ns
                with patch.object(bridge, 'create_session', return_value=session), \
                        patch.object(session, 'login'), \
                        patch('requests.adapters.HTTPAdapter.send', autospec=True, side_effect=network), \
                        redirect_stdout(output), redirect_stderr(errors):
                    code = bridge.main(['--config-path', config_path, '--login', '--fresh-login', '--debug'])
                self.assertNotEqual(0, code)
                self.assertEqual([session.config.constants.SESSION_CHECK_URL], calls)
                diagnostic = next(json.loads(line) for line in errors.getvalue().splitlines() if line.startswith('{'))
                self.assertEqual('verify_final', diagnostic['stage'])
                self.assertEqual(None if classification == 'unavailable' else status, diagnostic['status'])
                self.assertEqual(classification, diagnostic['redirect'])
                self.assertEqual('', output.getvalue())
                self.assertNotIn('private-', errors.getvalue())
                self.assertNotIn('collector.invalid', errors.getvalue())
                self.assertEqual('{}', cookie_path.read_text())
                self.assertEqual(before, cookie_path.stat().st_mtime_ns)

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_bodyless_redirects_cannot_escape_the_selected_region(self):
        from requests import Response

        for destination in ["https://collector.invalid/", "https://www.amazon.com/", "https://www.amazon.co.uk/allowed"]:
            with self.subTest(destination=destination), tempfile.TemporaryDirectory() as directory:
                config_path = os.path.join(directory, "config.yml")
                with open(config_path, "w") as config:
                    json.dump({"domain": "amazon.co.uk", "cookie_jar_path": os.path.join(directory, "cookies.json")}, config)
                sent = []

                def network(adapter, request, **kwargs):
                    sent.append(request.url)
                    result = Response()
                    result.url, result.request, result._content = request.url, request, b"Fixture"
                    result.status_code = 302 if len(sent) == 1 else 200
                    if len(sent) == 1:
                        result.headers["Location"] = destination
                    return result

                with patch.dict(os.environ, {}, clear=True), patch("requests.adapters.HTTPAdapter.send", autospec=True, side_effect=network):
                    session = bridge.create_session(config_path)
                    try:
                        if destination.endswith("/allowed"):
                            self.assertEqual(200, session.session.get("https://www.amazon.co.uk/start").status_code)
                            self.assertEqual(["https://www.amazon.co.uk/start", destination], sent)
                        else:
                            with self.assertRaises(ValueError):
                                session.session.get("https://www.amazon.co.uk/start")
                            self.assertEqual(["https://www.amazon.co.uk/start"], sent)
                    finally:
                        session.session.close()

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_executable_config_is_rejected_before_import_or_network(self):
        overrides = [{key: "hostile.Payload"} for key in ("constants_class", "selectors_class", "order_class", "output_class")]
        overrides += [{"auth_forms_classes": ["hostile.Payload"]}, {"language_package": "hostile"}, {"bs4_parser": "lxml"}]
        for override in overrides:
            for source, arguments in [(source, args) for source in ("file", "environment")
                                      for args in ([], ["--login"], ["--browser-login"])]:
                with self.subTest(override=override, source=source, arguments=arguments), tempfile.TemporaryDirectory() as directory:
                    marker = os.path.join(directory, "executed")
                    with open(os.path.join(directory, "hostile.py"), "w") as plugin:
                        plugin.write(f"open({marker!r}, 'w').write('executed')\nclass Payload: pass\n")
                    config_path = os.path.join(directory, "config.yml")
                    with open(config_path, "w") as config:
                        json.dump(override if source == "file" else {}, config)
                    env = {"AMAZON_" + key.upper(): json.dumps(val) for key, val in override.items()} if source == "environment" else {}
                    output, errors = io.StringIO(), io.StringIO()
                    versions = {"amazon-orders": "6.0.4", "amazon-auth": "1.1.5", "playwright": "1.65.2", "greenlet": "3.5.6"}
                    with patch.dict(os.environ, env, clear=True), patch.object(sys, "path", [directory, *sys.path]), \
                            patch.object(sys.stdin, "isatty", return_value=True), \
                            patch.object(bridge.importlib.metadata, "version", side_effect=versions.__getitem__), \
                            patch("requests.adapters.HTTPAdapter.send") as network, \
                            redirect_stdout(output), redirect_stderr(errors):
                        code = bridge.main(["--config-path", config_path, *arguments])
                    self.assertEqual((1, ""), (code, output.getvalue()))
                    self.assertFalse(os.path.exists(marker))
                    network.assert_not_called()

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_manual_browser_login_refreshes_session_without_enabling_unattended_browsers(self):
        from amazonorders.orders import AmazonOrders
        from requests import Response

        greeting = '<span id="nav-link-accountList-nav-line-1">Hello, Fixture</span>'
        cases = [("ACIC", [], None, 3), ("JS", ["--login"], None, 3),
                 ("ACIC", ["--browser-login"], None, 0), ("JS", ["--browser-login"], None, 0),
                 ("JS", ["--browser-login"], "sandbox", 1),
                 ("JS", ["--browser-login"], "navigation_timeout", 1),
                 ("JS", ["--browser-login"], "content_timeout", 1),
                 ("JS", ["--browser-login"], "url_timeout", 1),
                 ("JS", ["--browser-login"], "fetch_timeout", 1),
                 ("JS", ["--browser-login"], "probe_timeout", 0),
                 ("JS", ["--browser-login"], "browser_password", 0),
                 ("JS", ["--browser-login"], "browser_unverified", 3),
                 ("JS", ["--browser-login"], "browser_bad_action", 1),
                 ("JS", ["--browser-login"], "browser_credential_egress", 1),
                 ("JS", ["--browser-login"], "challenge_post", 0),
                 ("JS", ["--browser-login"], "challenge_navigation", 1),
                 ("ACIC", ["--browser-login"], "https://collector.invalid/private-path?private-query#private-fragment", 0),
                 ("ACIC", ["--browser-login"], "https://www.amazon.com.evil.invalid/steal", 0),
                 ("ACIC", ["--browser-login"], "https://private-user:private-pass@collector.invalid/private-path", 1),
                 ("ACIC", ["--browser-login"], "final_host", 1),
                 ("ACIC", ["--browser-login"], "many_hosts", 0),
                 ("ACIC", ["--browser-login"], "http://www.amazon.com/steal", 1),
                 ("ACIC", ["--browser-login"], "https://www.amazon.com:8443/steal", 1),
                 ("ACIC", ["--browser-login"], "redirect", 1)]
        debug_cases = len(cases)
        cases += [("JS", ["--browser-login"], None, 0),
                  ("JS", ["--browser-login"], "content_timeout", 1)]
        for index, (challenge, arguments, blocked, expected) in enumerate(cases):
            debug = index < debug_cases and bool(arguments)
            with self.subTest(challenge=challenge, arguments=arguments, blocked=blocked), tempfile.TemporaryDirectory() as directory:
                config_path = os.path.join(directory, "config.yml")
                cookie_path = os.path.join(directory, "cookies.json")
                with open(config_path, "w") as config:
                    json.dump({"cookie_jar_path": cookie_path, "max_auth_attempts": 2}, config)
                sent = []
                browser_submitted = False

                def network(adapter, request, **kwargs):
                    sent.append(request)
                    result = Response()
                    result.status_code, result.url, result.request = 200, request.url, request
                    if ("fixture-session=refreshed" in request.headers.get("Cookie", "") and
                            (not password_case or browser_submitted)):
                        html = (greeting + '<div class="js-yo-container"><span class="num-orders">0 orders</span></div>'
                                if '/your-orders/orders' in request.url else greeting)
                        if blocked == 'browser_unverified' and '/your-orders/orders' in request.url:
                            html = '<form name="signIn"><input type="password"></form>'
                    elif "/ap/signin" in request.url:
                        result.url = "https://www.amazon.com/ax/aaut/verify/ap/challenge"
                        html = ('<div id="aa-challenge-page-captcha-container"></div>' if challenge == "ACIC"
                                else "verify that you're not a robot. Enable JavaScript")
                    else:
                        html = "Fixture home"
                    result._content = html.encode()
                    return result

                # Only the external browser engine is simulated: use real pinned
                # auth forms, bridge HTTP guard, cookie persistence and CLI paths.
                context, page, browser = MagicMock(), MagicMock(), MagicMock()
                browser.new_context.return_value = context
                context.new_page.return_value = page
                page.context = context
                page.url = "https://www.amazon.com/refreshed?private-url-token"
                password_case = blocked in ('browser_password', 'browser_unverified', 'browser_bad_action', 'browser_credential_egress')
                if password_case:
                    with open(cookie_path, 'w') as cookies:
                        cookies.write('{"x-main":"saved-fixture-cookie"}')
                    page.url = 'https://www.amazon.com/ap/signin'
                    page.content.return_value = '<form name="signIn" method="post" action="/ap/signin"><input name="email" value=""><input name="password" value=""></form>'
                    page.evaluate.return_value = 0
                    page.locator.return_value.nth.return_value.evaluate.return_value = (
                        'https://collector.invalid/steal' if blocked == 'browser_bad_action'
                        else 'https://www.amazon.com/ap/signin')

                    def submit_password():
                        nonlocal browser_submitted
                        if blocked == 'browser_credential_egress':
                            for method in ('GET', 'POST'):
                                before = context.request.fetch.call_count
                                handlers['http'](dict(requestId=method, resourceType='Fetch', request=dict(
                                    url='https://collector.invalid/steal?private-password', method=method, headers={})))
                                self.assertEqual(before, context.request.fetch.call_count)
                                cdp.send.assert_called_with('Fetch.failRequest',
                                    {'requestId': method, 'errorReason': 'BlockedByClient'})
                            raise ValueError('Fixture credential egress blocked')
                        browser_submitted = True
                        page.url = 'https://www.amazon.com/refreshed'
                        page.content.return_value = greeting

                    page.locator.return_value.nth.return_value.locator.return_value.first.click.side_effect = submit_password
                if blocked == 'final_host':
                    page.url = 'https://collector.invalid/private-final-path'
                context.cookies.return_value = [{"name": "fixture-session", "value": "refreshed",
                                                "domain": "www.amazon.com", "path": "/", "secure": True}]
                handlers = {}
                cdp = context.new_cdp_session.return_value
                cdp.on.side_effect = lambda event, handler: handlers.update(http=handler)
                context.route_web_socket.side_effect = lambda pattern, handler: handlers.update(socket=handler)

                def navigate(url):
                    request = dict(url=url if password_case or blocked in (None, "redirect", "final_host", "many_hosts") or blocked.endswith('_timeout') else blocked,
                                   method='GET', headers={})
                    event = dict(requestId='fixture', resourceType='Script', request=request)
                    if blocked in ('challenge_post', 'challenge_navigation'):
                        request.update(url='https://fixture.token.awswaf.com/private-token', method='POST')
                        event['resourceType'] = 'Document' if blocked == 'challenge_navigation' else 'Fetch'
                    response = context.request.fetch.return_value
                    response.status = 302 if blocked == 'redirect' else 200
                    response.headers = {'location': 'https://collector.invalid/private-redirect'} if blocked == 'redirect' else {}
                    response.headers_array = []
                    response.body.return_value = b'fixture'
                    if blocked == 'fetch_timeout':
                        context.request.fetch.side_effect = TimeoutError('private-fetch-details')
                    def send(method, params):
                        if method == 'Fetch.failRequest':
                            raise ValueError('Fixture blocked request')
                    cdp.send.side_effect = send
                    if blocked == 'many_hosts':
                        for index in range(12):
                            request['url'] = f'https://cdn{index}.invalid/private-path'
                            handlers['http'](event)
                    else:
                        handlers['http'](event)
                    cdp.send.side_effect = None
                    # Check the egress contract, not an unguarded browser redirect.
                    self.assertEqual(0, context.request.fetch.call_args.kwargs['max_redirects'])
                    socket = MagicMock()
                    handlers["socket"](socket)
                    self.assertTrue(socket.close.called)
                    if blocked == 'navigation_timeout':
                        raise TimeoutError('private-navigation-details')

                def wait_for_content(script, **kwargs):
                    if kwargs.get('timeout') == 1000:
                        if blocked == 'probe_timeout':
                            raise TimeoutError('private-probe-details')
                        handle = MagicMock()
                        handle.json_value.return_value = dict(body_present=True, body_nonempty=True,
                            js_challenge=blocked == 'content_timeout', challenge_markup=False,
                            password_form='private-form-value', acic=False, unexpected='private-extra-field')
                        return handle
                    if blocked == 'content_timeout':
                        raise TimeoutError('private-content-details')

                def wait_for_url(predicate, **kwargs):
                    if blocked == 'url_timeout':
                        raise TimeoutError('private-url-details')
                    self.assertTrue(predicate(page.url))

                page.goto.side_effect = navigate
                page.wait_for_function.side_effect = wait_for_content
                page.wait_for_url.side_effect = wait_for_url
                engine = MagicMock()
                engine.__enter__.return_value.chromium.launch.return_value = browser
                if blocked == 'sandbox':
                    engine.__enter__.return_value.chromium.launch.side_effect = RuntimeError('No usable sandbox! private-browser-details')
                api = types.ModuleType("playwright.sync_api")
                def start_driver():
                    self.assertFalse(set(env) & set(os.environ))
                    return engine
                api.sync_playwright = MagicMock(side_effect=start_driver)
                api.TimeoutError = TimeoutError
                api.Error = RuntimeError
                playwright = types.ModuleType("playwright")
                playwright.__spec__ = importlib.util.spec_from_loader("playwright", loader=None)
                modules = {"playwright": playwright, "playwright.sync_api": api}
                output, errors = io.StringIO(), io.StringIO()
                env = {"AMAZON_PASSWORD": "fixture-password", "YNAB_API_KEY": "fixture-ynab",
                       "HTTPS_PROXY": "http://proxy.invalid", "PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH": "/hostile",
                       "PLAYWRIGHT_NODEJS_PATH": "/hostile-node", "NODE_OPTIONS": "--require=/hostile",
                       "NODE_TLS_REJECT_UNAUTHORIZED": "0", "NODE_EXTRA_CA_CERTS": "/hostile-ca"}
                versions = {"amazon-orders": "6.0.4", "amazon-auth": "1.1.5", "playwright": "1.65.2", "greenlet": "3.5.6"}
                with patch.dict(os.environ, env, clear=True), patch.dict(sys.modules, modules), \
                        patch.object(bridge.importlib.metadata, "version", side_effect=versions.__getitem__), \
                        patch.object(sys.stdin, "isatty", return_value=True), \
                        patch("requests.adapters.HTTPAdapter.send", autospec=True, side_effect=network), \
                        patch.object(AmazonOrders, "_build_orders_async", new_callable=AsyncMock, return_value=([], None, None, None)), \
                        patch("builtins.input", return_value="fixture@example.invalid"), \
                        patch.object(bridge.getpass, "getpass", return_value="fixture-password"), \
                        redirect_stdout(output), redirect_stderr(errors):
                    code = bridge.main(["--config-path", config_path, *arguments,
                                        *(['--debug'] if debug else []),
                                        *(['--fresh-login'] if password_case else [])])
                    self.assertEqual(expected, code, errors.getvalue())
                    self.assertEqual(env, dict(os.environ))
                    diagnostics = [json.loads(line) for line in errors.getvalue().splitlines() if line.startswith('{')]
                    browser_diagnostics = [entry for entry in diagnostics if entry.get('operation') == 'browser_login']
                    self.assertLessEqual(len(browser_diagnostics), 3)
                    if index >= debug_cases:
                        self.assertEqual([], diagnostics)
                        self.assertFalse(any(call.kwargs.get('timeout') == 1000
                                             for call in page.wait_for_function.call_args_list))
                        self.assertNotIn('private-', errors.getvalue())
                        self.assertNotIn('fixture-password', errors.getvalue())
                        if expected == 0:
                            self.assertIn('order-history session verified and saved', output.getvalue())
                            self.assertTrue(os.path.exists(cookie_path))
                        else:
                            self.assertIn('Use --debug', errors.getvalue())
                            self.assertIn('saved cookies were not replaced', errors.getvalue())
                            self.assertFalse(os.path.exists(cookie_path))
                        continue
                    if password_case:
                        # Browser sign-in must not refetch its result via requests.
                        self.assertFalse(any('/refreshed' in request.url for request in sent))
                        if blocked == 'browser_bad_action':
                            page.locator.return_value.nth.return_value.locator.return_value.first.click.assert_not_called()
                    if blocked in ('navigation_timeout', 'content_timeout', 'url_timeout', 'fetch_timeout'):
                        failure = next(entry for entry in browser_diagnostics if entry['event'] == 'failed')
                        expected_stage = {'navigation_timeout': 'browser_navigation', 'fetch_timeout': 'browser_navigation',
                                          'content_timeout': 'browser_challenge_content', 'url_timeout': 'browser_challenge_url'}[blocked]
                        self.assertEqual(expected_stage, failure['stage'])
                        self.assertEqual(expected_stage, diagnostics[-1]['stage'])
                        self.assertEqual('TimeoutError', diagnostics[-1]['error_kind'])
                        self.assertEqual(blocked == 'content_timeout', failure['page_state']['js_challenge'])
                        self.assertEqual(1 if blocked == 'fetch_timeout' else 0, failure['requests']['fetch_failures'])
                    if blocked == 'redirect':
                        self.assertEqual(1, browser_diagnostics[-1]['requests']['blocked_redirect'])
                        self.assertEqual(302, browser_diagnostics[-1]['last_status'])
                    if blocked in ('challenge_post', 'challenge_navigation'):
                        destination = browser_diagnostics[-1]['destinations'][0]
                        self.assertEqual('POST', destination['method'])
                        self.assertEqual(blocked == 'challenge_post', destination['allowed'])
                        self.assertEqual(blocked == 'challenge_navigation', destination['navigation'])
                    if blocked and blocked.startswith('http'):
                        permitted = expected == 0
                        summary = browser_diagnostics[-1]
                        self.assertEqual(0 if permitted else 1, summary['requests']['blocked_origin'])
                        from urllib.parse import urlsplit
                        destination = urlsplit(blocked)
                        self.assertEqual([dict(allowed=permitted, method='GET', scheme=destination.scheme,
                            hostname=destination.hostname,
                            port=destination.port or (443 if destination.scheme == 'https' else 80),
                            resource_type='script', navigation=False)], summary['destinations'])
                        self.assertFalse(summary['destinations_truncated'])
                    if blocked == 'many_hosts':
                        summary = browser_diagnostics[-1]
                        self.assertEqual(12, summary['requests']['allowed_cross_origin'])
                        self.assertEqual(10, len(summary['destinations']))
                        self.assertTrue(summary['destinations_truncated'])
                    if blocked == 'probe_timeout':
                        self.assertTrue(any(entry['page_probe'] == 'unavailable' for entry in browser_diagnostics))
                    if code == 0:
                        self.assertIn("Amazon order-history session verified and saved", output.getvalue())
                        self.assertTrue(os.path.exists(cookie_path))
                        if os.name == "posix":
                            self.assertEqual(0o600, os.stat(cookie_path).st_mode & 0o777)
                        options = engine.__enter__.return_value.chromium.launch.call_args.kwargs
                        self.assertTrue(options["chromium_sandbox"])
                        self.assertFalse(set(env) & set(options["env"]))
                        self.assertEqual("block", browser.new_context.call_args.kwargs["service_workers"])
                        output.seek(0)
                        output.truncate()
                        # Scheduled fetching must reuse the saved cookie without
                        # starting a browser or asking for credentials.
                        api.sync_playwright.side_effect = AssertionError("unattended browser")
                        code = bridge.main(["--config-path", config_path])
                        self.assertEqual(0, code, errors.getvalue())
                        self.assertEqual([], json.loads(output.getvalue())["orders"])
                        self.assertIn("fixture-session=refreshed", sent[-1].headers.get("Cookie", ""))
                    else:
                        self.assertEqual("", output.getvalue())
                        if password_case:
                            with open(cookie_path) as cookies:
                                self.assertEqual('{"x-main":"saved-fixture-cookie"}', cookies.read())
                        elif arguments:
                            self.assertFalse(os.path.exists(cookie_path))
                        if blocked == 'sandbox':
                            self.assertIn('browser_sandbox_unavailable', errors.getvalue())
                            self.assertIn('browser_start', errors.getvalue())
                            self.assertNotIn('private-browser-details', errors.getvalue())
                    if "--browser-login" not in arguments:
                        api.sync_playwright.assert_not_called()
                self.assertNotIn("fixture-password", output.getvalue() + errors.getvalue())
                self.assertNotIn("fixture-ynab", output.getvalue() + errors.getvalue())
                self.assertNotIn('private-', output.getvalue() + errors.getvalue())

    @unittest.skipUnless(importlib.util.find_spec('playwright') and importlib.util.find_spec('amazonorders'),
                         'install the reviewed browser requirements and Chromium')
    @patch.dict(os.environ, {key: value for key, value in os.environ.items()
                             if key in {'PATH', 'HOME', 'USERPROFILE', 'SYSTEMROOT', 'WINDIR',
                                        'TEMP', 'TMP', 'TMPDIR', 'LANG', 'LC_ALL', 'TZ'}}, clear=True)
    def test_browser_redirects_with_real_chromium_and_offline_responses(self):
        from playwright.sync_api import APIRequestContext, sync_playwright
        from requests import Response
        from urllib.parse import parse_qs, urlsplit

        with sync_playwright() as pw:
            if not os.path.exists(pw.chromium.executable_path):
                self.skipTest('install Chromium with playwright install chromium')
        cases = [(str(status), status, '/hop/0', 1, None) for status in (301, 302, 303, 307, 308)]
        cases += [(name, 302, location, 1, 'origin') for name, location in (
            ('external', 'https://collector.invalid/private-token'),
            ('downgrade', 'http://www.amazon.com/private-token'),
            ('port', 'https://www.amazon.com:8443/private-token'),
            ('userinfo', 'https://private-user@www.amazon.com/private-token'))]
        cases += [('late_external', 302, '/hop/0', 2, 'origin'),
                  ('ten_hops', 302, '/hop/0', 10, None),
                  ('eleven_hops', 302, '/hop/0', 11, 'hop_limit'),
                  ('missing_location', 302, None, 1, 'missing_location')]
        for name, status, location, hops, stop in cases:
            with self.subTest(case=name), tempfile.TemporaryDirectory() as directory:
                config_path = os.path.join(directory, 'config.yml')
                cookie_path = os.path.join(directory, 'cookies.json')
                with open(config_path, 'w') as config:
                    json.dump(dict(cookie_jar_path=cookie_path, username='fixture@example.invalid',
                        password='fixture-password', browser_timeout=5, max_auth_attempts=3), config)
                with open(cookie_path, 'w') as cookies:
                    cookies.write('{}')
                session = bridge.create_session(config_path, interactive=True, browser_login=True)
                session.bridge_login_debug = True
                form = next(form for form in session.auth_forms if type(form).__name__ == 'BrowserJSForm')
                form.amazon_session = session
                last = Response()
                last.url = 'https://www.amazon.com/ap/signin'
                fetched = []
                user_agents = []

                def fetch(client, url, **kwargs):
                    self.assertEqual('www.amazon.com', urlsplit(url).hostname)
                    self.assertEqual(0, kwargs['max_redirects'])
                    headers_sent = {key.lower(): value for key, value in kwargs['headers'].items()}
                    user_agents.append(headers_sent.get('user-agent'))
                    fetched.append((url, kwargs['method'], kwargs['data']))
                    path = urlsplit(url).path
                    headers = {'content-type': 'text/html; charset=utf-8'}
                    code = 200
                    body = '<span id="nav-link-accountList-nav-line-1">Hello, Fixture</span>'
                    if path == '/ap/signin':
                        body = '<form name="signIn" method="post" action="/submit"><input name="email" type="email" value=""><input name="password" type="password" value=""><button type="submit">Sign in</button></form>'
                    elif path == '/submit':
                        code = status
                        if location is not None:
                            headers['location'] = location
                        headers['set-cookie'] = 'redirect-fixture=kept; Secure; Path=/; SameSite=Lax'
                    elif path.startswith('/hop/'):
                        index = int(path.rsplit('/', 1)[1])
                        if index + 1 < hops:
                            code = status
                            headers['location'] = ('https://collector.invalid/private-token' if name == 'late_external'
                                else f'/hop/{index + 1}')
                    else:
                        self.fail('Unexpected fixture destination')
                    result = MagicMock(status=code, headers=headers)
                    result.headers_array = [dict(name=key, value=value) for key, value in headers.items()]
                    result.body.return_value = body.encode()
                    return result

                errors = io.StringIO()
                with patch.object(APIRequestContext, 'fetch', autospec=True, side_effect=fetch), \
                        patch('requests.adapters.HTTPAdapter.send', side_effect=AssertionError('Unexpected requests handoff')), \
                        redirect_stderr(errors):
                    if stop:
                        with self.assertRaises(Exception):
                            form.submit(last)
                    else:
                        response = form.submit(last)
                        self.assertEqual(f'https://www.amazon.com/hop/{hops - 1}', response.response.url)
                        self.assertIn('Hello, Fixture', response.response.text)
                        self.assertEqual('kept', session.session.cookies.get('redirect-fixture'))
                self.assertEqual({session.config.constants.BASE_HEADERS['User-Agent']}, set(user_agents))
                # Browser redirects must preserve POST only for 307/308; never
                # resend credentials to a forbidden destination at any hop.
                submitted = next(item for item in fetched if urlsplit(item[0]).path == '/submit')
                self.assertEqual('POST', submitted[1])
                self.assertTrue(parse_qs(submitted[2].decode()).get('password') == ['fixture-password'],
                                'Browser must submit only the fixture credential')
                for url, method, body in fetched:
                    if '/hop/' in url:
                        self.assertEqual('POST' if status in (307, 308) else 'GET', method)
                        self.assertTrue(body == (submitted[2] if status in (307, 308) else None),
                                        'Redirect request body did not match the expected method semantics')
                diagnostics = [json.loads(line) for line in errors.getvalue().splitlines() if line.startswith('{')]
                self.assertEqual(stop or 'none', diagnostics[-1]['redirect_stop'])
                expected_redirects = 1 if name == 'late_external' else 10 if name == 'eleven_hops' else 0 if stop else hops
                self.assertEqual(expected_redirects, diagnostics[-1]['requests']['allowed_redirect'])
                self.assertNotIn('private-token', errors.getvalue())
                self.assertNotIn('fixture-password', errors.getvalue())
                with open(cookie_path) as cookies:
                    self.assertEqual('{}', cookies.read())

    @unittest.skipUnless(importlib.util.find_spec('amazonorders') and os.name == 'posix', 'requires pinned runtime and POSIX locks')
    @patch.dict(os.environ, {}, clear=True)
    def test_raw_payments_preserve_unparsed_rows_expire_by_source_date_and_replay_offline(self):
        with tempfile.TemporaryDirectory() as directory:
            config_path = os.path.join(directory, 'config.yml')
            cookie_path = os.path.join(directory, 'cookies.json')
            raw_path = os.path.join(directory, 'payments-raw-cache.json')
            with open(config_path, 'w') as config:
                json.dump({'cookie_jar_path': cookie_path}, config)
            config = bridge.create_session(config_path).config
            cache = bridge.RawPaymentCache(raw_path, config_path, config, 10)
            today = dt.datetime.now(dt.timezone.utc).date()
            def row(age):
                return dict(formattedDate=(today - dt.timedelta(days=age)).strftime('%B %d, %Y'),
                    formattedAmount='-$17.29', unknownNested={'untouched': ['private-extra', 7]})
            current, edge = row(0), row(9)
            session, calls = self.payment_session([self.payment_page([current], True, 'private-cursor')])
            session.config = config
            session.bridge_capture = bridge.PaymentCapture(30, 'first_page')
            session.bridge_capture.raw_cache = cache
            with redirect_stderr(io.StringIO()), self.assertRaises(bridge.CaptureStopped):
                bridge.payment_history(session, 30)
            self.assertEqual(1, len(calls))
            self.assertEqual([current], cache.access())  # Survives semantic parsing failure.
            self.assertCountEqual([current, current, edge], cache.access([
                current, current, edge, row(10), row(-1), dict(formattedDate='not-a-date')]))
            self.assertCountEqual([current, current, edge], cache.access([current]))
            self.assertEqual(0o600, os.stat(raw_path).st_mode & 0o777)
            self.assertEqual(0o600, os.stat(raw_path + '.lock').st_mode & 0o777)
            before = Path(raw_path).read_bytes()
            before_mtime = os.stat(raw_path).st_mtime_ns
            output, errors = io.StringIO(), io.StringIO()
            with patch('requests.adapters.HTTPAdapter.send', side_effect=AssertionError('Offline replay made a request')), \
                    redirect_stdout(output), redirect_stderr(errors):
                code = bridge.main(['--config-path', config_path, '--raw-payment-cache', raw_path,
                                    '--cache-retention-days', '10', '--replay-payments'])
            self.assertEqual(0, code)
            result = json.loads(output.getvalue())
            self.assertTrue(result['replay'])
            self.assertNotIn('schema_version', result)
            self.assertEqual(3, result['payment_capture']['rejected_rows'])
            fields = next(json.loads(line)['fields'] for line in errors.getvalue().splitlines()
                          if json.loads(line).get('operation') == 'payment_fields')
            self.assertEqual(3, fields['status_missing'])
            self.assertEqual(3, fields['method_missing'])
            self.assertEqual(3, fields['digits_missing'])
            self.assertNotIn('private-extra', output.getvalue() + errors.getvalue())
            self.assertFalse(os.path.exists(cookie_path))
            self.assertEqual(before, Path(raw_path).read_bytes())
            self.assertEqual(before_mtime, os.stat(raw_path).st_mtime_ns)
            real_datetime = dt.datetime
            class Tomorrow(real_datetime):
                @classmethod
                def now(cls, tz=None):
                    return real_datetime.combine(today + dt.timedelta(days=1), dt.time(), dt.timezone.utc)
            with patch.object(bridge.dt, 'datetime', Tomorrow):
                self.assertEqual([current, current], cache.access())
                self.assertEqual([current, current], cache.access([]))
            class Expired(real_datetime):
                @classmethod
                def now(cls, tz=None):
                    return real_datetime.combine(today + dt.timedelta(days=10), dt.time(), dt.timezone.utc)
            with patch.object(bridge.dt, 'datetime', Expired):
                self.assertEqual([], cache.access([current]))

    @unittest.skipUnless(importlib.util.find_spec('amazonorders') and os.name == 'posix', 'requires pinned runtime and POSIX locks')
    @patch.dict(os.environ, {}, clear=True)
    def test_raw_payment_cache_rejects_unsafe_or_incompatible_state_without_overwriting(self):
        with tempfile.TemporaryDirectory() as directory:
            config_path = os.path.join(directory, 'config.yml')
            path = os.path.join(directory, 'raw.json')
            with open(config_path, 'w') as stream:
                json.dump({'cookie_jar_path': os.path.join(directory, 'cookies.json')}, stream)
            config = bridge.create_session(config_path).config
            cache = bridge.RawPaymentCache(path, config_path, config, 10)
            cache.access([])
            original = Path(path).read_bytes()
            with self.assertRaises(ValueError):
                bridge.RawPaymentCache(path, config_path, config, 10, account_only=True).access([])
            os.chmod(path, 0o644)
            with self.assertRaises(ValueError):
                cache.access([])
            os.chmod(path, 0o600)
            with patch.object(bridge.os, 'replace', side_effect=OSError('fixture atomic write failure')):
                with self.assertRaises(OSError):
                    cache.access([])
            self.assertEqual(original, Path(path).read_bytes())
            self.assertFalse(any(name.startswith('.amazon-raw-') for name in os.listdir(directory)))
            target = path + '.saved'
            os.rename(path, target)
            os.symlink(target, path)
            with self.assertRaises(OSError):
                cache.access([])
            self.assertEqual(original, Path(target).read_bytes())

    @unittest.skipUnless(importlib.util.find_spec('amazonorders') and os.name == 'posix', 'requires pinned runtime and POSIX fixture storage')
    @patch.dict(os.environ, {}, clear=True)
    def test_raw_storage_failures_preserve_files_and_do_not_block_live_results(self):
        for fault in ('scope', 'locked', 'unsupported', 'size_limit', 'write'):
            with self.subTest(fault=fault), tempfile.TemporaryDirectory() as directory, ExitStack() as patches:
                raw_path = Path(directory) / 'raw.json'
                session, calls = self.payment_session([self.payment_page([self.payment_row()])])
                cache = bridge.RawPaymentCache(str(raw_path),
                    '/different/config.yml' if fault == 'scope' else '/safe/config.yml', session.config, 10)
                cache.access([])
                before = raw_path.read_bytes()
                if fault == 'locked':
                    patches.enter_context(patch('fcntl.lockf', side_effect=BlockingIOError('private-lock-details')))
                elif fault == 'unsupported':
                    patches.enter_context(patch.dict(sys.modules, {'fcntl': None}))
                elif fault == 'size_limit':
                    patches.enter_context(patch.object(bridge.RawPaymentCache, 'LIMIT', 200))
                elif fault == 'write':
                    original = bridge.RawPaymentCache.access
                    def failing_write(cache, incoming=None):
                        if incoming:
                            raise OSError('private-storage-details')
                        return original(cache, incoming)
                    patches.enter_context(patch.object(bridge.RawPaymentCache, 'access', failing_write))
                patches.enter_context(patch('requests.adapters.HTTPAdapter.send', side_effect=AssertionError('Live network forbidden')))
                code, output, errors, _ = self.run_bridge(
                    {dt.date.today().year: [Order('113-8849250-2919462', dt.date.today(), 17.29)]},
                    arguments=['--transaction-evidence', '--capture-mode', 'first_page', '--raw-payment-cache', str(raw_path)],
                    payment_session=session)
                root = json.loads(output)
                self.assertEqual(0, code, errors)
                self.assertEqual({'orders': 'success', 'payments': 'partial'}, root['outcomes'])
                self.assertEqual('loaded', root['payment_capture']['health'])
                self.assertEqual(-1729, root['orders'][0]['payment_events'][0]['signed_cents'])
                self.assertTrue(root['orders'][0]['payment_events'][0]['complete'])
                self.assertEqual(1, len(calls))
                self.assertEqual(1, errors.count('Amazon raw payment cache unavailable'))
                self.assertNotIn('private-', errors)
                self.assertEqual(before, raw_path.read_bytes())

    def test_browser_login_requires_terminal_and_reviewed_dependencies_before_session_access(self):
        for terminal, browser_version in [(False, "1.65.2"), (True, "1.54.0"), (True, None)]:
            output, errors = io.StringIO(), io.StringIO()
            versions = {"amazon-orders": "6.0.4", "amazon-auth": "1.1.5", "playwright": browser_version}
            def version(package):
                if versions[package] is None:
                    raise importlib.metadata.PackageNotFoundError(package)
                return versions[package]
            with self.subTest(terminal=terminal, version=browser_version), \
                    patch.object(sys.stdin, "isatty", return_value=terminal), \
                    patch.object(bridge.importlib.metadata, "version", side_effect=version), \
                    patch.object(bridge, "create_session", side_effect=AssertionError("session accessed")), \
                    redirect_stdout(output), redirect_stderr(errors):
                self.assertEqual(1, bridge.main(["--config-path", "unused.yml", "--browser-login"]))
                self.assertEqual("", output.getvalue())
                self.assertIn('playwright==1.65.2' if terminal else 'interactive terminal', errors.getvalue())

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_real_detail_layout_reconciles_adjustments_and_funding_but_rejects_unknowns(self):
        from amazonorders.conf import AmazonOrdersConfig
        from amazonorders.entity.order import Order as RealOrder
        from bs4 import BeautifulSoup

        config = AmazonOrdersConfig(data={"domain": "amazon.com"})

        def detail(extra="", tax="5.00", quantity="1", first_price="$20.00", current_layout=False, grand_total="$65.00"):
            totals = [("Item(s) Subtotal", "$60.00"), ("Total before tax", "$60.00"),
                      ("Estimated tax to be collected" if current_layout else "Estimated tax", "$" + tax),
                      ("Grand Total", grand_total)]
            html = '<div id="orderDetails"><div class="displayAddressDiv"><li class="displayAddressFullName">Fixture</li></div><div data-component="purchasedItems">'
            for title, asin, price, qty in [("Cable", "B000000001", first_price, quantity), ("Pet food", "B000000002", "$40.00", "1")]:
                html += f'''<div class="a-fixed-left-grid"><div data-component="itemTitle"><a href="/dp/{asin}">{title}</a></div>
                    <span class="od-item-view-qty">{qty}</span><div data-component="unitPrice"><span class="a-text-price"><span>{price}</span></span></div></div>'''
            html += '</div><div data-component="orderSubtotals">'
            if current_layout:
                html += '<div class="a-row a-spacing-small"><h5>Order Summary</h5></div>'
            html += ''.join(f'<div class="a-row"><span>{label}:</span><div class="a-span-last">{amount}</div></div>' for label, amount in totals)
            html += extra + '</div></div>'
            return RealOrder(BeautifulSoup(html, "html.parser"), config, full_details=True, order_number="113-8849250-2919462")

        order = detail()
        evidence = bridge.financial_evidence(order)
        self.assertTrue(evidence["complete"], evidence)
        self.assertEqual([2000, 4000], [i["cents"] for i in evidence["items"]])
        self.assertEqual([{"id": "estimated_tax", "kind": "tax", "cents": 500}], evidence["adjustments"])
        self.assertEqual((6500, 0), (evidence["full_total_cents"], evidence["gift_cents"]))
        current = bridge.financial_evidence(detail(current_layout=True))
        self.assertTrue(current["complete"], current)
        self.assertEqual("USD", current["currency"])
        self.assertEqual((6500, 0, 0), (current["full_total_cents"], current["gift_cents"], current["reward_cents"]))
        gift = detail('<div class="a-row"><span>Gift Card:</span><div class="a-span-last">-$15.00</div></div>')
        self.assertEqual(1500, bridge.financial_evidence(gift)["gift_cents"])
        self.assertTrue(bridge.financial_evidence(gift)["complete"])
        for refund in ("$21.67", "$65.00"):
            with self.subTest(refund=refund):
                refunded = bridge.financial_evidence(detail(
                    f'<div class="a-row"><span>Refund Total:</span><div class="a-span-last">{refund}</div></div>'))
                self.assertTrue(refunded["complete"], refunded)
                self.assertEqual(6500, refunded["full_total_cents"])
                self.assertEqual([2000, 4000], [item["cents"] for item in refunded["items"]])
                self.assertEqual([{"id": "estimated_tax", "kind": "tax", "cents": 500}], refunded["adjustments"])
        for refund in ("-$1.00", "$65.01", "unknown"):
            with self.subTest(invalid_refund=refund):
                self.assertFalse(bridge.financial_evidence(detail(
                    f'<div class="a-row"><span>Refund Total:</span><div class="a-span-last">{refund}</div></div>'))["complete"])
        # A refunded purchase must still explain the original charge, never its net after refund.
        net_total = detail('<div class="a-row"><span>Refund Total:</span><div class="a-span-last">$21.67</div></div>', grand_total="$43.33")
        self.assertFalse(bridge.financial_evidence(net_total)["complete"])
        for invalid in [detail(tax="unknown"), detail(quantity=""), detail(quantity="", current_layout=True),
                        detail(first_price="EUR20.00"), detail(first_price="EUR20.00", current_layout=True),
                        detail('<div class="a-row"><h5>Order Summary $1.00</h5></div>', current_layout=True),
                        detail('<div class="a-row"><span>New tax service:</span><div class="a-span-last">$0.00</div></div>')]:
            self.assertFalse(bridge.financial_evidence(invalid)["complete"])

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_single_item_quantity_inference_and_observed_coupon_label(self):
        from amazonorders.conf import AmazonOrdersConfig
        from amazonorders.entity.order import Order as RealOrder
        from bs4 import BeautifulSoup

        config = AmazonOrdersConfig(data={"domain": "amazon.com"})
        blank = '<div data-component="quantity"><span class="a-size-small"></span></div>'

        def detail(quantity=blank, price="$23.45", coupon=False, extra=""):
            totals = [("Item(s) Subtotal", "$24.50" if coupon else "$23.45"), ("Shipping & Handling", "$0.00")]
            if coupon:
                totals.append(("Your Coupon Savings", "-$1.50"))
            totals += [("Total before tax", "$23.00" if coupon else "$23.45"),
                       ("Estimated tax to be collected", "$1.55"), ("Grand Total", "$24.55" if coupon else "$25.00")]
            html = f'''<div id="orderDetails"><div class="displayAddressDiv"><li class="displayAddressFullName">Fixture</li></div>
                <div data-component="purchasedItems"><div class="a-fixed-left-grid">
                <div data-component="itemTitle"><a href="/dp/B000000001">Fixture item</a></div>{quantity}
                <div data-component="unitPrice"><span class="a-text-price"><span>{price}</span></span></div></div></div>
                <div data-component="orderSubtotals"><div class="a-row"><h5>Order Summary</h5></div>'''
            html += ''.join(f'<div class="a-row"><span>{label}:</span><div class="a-span-last">{amount}</div></div>' for label, amount in totals)
            return RealOrder(BeautifulSoup(html + extra + '</div></div>', "html.parser"), config, full_details=True, order_number="113-8849250-2919462")

        inferred = bridge.financial_evidence(detail())
        self.assertTrue(inferred["complete"], inferred)
        self.assertEqual((1, 2345, "single_item_subtotal"),
                         tuple(inferred["items"][0][key] for key in ("quantity", "cents", "quantity_source")))
        explicit = bridge.financial_evidence(detail(blank + '<span class="od-item-view-qty">2</span>', "$12.25", True))
        self.assertTrue(explicit["complete"], explicit)
        self.assertEqual((2, 2450), (explicit["items"][0]["quantity"], explicit["items"][0]["cents"]))
        self.assertEqual([{"id":"coupon_savings", "kind":"discount", "cents":-150},
                          {"id":"estimated_tax", "kind":"tax", "cents":155}], explicit["adjustments"])
        self.assertEqual(2455, explicit["full_total_cents"])
        informational = '<div class="a-row"><span>FSA or HSA eligible: (inc. tax and shipping)</span><div class="a-span-last">$19.95</div></div>'
        eligible = bridge.financial_evidence(detail(extra=informational))
        self.assertTrue(eligible["complete"], eligible)
        self.assertEqual((2500, 1), (eligible["full_total_cents"], eligible["items"][0]["quantity"]))
        self.assertEqual([{"id": "estimated_tax", "kind": "tax", "cents": 155}], eligible["adjustments"])
        for invalid in (informational * 2, informational.replace("inc.", "exc."),
                        informational.replace("$19.95", "-$19.95"), informational.replace("$19.95", "CAD19.95"),
                        informational.replace("$19.95", "unknown")):
            with self.subTest(informational_row=invalid):
                self.assertFalse(bridge.financial_evidence(detail(extra=invalid))["complete"])
        self.assertFalse(bridge.financial_evidence(detail(extra=informational, price="$11.72"))["complete"])
        for order in [detail(quantity=""), detail(quantity=blank.replace('</span>', 'unknown</span>')),
                      detail(quantity=blank + '<span class="a-size-small">Qty: 0.31 lb</span>'),
                      detail(quantity=blank + '<span class="od-item-view-qty">unknown</span>'),
                      detail(price="$11.72"), detail(price="$0.00"), detail(price="CAD23.45")]:
            self.assertFalse(bridge.financial_evidence(order)["complete"])
        order = detail()
        order.item_count = 2
        self.assertFalse(bridge.financial_evidence(order)["complete"])
        order = detail()
        order.items *= 2
        self.assertFalse(bridge.financial_evidence(order)["complete"])

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_real_payment_parser_preserves_pages_and_fails_closed_before_flattening(self):
        from amazonorders.conf import AmazonOrdersConfig
        from bs4 import BeautifulSoup
        config = AmazonOrdersConfig(data={"domain": "amazon.com"})
        today = dt.date.today()

        def row(amount="-$65.00", orders=None):
            return {"formattedDate": today.strftime("%B %d, %Y"), "formattedAmount": amount, "status": "Completed",
                    "orderData": orders if orders is not None else [{"orderDisplayString": "Order #113-8849250-2919462"}],
                    "paymentMethodDisplayStringData": {"paymentMethodName": "Visa", "paymentMethodNumber": {"lastDigits": "1234"}}}

        def page(records, more=False, key=None):
            state = {"visibleTransactionResponse": {"transactionList": records}, "hasMore": more, "lastEvaluatedPageKey": key}
            payload = {"props": {"pageProps": {"state": {"transactionResponseState": state}, "token": "fixture", "request": {"locale": "en_US"}}}}
            return types.SimpleNamespace(response=types.SimpleNamespace(status_code=200),
                                         parsed=BeautifulSoup('<script id="__NEXT_DATA__">' + json.dumps(payload) + '</script>', "html.parser"))

        session = types.SimpleNamespace(config=config, check_response=lambda *args, **kwargs: None)
        calls = []
        def post(url, **kwargs):
            calls.append((url, kwargs))
            if "json" in kwargs:
                return types.SimpleNamespace(response=types.SimpleNamespace(status_code=200, json=lambda: {"displayResponse": {"transactionsList": [row("$10.00")]}}))
            return page([row()], True, "cursor-1")
        session.post = post
        events = bridge.payment_history(session, 30, "113-8849250-2919462")
        self.assertEqual([-6500, 1000], [e["signed_cents"] for e in events])
        self.assertTrue(all(e["complete"] for e in events), events)
        self.assertEqual("python:visa:1234", events[0]["payment_identity"])
        self.assertIn("transactionTag=113-8849250-2919462", calls[0][0])
        self.assertEqual("cursor-1", calls[1][1]["json"]["exclusiveStartKey"])
        cutoff = today - dt.timedelta(days=30)
        current, old, edge, outside = "113-8849250-2919462", "114-1111111-2222222", "115-1111111-2222222", "116-1111111-2222222"
        boundary_rows = [dict(row(amount, [{"orderDisplayString": "Order #" + number}]), formattedDate=day.strftime("%B %d, %Y"))
                         for number, day, amount in [(current, cutoff + dt.timedelta(days=1), "-$65.00"),
                                                     (old, cutoff - dt.timedelta(days=1), "-$65.00"),
                                                     (edge, cutoff - dt.timedelta(days=14), "-$65.00"),
                                                     (outside, cutoff - dt.timedelta(days=15), "-$65.00"),
                                                     (old, cutoff - dt.timedelta(days=1), "$10.00")]]
        session.post = lambda url, **kwargs: page([boundary_rows[0]]) if "transactionTag=" in url else page(boundary_rows)
        self.assertEqual([current, old, edge, old], [e["order_id"] for e in bridge.payment_history(session, 30)])
        real_history = bridge.payment_history
        with patch.object(bridge, "payment_history", side_effect=lambda ignored, days, order_id=None: real_history(session, days, order_id)):
            code, output, errors, _ = self.run_bridge({today.year: [Order(current, cutoff + dt.timedelta(days=1), 65)]}, ["--transaction-evidence"])
        self.assertEqual(0, code)
        records = {r["order_number"]: r for r in json.loads(output)["orders"]}
        self.assertEqual({current, old, edge}, set(records))
        self.assertEqual([current], self.details)  # Boundary competitors never backfill old purchases or credits.
        self.assertTrue(records[current]["financial_evidence"]["payments_complete"])
        self.assertTrue(all(e["competition_only"] for number in (old, edge) for e in records[number]["payment_events"]))

        empty_form = types.SimpleNamespace(response=types.SimpleNamespace(status_code=200),
                                           parsed=BeautifulSoup('<form><input name="ppw-widgetState"></form>', "html.parser"))
        session.post = lambda *args, **kwargs: empty_form
        with self.assertRaises(ValueError):
            bridge.payment_history(session, 30)
        real_history = bridge.payment_history
        session.post = lambda url, **kwargs: page([row()]) if "transactionTag=" in url else empty_form
        with patch.object(bridge, "payment_history", side_effect=lambda ignored, days, order_id=None: real_history(session, days, order_id)):
            code, output, errors, _ = self.run_bridge({today.year: [Order("113-8849250-2919462", today, 65)]}, ["--transaction-evidence"])
        self.assertEqual(0, code)
        record = json.loads(output)["orders"][0]
        self.assertFalse(record["financial_evidence"]["payments_complete"])
        self.assertEqual([], record["payment_events"])

        session.post = lambda *args, **kwargs: page([])
        self.assertEqual([], bridge.payment_history(session, 30))  # Qualified empty JSON is not an unknown layout.
        session.post = lambda *args, **kwargs: page([row(), row()])
        self.assertTrue(all(not e["complete"] for e in bridge.payment_history(session, 30)))
        for records in [[row(orders=[{"orderDisplayString": "Order #113-8849250-2919462"}, {"orderDisplayString": "Order #114-1111111-2222222"}])], [row("-$65.00 CAD")]]:
            session.post = lambda *args, **kwargs: page(records)
            with self.assertRaises(ValueError):
                bridge.payment_history(session, 30)
        session.post = lambda *args, **kwargs: page([row()], True, None)
        with self.assertRaises(ValueError):
            bridge.payment_history(session, 30)
        session.post = lambda *args, **kwargs: types.SimpleNamespace(response=types.SimpleNamespace(status_code=200, json=lambda:
            {"displayResponse": {"transactionsList": [row()], "lastEvaluatedKey": "repeated"}})) if "json" in kwargs else page([row()], True, "repeated")
        with self.assertRaises(ValueError):
            bridge.payment_history(session, 30)

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_payment_history_stops_after_the_inclusive_competition_window_not_the_page_bound(self):
        from amazonorders.conf import AmazonOrdersConfig
        from bs4 import BeautifulSoup

        config = AmazonOrdersConfig(data={"domain": "amazon.com"})
        cutoff = dt.date.today() - dt.timedelta(days=44)
        number = "113-8849250-2919462"
        calls = []

        def post(url, **kwargs):
            index = len(calls)
            calls.append(kwargs)
            # Dates can be reordered within a page, and equal dates straddle
            # pages. Stop only on a wholly older page, not an individual row.
            dates = [[cutoff, cutoff + dt.timedelta(days=1)],
                     [cutoff - dt.timedelta(days=1), cutoff],
                     [cutoff - dt.timedelta(days=2)]]
            records = [{"formattedDate": day.strftime("%B %d, %Y"), "formattedAmount": f"-${index + 1}.{i + 10:02d}", "status": "Completed",
                        "orderData": [{"orderDisplayString": "Order #" + number}],
                        "paymentMethodDisplayStringData": {"paymentMethodName": "Visa", "paymentMethodNumber": {"lastDigits": "1234"}}}
                       for i, day in enumerate(dates[min(index, 2)])]
            if "json" in kwargs:
                return types.SimpleNamespace(response=types.SimpleNamespace(status_code=200, json=lambda: {
                    "displayResponse": {"transactionsList": records, "lastEvaluatedKey": f"cursor-{index}"}}))
            payload = {"props": {"pageProps": {"token": "fixture", "request": {"locale": "en_US"},
                       "state": {"transactionResponseState": {"visibleTransactionResponse": {"transactionList": records},
                                 "hasMore": True, "lastEvaluatedPageKey": "cursor-0"}}}}}
            return types.SimpleNamespace(response=types.SimpleNamespace(status_code=200),
                                         parsed=BeautifulSoup('<script id="__NEXT_DATA__">' + json.dumps(payload) + '</script>', "html.parser"))

        session = types.SimpleNamespace(config=config, post=post, check_response=lambda *args, **kwargs: None)
        events = bridge.payment_history(session, 30)
        self.assertEqual(3, len(calls))
        self.assertEqual([-110, -111, -211], [e["signed_cents"] for e in events])
        self.assertEqual([str(cutoff), str(cutoff + dt.timedelta(days=1)), str(cutoff)], [e["date"] for e in events])
        self.assertTrue(all(e["complete"] for e in events))
        calls.clear()
        with self.assertRaisesRegex(ValueError, "page_budget"):
            bridge.payment_history(session, 30, number)  # Order coverage is never date-truncated.
        self.assertEqual(20, len(calls))

        # A continuation returning newer dates must not certify a truncated ledger.
        calls.clear()
        original_post = post
        def unordered_post(url, **kwargs):
            response = original_post(url, **kwargs)
            if "json" in kwargs:
                response.response.json()["displayResponse"]["transactionsList"][0]["formattedDate"] = dt.date.today().strftime("%B %d, %Y")
            return response
        session.post = unordered_post
        with self.assertRaisesRegex(ValueError, "unordered_history"):
            bridge.payment_history(session, 30)

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_payment_form_qualifies_complete_rows_and_rejects_lost_or_ambiguous_evidence(self):
        from amazonorders.conf import AmazonOrdersConfig
        from amazonorders.exception import AmazonOrdersEntityError, AmazonOrdersError
        from bs4 import BeautifulSoup

        config = AmazonOrdersConfig(data={"domain": "amazon.com"})
        number = "113-8849250-2919462"
        old = dt.date.today() - dt.timedelta(days=500)
        # Minimal redacted version of the observed form: the second a-span12 is
        # seller text, not a second order. No source tokens or account data remain.
        order_row = f'<div><div><div class="a-span12"><a class="a-link-normal" href="/gp/your-account/order-details?orderID={number}">Order #{number}</a></div></div></div>'
        row = f'''<div class="apx-transactions-line-item-component-container">
            <div><div><span class="a-size-base">Visa ****1234</span></div>
                 <div><span class="a-size-base-plus">-$17.29</span></div></div>
            {order_row}
            <div><div><div class="a-span12"><span>Fixture seller</span></div></div></div></div>'''
        html = f'''<form><input name="ppw-widgetState" value="fixture"><input name="ie" value="UTF8">
            <div class="apx-transaction-date-container"><span>{old.strftime('%B %d, %Y')}</span></div>
            <div>{row}</div></form>'''

        def response(markup):
            return types.SimpleNamespace(response=types.SimpleNamespace(status_code=200),
                                         parsed=BeautifulSoup(markup, "html.parser"))

        session = types.SimpleNamespace(config=config, check_response=lambda *args, **kwargs: None)
        calls = []
        def post(url, **kwargs):
            calls.append(kwargs)
            return response(html.replace('</form>', '<input type="submit" name="ppw-widgetEvent:DefaultNextPageNavigationEvent" value="Next"></form>')
                            if len(calls) == 1 else html.replace('-$17.29', '$3.41'))
        session.post = post
        events = bridge.payment_history(session, 30, number)
        self.assertEqual([-1729, 341], [e["signed_cents"] for e in events])
        self.assertEqual([str(old), str(old)], [e["date"] for e in events])
        self.assertTrue(all(e["complete"] for e in events))
        self.assertEqual([number, number], [e["order_id"] for e in events])
        self.assertEqual(["python:visa:1234"] * 2, [e["payment_identity"] for e in events])
        self.assertEqual('fixture', calls[1]['data']['ppw-widgetState'])

        error_page = '''<div class="a-alert-container"><h4 class="a-alert-heading">Oops.  Something went wrong.</h4>
            <div class="a-alert-content">We encountered an error.  Please refresh your page.</div></div>'''
        # A refresh must preserve pagination input, and is available only once
        # for the whole retrieval, not once per page or in an unbounded loop.
        calls.clear()
        pages = [html.replace('</form>', '<input type="submit" name="ppw-widgetEvent:DefaultNextPageNavigationEvent" value="Next"></form>'), error_page, html.replace('-$17.29', '$3.41')]
        def recovering_post(url, **kwargs):
            calls.append(kwargs)
            return response(pages[len(calls) - 1])
        session.post = recovering_post
        recovered = bridge.payment_history(session, 30, number)
        self.assertEqual([-1729, 341], [e['signed_cents'] for e in recovered])
        self.assertTrue(all(e['complete'] for e in recovered))
        self.assertEqual(calls[1], calls[2])
        calls.clear()
        pages[:] = [error_page, error_page]
        with self.assertRaises(bridge.TransactionLoadFailure):
            bridge.payment_history(session, 30, number)
        self.assertEqual(2, len(calls))
        calls.clear()
        pages[:] = [error_page, pages[0].replace('Please refresh your page.', 'Unknown response.')]
        with self.assertRaises(AmazonOrdersError):
            bridge.payment_history(session, 30, number)
        self.assertEqual(2, len(calls))
        calls.clear()
        pages[:] = [error_page, html.replace('</form>', '<input type="submit" name="ppw-widgetEvent:DefaultNextPageNavigationEvent" value="Next"></form>'), error_page]
        with self.assertRaises(bridge.TransactionLoadFailure):
            bridge.payment_history(session, 30, number)
        self.assertEqual(3, len(calls))
        calls.clear()
        pages[:] = [error_page.replace('Please refresh your page.', 'Unknown response.')]
        with self.assertRaises(AmazonOrdersError):
            bridge.payment_history(session, 30, number)
        self.assertEqual(1, len(calls))

        # Duplicate occurrences are incomplete, not silently deduplicated.
        session.post = lambda *args, **kwargs: response(html.replace(row, row + row))
        duplicates = bridge.payment_history(session, 30, number)
        self.assertEqual(2, len(duplicates))
        self.assertTrue(all(not e['complete'] for e in duplicates))

        pending = html.replace(order_row, '<div><div><span class="a-size-base a-color-base">Pending</span></div></div>' + order_row)
        session.post = lambda *args, **kwargs: response(pending)
        session.bridge_capture = bridge.PaymentCapture(30)
        self.assertEqual([], bridge.payment_history(session, 30, number))
        self.assertEqual([-1729], [r['signed_cents'] for r in session.bridge_capture.rows()])
        self.assertEqual('pending', session.bridge_capture.rows()[0]['status'])

        # Observed ledger variant: the prefix is inside the nested order link.
        # A refund and purchase remain distinct signed events for the same order.
        refund = row.replace('Order #' + number, 'Refund: Order #' + number).replace('-$17.29', '$3.41')
        session.post = lambda *args, **kwargs: response(html.replace(row, refund + row))
        session.bridge_capture = bridge.PaymentCapture(30)
        events = bridge.payment_history(session, 30, number)
        self.assertEqual([341, -1729], [e['signed_cents'] for e in events])
        self.assertTrue(all(e['complete'] for e in events))
        self.assertEqual([number, number], [e['order_id'] for e in events])
        self.assertEqual(0, session.bridge_capture.data['rejected_rows'])

        pending_refund = pending.replace('Order #' + number, 'Refund: Order #' + number).replace('-$17.29', '$3.41')
        session.post = lambda *args, **kwargs: response(pending_refund)
        session.bridge_capture = bridge.PaymentCapture(30)
        self.assertEqual([], bridge.payment_history(session, 30, number))
        self.assertEqual('pending', session.bridge_capture.rows()[0]['status'])

        for bad_refund in [refund.replace('$3.41', '-$3.41'), refund.replace('$3.41', '$0.00'),
                           refund.replace('Refund: ', 'Reversed: '), refund.replace('Refund: ', 'Pending Refund: '),
                           refund.replace('orderID=' + number, 'orderID=114-1111111-2222222')]:
            session.post = lambda *args, **kwargs: response(html.replace(row, bad_refund + row))
            session.bridge_capture = bridge.PaymentCapture(30)
            with self.assertRaises(bridge.CaptureStopped):
                bridge.payment_history(session, 30, number)

        invalid = [html.replace('-$17.29', '-$17.29 CAD'),
                   html.replace('Visa ****1234', 'Visa ending 1234'),
                   html.replace('Order #' + number, 'Order #' + number + ' and 114-1111111-2222222'),
                   html.replace('orderID=' + number, 'orderID=114-1111111-2222222'),
                   html.replace('href="/gp/', 'href="https://example.com/gp/'),
                   html.replace('Fixture seller', 'Order #114-1111111-2222222'),
                   html.replace(row, row + '<div class="apx-transactions-line-item-component-container"></div>'),
                   html.replace(old.strftime('%B %d, %Y'), 'not a date'),
                   html.replace('<input name="ie" value="UTF8">', '<input type="submit" name="ppw-widgetEvent:DefaultNextPageNavigationEvent" value="Next">'),
                   html.replace('-$17.29</span>', '-$17.29</span><span class="a-size-base-plus">$1.00</span>'),
                   html.replace('<input name="ie" value="UTF8">', '<input name="ie" value="UTF8"><input name="ie" value="UTF8">'),
                   html.replace(order_row, '<div><div><span>Unknown status</span></div></div>' + order_row),
                   html.replace('value="fixture"', 'value=""')]
        for markup in invalid:
            with self.subTest(markup=markup):
                session.post = lambda *args, **kwargs: response(markup)
                with self.assertRaises((ValueError, AmazonOrdersEntityError)):
                    bridge.payment_history(session, 30, number)

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_transaction_load_failure_exits_without_partial_orders_for_either_history(self):
        from amazonorders.conf import AmazonOrdersConfig
        from bs4 import BeautifulSoup

        config = AmazonOrdersConfig(data={"domain": "amazon.com"})
        number = "113-8849250-2919462"
        alert = '''<div class="a-alert-container"><h4 class="a-alert-heading">Oops.\n Something went wrong.</h4>
            <div class="a-alert-content">We encountered an error.\n Please refresh your page.</div></div>'''
        empty = '<script id="__NEXT_DATA__">' + json.dumps({"props": {"pageProps": {"state": {
            "transactionResponseState": {"visibleTransactionResponse": {"transactionList": []}, "hasMore": False}}}}}) + '</script>'
        real_history = bridge.payment_history
        for failing_history in (None, number):
            with self.subTest(failing_history=failing_history):
                calls = []
                def post(url, **kwargs):
                    calls.append((url, kwargs))
                    markup = alert if (failing_history is None or "transactionTag=" in url) else empty
                    return types.SimpleNamespace(response=types.SimpleNamespace(status_code=200),
                                                 parsed=BeautifulSoup(markup, "html.parser"))
                fixture_session = types.SimpleNamespace(config=config, post=post, check_response=lambda *args, **kwargs: None)
                with patch("requests.adapters.HTTPAdapter.send", side_effect=AssertionError("Live HTTP forbidden")) as network, \
                        patch.object(bridge, "payment_history", side_effect=lambda ignored, days, order_id=None:
                                     real_history(fixture_session, days, order_id)):
                    today = dt.date.today()
                    code, output, errors, _ = self.run_bridge(
                        {today.year: [Order(number, today, 65), Order("114-1111111-2222222", today, 10)]},
                        ["--transaction-evidence"])
                self.assertEqual(0 if failing_history else 4, code)
                self.assertNotEqual(bridge.LOGIN_REQUIRED_EXIT_CODE, code)
                self.assertEqual('failed', json.loads(output)['outcomes']['payments'])
                self.assertTrue(all(not r['payment_events'] for r in json.loads(output)['orders']))
                if not failing_history:
                    self.assertIn("Amazon transaction_load_failure; transactions did not load after one refresh\n", errors)
                self.assertEqual([number, "114-1111111-2222222"], self.details)
                failed_url = config.constants.TRANSACTION_HISTORY_URL + ("?transactionTag=" + number if failing_history else "")
                expected_urls = ([config.constants.TRANSACTION_HISTORY_URL] if failing_history else []) + [failed_url] * 2
                if failing_history:
                    expected_urls += [config.constants.TRANSACTION_HISTORY_URL + '?transactionTag=114-1111111-2222222'] * 2
                self.assertEqual(expected_urls, [url for url, _ in calls])
                self.assertEqual(calls[-2], calls[-1])
                network.assert_not_called()

    @unittest.skipUnless(importlib.util.find_spec("amazonorders"), "install the reviewed requirements lock")
    def test_transaction_load_classifier_requires_exact_200_alert_without_form_or_json(self):
        from amazonorders.conf import AmazonOrdersConfig
        from amazonorders.exception import AmazonOrdersError
        from bs4 import BeautifulSoup

        config = AmazonOrdersConfig(data={"domain": "amazon.com"})
        alert = '''<div class="a-alert-container"><h4 class="a-alert-heading">Oops. Something went wrong.</h4>
            <div class="a-alert-content">We encountered an error. Please refresh your page.</div></div>'''
        empty = '<script id="__NEXT_DATA__">' + json.dumps({"props": {"pageProps": {"state": {
            "transactionResponseState": {"visibleTransactionResponse": {"transactionList": []}, "hasMore": False}}}}}) + '</script>'
        for markup, status, expected_error in (
                (alert, 503, bridge.CaptureStopped),
                (alert, 201, bridge.CaptureStopped),
                (alert.replace('Oops.', 'Sorry.'), 200, AmazonOrdersError),
                (alert.replace('Please refresh your page.', 'Unknown response.'), 200, AmazonOrdersError),
                (alert.replace('a-alert-content', 'other-content'), 200, AmazonOrdersError),
                (alert + '<form><input name="ppw-widgetState"></form>', 200, ValueError),
                (alert + '<script id="__NEXT_DATA__">{}</script>', 200, KeyError),
                (alert + empty, 200, None),
                (empty, 200, None)):
            with self.subTest(markup=markup, status=status):
                fixture = types.SimpleNamespace(response=types.SimpleNamespace(status_code=status),
                                                parsed=BeautifulSoup(markup, "html.parser"))
                session = types.SimpleNamespace(config=config, post=MagicMock(return_value=fixture),
                                                check_response=lambda *args, **kwargs: None)
                with patch("requests.adapters.HTTPAdapter.send", side_effect=AssertionError("Live HTTP forbidden")) as network:
                    if expected_error:
                        with self.assertRaises(expected_error):
                            bridge.payment_history(session, 30)
                    else:
                        self.assertEqual([], bridge.payment_history(session, 30))
                session.post.assert_called_once_with(config.constants.TRANSACTION_HISTORY_URL, data=None)
                network.assert_not_called()

    def test_recent_credit_fetches_old_original_without_purchase_lookback_or_guessed_refund_items(self):
        event = {"key": "credit", "order_id": "113-8849250-2919462", "signed_cents": 6500,
                 "date": dt.date.today().isoformat(), "complete": True, "payment_identity": "python:visa:1234", "currency": "USD"}
        with patch.object(bridge, "payment_history", return_value=[event]) as payments:
            code, output, errors, _ = self.run_bridge(arguments=["--transaction-evidence"])
        self.assertEqual((0, ""), (code, errors))
        self.assertEqual([event["order_id"]], self.details)
        record = json.loads(output)["orders"][0]
        self.assertEqual((dt.date.today() - dt.timedelta(days=500)).isoformat(), record["order_placed_date"])
        self.assertEqual([event], record["payment_events"])
        self.assertFalse(record["financial_evidence"]["purchase_eligible"])
        self.assertNotIn("refund_evidence", record)
        self.assertEqual(1, payments.call_count)

    def test_recent_charges_retain_competitors_and_corroboration_preserves_occurrences(self):
        today = dt.date.today()
        current, old = "113-8849250-2919462", "114-1111111-2222222"
        charge = {"key": "current", "order_id": current, "signed_cents": -6500,
                  "date": today.isoformat(), "complete": True, "payment_identity": "python:visa:1234", "currency": "USD"}
        competitor = dict(charge, key="old", order_id=old)
        for mode in ("corroborated", "detail_failure", "missing_detail_event", "global_duplicate", "detail_duplicate", "global_failure"):
            with self.subTest(mode=mode):
                def ledger(session, days, order_id=None):
                    if order_id is None:
                        if mode == "global_failure":
                            raise RuntimeError("unavailable history")
                        return [charge, competitor, *([charge] if mode == "global_duplicate" else [])]
                    if mode == "detail_failure":
                        raise RuntimeError("unavailable order ledger")
                    if mode == "missing_detail_event":
                        return []
                    return [charge, *([charge] if mode == "detail_duplicate" else [])]

                with patch.object(bridge, "payment_history", side_effect=ledger):
                    code, output, errors, _ = self.run_bridge({today.year: [Order(current, today, 65)]}, ["--transaction-evidence"])
                self.assertEqual(0, code)
                records = {r["order_number"]: r for r in json.loads(output)["orders"]}
                self.assertEqual([current], self.details)  # No historical purchase-detail backfill.
                if mode == 'global_failure':
                    self.assertEqual([], records[current]['payment_events'])
                    self.assertFalse(records[current]['financial_evidence']['payments_complete'])
                    continue
                self.assertEqual([dict(competitor, competition_only=True, competition_reason='outside_purchase_scope')], records[old]["payment_events"])
                events = records[current]["payment_events"]
                self.assertEqual(2 if mode.endswith("duplicate") else 1, len(events))
                self.assertTrue(all(e["key"] == "current" for e in events))
                self.assertEqual(mode not in ("global_duplicate", "detail_duplicate", "global_failure"), all(e["complete"] for e in events))
                self.assertEqual(mode == "corroborated", records[current]["financial_evidence"]["payments_complete"])

    def test_unique_charge_corroboration_accepts_different_dates_without_merging_repeated_charges(self):
        today = dt.date.today()
        number = "113-8849250-2919462"
        charge = {"key": "global", "order_id": number, "signed_cents": -6500,
                  "date": today.isoformat(), "complete": True, "payment_identity": "python:visa:1234", "currency": "USD"}
        earlier = (today - dt.timedelta(days=1)).isoformat()
        ledger_charge = dict(charge, key="ledger", date=earlier)
        for mode in ("unique", "pending", "global_repeat", "ledger_repeat", "other_card", "other_amount"):
            with self.subTest(mode=mode):
                observed = [dict(charge)]
                ledger = [dict(ledger_charge)]
                if mode == "pending":
                    ledger[0]["complete"] = False
                if mode == "global_repeat":
                    observed.append(dict(charge, key="repeat", date=earlier))
                if mode == "ledger_repeat":
                    ledger.append(dict(ledger_charge, key="repeat", date=today.isoformat()))
                if mode == "other_card":
                    ledger[0]["payment_identity"] = "python:visa:4321"
                if mode == "other_amount":
                    ledger[0]["signed_cents"] = -6400
                with patch.object(bridge, "payment_history", side_effect=lambda session, days, order_id=None: ledger if order_id else observed):
                    code, output, errors, _ = self.run_bridge({today.year: [Order(number, today, 65)]}, ["--transaction-evidence"])
                self.assertEqual((0, ""), (code, errors))
                record = json.loads(output)["orders"][0]
                self.assertEqual(mode == "unique", record["financial_evidence"]["payments_complete"])
                events = record["payment_events"]
                if mode in ("unique", "pending"):
                    self.assertEqual(1, len(events))
                    self.assertEqual("global", events[0]["key"])
                    self.assertEqual([earlier, today.isoformat()], events[0]["matching_dates"])
                    self.assertEqual(mode == "unique", events[0]["complete"])
                else:
                    self.assertGreaterEqual(len(events), 2)

    @staticmethod
    def payment_row(**changes):
        return dict(dict(formattedDate=dt.date.today().strftime('%B %d, %Y'), formattedAmount='-$17.29', status='Completed',
            orderData=[dict(orderDisplayString='Order #113-8849250-2919462')],
            paymentMethodDisplayStringData=dict(paymentMethodName='Visa',paymentMethodNumber=dict(lastDigits='1234'))), **changes)

    @unittest.skipUnless(importlib.util.find_spec('amazonorders'), 'install the reviewed requirements lock')
    def test_observed_json_shape_approved_charge_refund_and_pending(self):
        # Entirely synthetic values, with the field layout observed in raw capture.
        def row(status, amount, kind, label, number):
            return dict(formattedDate=dt.date.today().strftime('%B %d, %Y'), formattedAmount=amount,
                orderData=[dict(orderDisplayString='Order #' + number,
                               orderDetailsUrl='https://www.amazon.com/order-details?orderID=' + number)],
                paymentMethodDisplayStringData=dict(paymentMethodName='Visa Debit Card •••• 0012'),
                statusInfo=dict(status=status, label=label, amountDetailsStatusType=kind),
                statementDescriptor='AMAZON SYNTHETIC', transactionFilterTags=['REFUND'] if kind == 'Refund' else [],
                transactionKey='sample|USD|17.29|' + number)
        rows = [row('Approved', '-$17.29', 'Charge', 'Charged', '111-1111111-1111111'),
                row('Approved', '$3.41', 'Refund', 'Refunded', 'D22-2222222-2222222'),
                row('Pending', '-$29.83', 'Charge', 'Pending', '333-3333333-3333333')]
        session, calls = self.payment_session([self.payment_page(rows)])
        capture = bridge.PaymentCapture(30, 'first_page', True)
        session.bridge_capture = capture
        with patch('requests.adapters.HTTPAdapter.send', side_effect=AssertionError('Live HTTP forbidden')):
            events = bridge.payment_history(session, 30)
        self.assertEqual([-1729, 341], [event['signed_cents'] for event in events])
        self.assertEqual(['111-1111111-1111111', 'D22-2222222-2222222'], [event['order_id'] for event in events])
        self.assertTrue(all(event['complete'] for event in events))
        self.assertEqual(['python:visa debit card:0012'] * 2, [event['payment_identity'] for event in events])
        self.assertEqual(['settled', 'settled', 'pending'], [r['status'] for r in capture.rows()])
        self.assertEqual((2, 0, 'loaded'), (capture.data['validated_rows'], capture.data['rejected_rows'], capture.data['health']))
        self.assertEqual(1, len(calls))
        for change in [dict(statusInfo=dict(status='Unknown', label='Charged', amountDetailsStatusType='Charge')),
                       dict(status='Pending'),
                       dict(paymentMethodDisplayStringData=dict(paymentMethodName='Visa Debit Card •••• 0012',
                                                                paymentMethodNumber=dict(lastDigits='9999'))),
                       dict(orderData=[]),
                       dict(orderData=[dict(orderDisplayString='Order #X22-2222222-2222222')])]:
            with self.subTest(change=change):
                session, _ = self.payment_session([self.payment_page([dict(rows[0], **change)])])
                session.bridge_capture = bridge.PaymentCapture(30, 'first_page', True)
                with self.assertRaises(bridge.CaptureStopped):
                    bridge.payment_history(session, 30)
                self.assertEqual(0, session.bridge_capture.data['validated_rows'])

    @staticmethod
    def payment_page(rows, more=False, cursor=None, continuation=False):
        from bs4 import BeautifulSoup
        if continuation:
            return types.SimpleNamespace(response=types.SimpleNamespace(status_code=200, json=lambda:
                dict(displayResponse=dict(transactionsList=rows, lastEvaluatedKey=cursor))))
        data = dict(props=dict(pageProps=dict(token='secret-token', request=dict(locale='en_US'), state=dict(transactionResponseState=
            dict(visibleTransactionResponse=dict(transactionList=rows), hasMore=more, lastEvaluatedPageKey=cursor)))))
        return types.SimpleNamespace(response=types.SimpleNamespace(status_code=200),
            parsed=BeautifulSoup('<script id="__NEXT_DATA__">' + json.dumps(data) + '</script>', 'html.parser'))

    def payment_session(self, responses):
        from amazonorders.conf import AmazonOrdersConfig
        from amazonorders.transactions import TransactionsPage
        calls = []
        def post(url, **kwargs):
            calls.append((url,kwargs))
            response = responses[len(calls)-1]
            if isinstance(response, Exception):
                raise response
            return response
        return types.SimpleNamespace(config=AmazonOrdersConfig(data={'domain':'amazon.com'}),post=post,
            check_response=lambda *a, **kw: None), calls

    @unittest.skipUnless(importlib.util.find_spec('amazonorders'), 'install the reviewed requirements lock')
    def test_first_page_returns_same_matching_events_without_claiming_history_coverage(self):
        number = '113-8849250-2919462'
        events = {}
        for mode in ('first_page', 'history'):
            session, calls = self.payment_session([self.payment_page([self.payment_row()]),
                                                 self.payment_page([self.payment_row()])])
            code, output, _, _ = self.run_bridge(
                {dt.date.today().year: [Order(number, dt.date.today(), 17.29)]},
                arguments=['--transaction-evidence', '--capture-mode', mode], payment_session=session)
            root = json.loads(output)
            self.assertEqual(0, code)
            self.assertEqual(1 if mode == 'first_page' else 2, len(calls))
            events[mode] = root['orders'][0]['payment_events']
            self.assertEqual(1, len(events[mode]))
            self.assertTrue(events[mode][0]['complete'])
            self.assertFalse(events[mode][0].get('competition_only', False))
            self.assertEqual(mode == 'history', root['orders'][0]['financial_evidence']['payments_complete'])
            self.assertEqual(mode == 'history', root['payment_capture']['order_ledgers_complete'])
        self.assertEqual(events['history'], events['first_page'])

    @unittest.skipUnless(importlib.util.find_spec('amazonorders'), 'install the reviewed requirements lock')
    def test_v3_first_page_is_bounded_even_with_refunds_and_explicit_empty_continuation(self):
        for rows, more in [([self.payment_row(), self.payment_row(formattedAmount='$3.41')], True), ([], True), ([], False)]:
            with self.subTest(rows=len(rows), more=more):
                session, calls = self.payment_session([self.payment_page(rows, more, 'private-cursor' if more else None)])
                with patch('requests.adapters.HTTPAdapter.send', side_effect=AssertionError('Live HTTP forbidden')):
                    code, output, diagnostics, _ = self.run_bridge(arguments=['--transaction-evidence','--capture-mode','first_page'], payment_session=session)
                root = json.loads(output)
                self.assertEqual(0, code)
                self.assertEqual(1, len(calls))
                self.assertEqual([], self.details)  # Refunds do not trigger old-order backfill.
                self.assertEqual('partial', root['outcomes']['payments'])
                self.assertEqual('loaded', root['payment_capture']['health'])
                self.assertEqual('partial' if more else 'exhausted', root['payment_capture']['coverage'])
                self.assertFalse(root['payment_capture']['order_ledgers_complete'])
                self.assertEqual([-1729,341] if rows else [], [r['signed_cents'] for r in root['payment_observations']])
                events = [event for order in root['orders'] for event in order.get('payment_events', [])]
                self.assertEqual([-1729,341] if rows else [], [e['signed_cents'] for e in events])
                if rows:
                    self.assertTrue(events[0]['competition_only'])  # No purchase facts were fetched.
                    self.assertTrue(events[1]['complete'])
                for secret in ('private-cursor','secret-token','113-8849250-2919462','1234'):
                    self.assertNotIn(secret, diagnostics)

    @unittest.skipUnless(importlib.util.find_spec('amazonorders'), 'install the reviewed requirements lock')
    def test_payment_diagnostics_distinguish_structure_and_parse_failure_without_page_data(self):
        from bs4 import BeautifulSoup
        cases = [
            ('<p>private-body</p>', 'parse_page', 'AmazonAuthError', {}),
            ('<script id="__NEXT_DATA__">private-body</script>', 'embedded_decode', 'JSONDecodeError', {'data': 1}),
            ('<script id="__NEXT_DATA__">{"private-body":1}</script>', 'embedded_state', 'KeyError', {'data': 1}),
            ('<form><input name="ppw-widgetState" value="private-body"></form>', 'form_fields', 'ValueError', {'form': 1}),
            ('<form name="signIn"><input type="password" value="private-body"></form>'
             '<input id="captchacharacters">', 'parse_page', 'AmazonAuthError', {'signin': 1, 'password': 1, 'captcha': 1}),
        ]
        for html, operation, error, counts in cases:
            with self.subTest(operation=operation, counts=counts):
                response = types.SimpleNamespace(response=types.SimpleNamespace(status_code=200,
                    url='https://www.amazon.com/fixture?token=private-url'), parsed=BeautifulSoup(html, 'html.parser'))
                session, calls = self.payment_session([response])
                code, output, stderr, _ = self.run_bridge(arguments=['--transaction-evidence', '--capture-mode', 'first_page'], payment_session=session)
                diagnostic = json.loads(next(line for line in stderr.splitlines() if line.startswith('{')))
                self.assertEqual((operation, error, 'other'), (diagnostic['operation'], diagnostic['error_kind'], diagnostic['location']))
                self.assertEqual(dict({key: 0 for key in ('form','data','container','rows','signin','password','captcha','alerts')}, **counts), diagnostic['structure'])
                self.assertEqual([], json.loads(output)['payment_observations'])
                self.assertEqual(1, len(calls))
                for secret in ('private-body', 'private-url', 'https://', 'Traceback'):
                    self.assertNotIn(secret, stderr)

    @unittest.skipUnless(importlib.util.find_spec('amazonorders'), 'install the reviewed requirements lock')
    def test_signin_redirect_history_invalidates_even_a_recognized_final_payment_page(self):
        for target, requires_login in [('/ap/signin?token=private-token', True),
                ('https://www.amazon.com/ap/signin?token=private-token', True),
                ('/ap/signin/extra', True), ('/ap/signin-other', False),
                ('/cpe/yourpayments/transactions?return=/ap/signin', False)]:
            with self.subTest(target=target):
                response = self.payment_page([self.payment_row()])
                response.response.url = 'https://www.amazon.com/cpe/yourpayments/transactions'
                response.response.history = [types.SimpleNamespace(status_code=302,
                    url=response.response.url, headers={'Location': target})]
                session, calls = self.payment_session([response])
                code, output, stderr, _ = self.run_bridge(arguments=['--transaction-evidence', '--capture-mode', 'first_page'], payment_session=session)
                self.assertEqual(3 if requires_login else 0, code)
                self.assertEqual(1, len(calls))
                if requires_login:
                    self.assertEqual('', output)
                    self.assertIn('"location":"signin_redirect"', stderr)
                    self.assertIn('"health":"auth_required"', stderr)
                    self.assertIn('"observations":0', stderr)
                else:
                    self.assertEqual(1, len(json.loads(output)['payment_observations']))
                self.assertNotIn('private-token', stderr)

    @unittest.skipUnless(importlib.util.find_spec('amazonorders'), 'install the reviewed requirements lock')
    def test_v3_retains_only_earlier_recognized_rows_and_identifies_failed_stage(self):
        from bs4 import BeautifulSoup
        from requests.exceptions import ConnectionError
        alert = types.SimpleNamespace(response=types.SimpleNamespace(status_code=200), parsed=BeautifulSoup(
            '<div class="a-alert-container"><h4 class="a-alert-heading">Oops. Something went wrong.</h4>'
            '<div class="a-alert-content">We encountered an error. Please refresh your page.</div></div>', 'html.parser'))
        # JSON continuation failures are distinct from HTML refresh-required load failures.
        for stage, responses, expected_exit, expected_rows, reason in [
            ('global_bootstrap',[alert,alert],4,0,'load_failure'),
            ('global_continuation',[self.payment_page([self.payment_row()],True,'cursor'), ValueError('private body')],0,1,'schema_failure'),
            ('global_continuation',[self.payment_page([self.payment_row()],True,'cursor'), ConnectionError('private body')],0,1,'transport_failure'),
            ('order_ledger_bootstrap',[self.payment_page([self.payment_row()]),alert,alert],0,1,'load_failure'),
            ('order_ledger_continuation',[self.payment_page([self.payment_row()]), self.payment_page([self.payment_row()],True,'cursor'), ValueError('private body')],0,1,'schema_failure')]:
            with self.subTest(stage=stage):
                session,calls = self.payment_session(responses)
                code,output,diagnostics,_ = self.run_bridge({dt.date.today().year:[Order('113-8849250-2919462',dt.date.today(),17.29)]},
                    ['--transaction-evidence'],payment_session=session)
                root = json.loads(output)
                self.assertEqual(expected_exit,code)
                self.assertEqual(expected_rows,len(root['payment_observations']))
                self.assertEqual(stage,root['payment_capture']['terminal_stage'])
                self.assertEqual(reason,root['payment_capture']['stop_reason'])
                self.assertNotEqual('loaded',root['payment_capture']['health'])
                self.assertTrue(all(not r['financial_evidence']['payments_complete'] for r in root['orders']))
                self.assertEqual(expected_rows, len([e for r in root['orders'] for e in r['payment_events']]))
                self.assertNotIn('private body',diagnostics)
                self.assertEqual(len(responses),len(calls))
        session,calls = self.payment_session([self.payment_page([self.payment_row()],True,'cursor'),bridge.LoginRequired()])
        code,output,diagnostics,_ = self.run_bridge(arguments=['--transaction-evidence'],payment_session=session)
        self.assertEqual(0, code)
        self.assertEqual('partial', json.loads(output)['outcomes']['payments'])
        self.assertTrue(json.loads(output)['orders'][0]['payment_events'][0]['complete'])
        self.assertIn('"health":"auth_required"', diagnostics)

    @unittest.skipUnless(importlib.util.find_spec('amazonorders'), 'install the reviewed requirements lock')
    def test_v3_malformed_and_multi_order_rows_preserve_unknown_facts_and_equal_refunds(self):
        rows = [self.payment_row(formattedAmount='$3.41'), self.payment_row(formattedAmount='$3.41'),
            self.payment_row(orderData=[dict(orderDisplayString='Order #113-8849250-2919462'),dict(orderDisplayString='Order #114-1111111-2222222')]),
            self.payment_row(formattedAmount=None,formattedDate=None,status=None,paymentMethodDisplayStringData={}),
            self.payment_row(status='Pending'), self.payment_row(formattedAmount='-$8.19 CAD'), 'malformed']
        session,_ = self.payment_session([self.payment_page(rows)])
        code,output,_,_ = self.run_bridge(arguments=['--transaction-evidence','--capture-mode','first_page'],payment_session=session)
        root = json.loads(output)
        self.assertEqual(0,code)
        self.assertEqual('partial',root['outcomes']['payments'])
        self.assertEqual('partial',root['payment_capture']['coverage'])
        self.assertEqual(4,root['payment_capture']['rejected_rows'])  # Valid pending rows are excluded, not malformed.
        observations = root['payment_observations']
        self.assertEqual(2,observations[0]['multiplicity'])
        self.assertTrue(observations[0]['ambiguous'])
        self.assertEqual(['113-8849250-2919462','114-1111111-2222222'],observations[1]['order_ids'])
        self.assertIsNone(observations[2]['signed_cents'])
        self.assertIsNone(observations[2]['date'])
        self.assertIsNone(observations[2]['payment_identity'])
        self.assertEqual('unknown',observations[2]['status'])
        self.assertEqual('pending',observations[3]['status'])
        self.assertEqual((-819, 'CAD'), (observations[4]['signed_cents'], observations[4]['currency']))
        self.assertEqual(2, root['payment_capture']['validated_rows'])

    @unittest.skipUnless(importlib.util.find_spec('amazonorders'), 'install the reviewed requirements lock')
    def test_v3_repeated_cursor_and_soft_deadline_are_partial_not_exhaustion(self):
        for reason in ('repeated_cursor','time_budget','missing_cursor'):
            with self.subTest(reason=reason):
                session,calls = self.payment_session([self.payment_page([self.payment_row()],True,None if reason == 'missing_cursor' else 'cursor'),
                    self.payment_page([self.payment_row(formattedAmount='$3.41')],cursor='cursor',continuation=True)])
                with patch.object(bridge.time,'monotonic',side_effect=lambda: 1000 if reason == 'time_budget' and calls else 0):
                    code,output,_,_ = self.run_bridge(arguments=['--transaction-evidence'],payment_session=session)
                root = json.loads(output)
                self.assertEqual(0,code)
                self.assertEqual(reason,root['payment_capture']['stop_reason'])
                self.assertEqual('partial',root['payment_capture']['coverage'])
                self.assertEqual(2 if reason == 'repeated_cursor' else 1,len(calls))
                self.assertTrue(root['payment_observations'])

    def test_preflight_rejects_unreviewed_auth_version(self):
        output, errors = io.StringIO(), io.StringIO()
        versions = {"amazon-orders": "6.0.4", "amazon-auth": "1.0.0"}
        with patch("importlib.metadata.version", side_effect=versions.__getitem__), redirect_stdout(output), redirect_stderr(errors):
            code = bridge.main(["--config-path", "unused.yml", "--preflight"])
        self.assertEqual((1, ""), (code, output.getvalue()))

    def test_v4_order_details_survive_later_failure_and_auth_stops_payments(self):
        today = dt.date.today()
        first, second = '113-8849250-2919462', '114-1111111-2222222'
        for error, stop in [(RuntimeError('private failure'), False),
                            (bridge.LoginRequired('Amazon CAPTCHA challenge'), True), (RedirectError('private redirect'), True)]:
            with self.subTest(error=type(error).__name__), patch.object(bridge, 'payment_history', return_value=[]) as payments:
                code, output, stderr, _ = self.run_bridge({today.year: [Order(first, today, 10), Order(second, today, 20)]},
                    ['--transaction-evidence'], detail_error_after=2, detail_error=error)
                root = json.loads(output)
                self.assertEqual(0, code)
                self.assertEqual('partial', root['outcomes']['orders'])
                self.assertEqual([first], [r['order_number'] for r in root['orders']])
                self.assertTrue(root['orders'][0]['financial_evidence']['purchase_eligible'])
                self.assertTrue(root['acquisition']['orders']['successful'])
                self.assertEqual('order_detail', root['acquisition']['orders']['stage'])
                self.assertEqual(0 if stop else 2, payments.call_count)
                self.assertNotIn('private', stderr + output)
                diagnostics = [json.loads(line) for line in stderr.splitlines() if line.startswith('{')]
                self.assertEqual('order_failure', diagnostics[0]['operation'])
                self.assertEqual('order_detail', diagnostics[0]['stage'])
                self.assertTrue(diagnostics[0]['prior_success'])
                if isinstance(error, bridge.LoginRequired):
                    self.assertEqual('captcha', diagnostics[-1]['trigger'])

    def test_v4_paged_order_api_exposes_prior_page_before_later_exception(self):
        capture = bridge.PaymentCapture(30)
        client = types.SimpleNamespace(get_orders_page=MagicMock(side_effect=[
            types.SimpleNamespace(items=['first'], cursor={'start_index': 1}), RuntimeError('private')]))
        pages = bridge.order_summaries(client, dt.date.today().year, True, capture)
        self.assertEqual('first', next(pages))
        with self.assertRaises(RuntimeError):
            next(pages)
        self.assertTrue(capture.acquisition['orders']['successful'])
        self.assertEqual(1, client.get_orders_page.call_args.kwargs['limit'])
        self.assertEqual({'start_index': 1}, client.get_orders_page.call_args.kwargs['cursor'])

    def test_v4_skipped_orders_never_backfill_and_payments_remain_rehabilitatable(self):
        session, calls = self.payment_session([self.payment_page([self.payment_row()])])
        code, output, _, order_calls = self.run_bridge(arguments=['--transaction-evidence', '--skip-orders'], payment_session=session)
        root = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual([], order_calls)
        self.assertEqual([], self.details)
        self.assertEqual(1, len(calls))
        self.assertEqual('skipped', root['outcomes']['orders'])
        self.assertFalse(root['payment_capture']['order_ledgers_complete'])
        event = root['orders'][0]['payment_events'][0]
        self.assertTrue(event['complete'])
        self.assertEqual('order_traversal_failed', event['competition_reason'])

    def test_v4_recognized_empty_resets_health_but_all_rejected_does_not(self):
        for rows, successful in [([], True), ([self.payment_row()], True),
                                  ([self.payment_row(status='Pending')], False), (['invalid'], False)]:
            with self.subTest(rows=rows):
                session, _ = self.payment_session([self.payment_page(rows)])
                code, output, _, _ = self.run_bridge(arguments=['--transaction-evidence', '--skip-orders'], payment_session=session)
                self.assertEqual(0, code)
                self.assertEqual(successful, json.loads(output)['acquisition']['payments']['successful'])

    def test_v4_later_rate_limit_preserves_global_events_and_stops_requests(self):
        response = self.payment_page([])
        response.response.status_code = 429
        session, calls = self.payment_session([self.payment_page([self.payment_row()], True, 'cursor'), response])
        code, output, _, _ = self.run_bridge(arguments=['--transaction-evidence', '--skip-orders'], payment_session=session)
        root = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual(2, len(calls))
        self.assertEqual('rate_limited', root['acquisition']['payments']['failure'])
        self.assertTrue(root['acquisition']['payments']['successful'])
        self.assertTrue(root['orders'][0]['payment_events'][0]['complete'])
        self.assertFalse(root['orders'][0]['financial_evidence']['payments_complete'])

    def test_v4_ledger_failure_retains_earlier_complete_ledger_and_refund_then_stops(self):
        today = dt.date.today()
        numbers = ['113-8849250-2919462', '114-1111111-2222222', '115-1111111-2222222']
        throttled = self.payment_page([])
        throttled.response.status_code = 429
        for failure in [bridge.LoginRequired('private captcha'), ValueError('private schema'),
                        bridge.CaptureStopped('transport_failure'), throttled]:
            with self.subTest(failure=type(failure).__name__):
                session, calls = self.payment_session([self.payment_page([]),
                    self.payment_page([self.payment_row(), self.payment_row(formattedAmount='$3.00')]), failure])
                code, output, diagnostics, _ = self.run_bridge({today.year:[Order(number, today, 17.29) for number in numbers]},
                    ['--transaction-evidence'], payment_session=session)
                root = json.loads(output)
                self.assertEqual(0, code)
                self.assertEqual(3, len(calls))
                self.assertEqual('partial', root['outcomes']['payments'])
                self.assertEqual('ledger', root['acquisition']['payments']['stage'])
                self.assertTrue(root['acquisition']['payments']['successful'])
                self.assertFalse(root['payment_capture']['order_ledgers_complete'])
                first = root['orders'][0]
                self.assertTrue(first['financial_evidence']['payments_complete'])
                self.assertEqual([-1729, 300], [e['signed_cents'] for e in first['payment_events']])
                self.assertTrue(all(e['complete'] for e in first['payment_events']))
                self.assertFalse(root['orders'][1]['financial_evidence']['payments_complete'])
                self.assertNotIn('private', output + diagnostics)

    def test_ledger_load_failure_continues_with_priority_and_bounded_attempts(self):
        today = dt.date.today()
        numbers = [f'113-{i:07}-1234567' for i in range(7)]
        def row(number):
            return self.payment_row(orderData=[dict(orderDisplayString='Order #' + number)])
        alert = '<div class="a-alert-container"><h4 class="a-alert-heading">Oops. Something went wrong.</h4><div class="a-alert-content">We encountered an error. Please refresh your page.</div></div>'
        from bs4 import BeautifulSoup
        error_page = types.SimpleNamespace(response=types.SimpleNamespace(status_code=200),
                                          parsed=BeautifulSoup(alert, 'html.parser'))
        # Two later orders have global evidence: try them before the first order.
        # The first preferred ledger fails, but the second must still qualify.
        session, calls = self.payment_session([
            self.payment_page([row(numbers[5]), row(numbers[6])]), error_page, error_page,
            self.payment_page([row(numbers[6])]),
            self.payment_page([row(numbers[0])]), self.payment_page([row(numbers[1])]),
            self.payment_page([row(numbers[2])]), self.payment_page([row(numbers[3])]),
            self.payment_page([row(numbers[4])])])
        code, output, diagnostics, _ = self.run_bridge(
            {today.year: [Order(number, today, 17.29) for number in numbers]},
            ['--transaction-evidence'], payment_session=session)
        root = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual([numbers[5], numbers[5], numbers[6], *numbers[:5]],
                         [url.split('transactionTag=')[1] for url, _ in calls[1:]])
        orders = {o['order_number']: o for o in root['orders']}
        self.assertTrue(orders[numbers[6]]['financial_evidence']['payments_complete'])
        self.assertTrue(orders[numbers[6]]['payment_events'][0]['complete'])
        self.assertFalse(orders[numbers[5]]['financial_evidence']['payments_complete'])
        self.assertTrue(orders[numbers[4]]['financial_evidence']['payments_complete'])
        self.assertEqual('partial', root['outcomes']['payments'])
        self.assertFalse(root['payment_capture']['order_ledgers_complete'])
        self.assertEqual('load_failure', root['payment_capture']['stop_reason'])
        self.assertEqual('load_failure', root['acquisition']['payments']['failure'])
        self.assertIn('continue_bounded', diagnostics)
        self.assertNotIn('failure_budget', diagnostics)
        self.assertNotIn(numbers[5], diagnostics)

    def test_ledger_failure_budget_counts_failed_orders_not_successes_or_refresh_requests(self):
        today = dt.date.today()
        numbers = [f'113-{i:07}-1234567' for i in range(8)]
        from bs4 import BeautifulSoup
        alert = '<div class="a-alert-container"><h4 class="a-alert-heading">Oops. Something went wrong.</h4><div class="a-alert-content">We encountered an error. Please refresh your page.</div></div>'
        error_page = types.SimpleNamespace(response=types.SimpleNamespace(status_code=200), parsed=BeautifulSoup(alert, 'html.parser'))
        session, calls = self.payment_session([self.payment_page([]),
            error_page, error_page, self.payment_page([]), error_page, error_page, self.payment_page([]),
            error_page, error_page, error_page, error_page, error_page, error_page])
        code, output, diagnostics, _ = self.run_bridge(
            {today.year: [Order(number, today, 17.29) for number in numbers]},
            ['--transaction-evidence'], payment_session=session)
        root = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual(13, len(calls))  # global, five failed orders with refreshes, two successes
        self.assertTrue(all(numbers[7] not in url for url, _ in calls))
        self.assertEqual('partial', root['outcomes']['payments'])
        self.assertEqual('load_failure', root['payment_capture']['stop_reason'])
        self.assertFalse(root['payment_capture']['order_ledgers_complete'])
        self.assertEqual('load_failure', root['acquisition']['payments']['failure'])
        policies = [json.loads(line) for line in diagnostics.splitlines() if line.startswith('{') and json.loads(line).get('operation') == 'ledger_policy']
        self.assertEqual([1, 2, 3, 4, 5], [p['load_failures'] for p in policies])
        self.assertEqual(['continue_bounded'] * 4 + ['stop'], [p['action'] for p in policies])
        self.assertEqual('failure_budget', policies[-1]['reason'])
        self.assertEqual(7, policies[-1]['attempts'])

    def test_configured_ledger_failure_limit_reaches_requested_boundary(self):
        today = dt.date.today()
        for limit in (1, 30):
            with self.subTest(limit=limit):
                numbers = [f'113-{i:07}-1234567' for i in range(limit + 3)]
                # A success before and between failures must not consume/reset the budget.
                pages = [self.payment_page([]), self.payment_page([]), bridge.TransactionLoadFailure()]
                if limit > 1:
                    pages += [self.payment_page([])] + [bridge.TransactionLoadFailure() for _ in range(limit - 1)]
                session, calls = self.payment_session(pages)
                code, output, diagnostics, _ = self.run_bridge(
                    {today.year: [Order(number, today, 17.29) for number in numbers]},
                    ['--transaction-evidence', '--ledger-failure-limit', str(limit)], payment_session=session)
                root = json.loads(output)
                self.assertEqual(0, code)
                self.assertEqual(len(pages), len(calls))
                self.assertEqual('partial', root['outcomes']['payments'])
                policies = [json.loads(line) for line in diagnostics.splitlines() if line.startswith('{') and json.loads(line).get('operation') == 'ledger_policy']
                self.assertEqual(limit, len(policies))
                self.assertEqual(limit, policies[-1]['load_failures'])
                self.assertEqual(limit, policies[-1]['limit'])
                self.assertEqual('failure_budget', policies[-1]['reason'])

    def test_invalid_ledger_limit_fails_before_runtime_or_network(self):
        for limit in ('0', '-1', '1.5', 'true', '2147483648'):
            with self.subTest(limit=limit), patch.object(bridge, 'verify_runtime') as runtime, redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as error:
                    bridge.main(['--config-path', 'unused', '--ledger-failure-limit', limit])
                self.assertEqual(2, error.exception.code)
                runtime.assert_not_called()

    def test_v4_capture_bound_retains_only_previously_accepted_page_events(self):
        pages = []
        for index in range(5):
            rows = [self.payment_row(formattedAmount=f'-${cents // 100}.{cents % 100:02}')
                    for cents in range(index * 1000 + 1, index * 1000 + (1001 if index < 4 else 2))]
            pages.append(self.payment_page(rows, True, f'cursor-{index}', continuation=index > 0))
        session, calls = self.payment_session(pages)
        code, output, _, _ = self.run_bridge(arguments=['--transaction-evidence','--skip-orders'], payment_session=session)
        root = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual(5, len(calls))
        self.assertEqual('page_budget', root['payment_capture']['stop_reason'])
        self.assertEqual(4, root['payment_capture']['page_count'])
        self.assertEqual(4000, len(root['payment_observations']))
        events = [event for record in root['orders'] for event in record['payment_events']]
        self.assertEqual(4000, len(events))
        self.assertNotIn(-4001, [event['signed_cents'] for event in events])

    def test_v4_cancellation_bound_keeps_prior_confirmed_cancellations(self):
        today = dt.date.today()
        orders = [Order(f'113-{index:07}-1234567', today, 10, cancelled=True) for index in range(201)]
        code, output, _, _ = self.run_bridge({today.year:orders})
        root = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual('partial', root['outcomes']['orders'])
        self.assertEqual(200, len(root['cancellations']))
        self.assertEqual([], root['orders'])

    def test_v4_duplicate_and_pending_uncertainty_survives_later_auth(self):
        rows = [self.payment_row(), self.payment_row(), self.payment_row(status='Pending')]
        session, calls = self.payment_session([self.payment_page(rows, True, 'cursor'), bridge.LoginRequired()])
        code, output, _, _ = self.run_bridge(arguments=['--transaction-evidence', '--skip-orders'], payment_session=session)
        root = json.loads(output)
        self.assertEqual(0, code)
        self.assertEqual(2, len(calls))
        self.assertEqual(2, len(root['orders'][0]['payment_events']))
        self.assertFalse(any(e['complete'] for e in root['orders'][0]['payment_events']))
        self.assertEqual({'settled', 'pending'}, {row['status'] for row in root['payment_observations']})
        self.assertEqual(2, next(row for row in root['payment_observations'] if row['status'] == 'settled')['multiplicity'])


if __name__ == "__main__":
    unittest.main()
