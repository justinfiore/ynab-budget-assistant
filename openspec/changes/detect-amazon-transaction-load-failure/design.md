# Design

## Context

See proposal.md for why. At `5a9feb0`, `retailers.amazon.enabled: false` skips Amazon login, fetching, enrichment and login notices while Walmart and Sheetz keep their own switches. Amazon stays enabled by default. That flag is the operator pause. It is not a timer, and the protected Nextcloud config is currently holding it through 2026-12-15 13:40:14 UTC.

Transaction evidence is an HTTP session in `scripts/amazon_orders_bridge.py`, not a browser. `payment_history` posts to the pinned library's transaction-history URL. `ObservedPage._get_form_page` already refreshes once per history when the response is HTTP 200 and the alert is exactly "Oops. Something went wrong." / "We encountered an error. Please refresh your page." A second copy raises `AmazonOrdersError`. `load_history` then catches that exception, keeps already fetched orders, and sets `payments_complete` false. The next hourly process starts clean and contacts Amazon again. Qualified empty JSON is already distinct from an unknown layout. Login-required, CAPTCHA and sign-in rejection use exit code 3. `parent_changed` and `unknown_write_outcome` are enrichment read-back guards in the versioned Amazon journal; they do not record retrieval health.

The journal path is owner-only, locked, and written atomically (`ProtectedJournal`). A missing journal is an empty versioned document, not a failure. Cooldown state needs the same protection and a different document: enrichment recovery must not depend on, or be rewritten by, a load-failure timer.

## Goals / Non-Goals

**Goals:**

- Name the observed transaction-history page as a transaction-load failure after the existing single refresh fails, without adding a Wallet request.
- Persist an Amazon-only progressive cooldown that an hourly restart honors without reading or writing the protected config.
- After expiry, resume the normal `amazon-orders` fetch. Clear the cooldown only when that fetch requested transaction history and returned a successful schema-v1 envelope, including a qualified empty ledger.
- Expose an optional cooldown cap that defaults to 48 hours.
- Log the skip, expiry and resumed-fetch result without page bodies or account data.

**Non-Goals:**

- Confirming or repairing account throttling. The browser shows the same error, and another household account works; backoff only reduces request pressure.
- Changing `retailers.amazon.enabled`, ending the manual cooldown, or contacting Amazon during implementation planning.
- Backing off authentication failures, timeouts, unqualified layouts, or generic bridge crashes.
- Sharing one cooldown across Walmart or Sheetz, or folding this timer into enrichment intent.
- Retrying inside a run beyond the one refresh that already exists. No refresh loop, no in-process sleep, and no separate probe when the cooldown ends.

## Decisions

### Detect the page the bridge already refreshes

Reuse the alert comparison in `_get_form_page`: HTTP 200, normalized heading "Oops. Something went wrong.", normalized content "We encountered an error. Please refresh your page.", and no transaction form or transaction JSON. A second identical response on a request `payment_history` already posts, including an order-specific ledger, is a named load failure rather than a generic `AmazonOrdersError`.

The operator also saw this page on Wallet. This bridge never requests Wallet, and the pinned `TRANSACTION_HISTORY_URL` is the Payments transactions endpoint. Do not add a Wallet request to detect or clear the failure. If a future navigation change makes the existing transaction request land on Wallet and return this page, the same classifier covers it. Guessing a Wallet path would add the extra session this change is avoiding.

Alternative considered: treat every transaction-history exception as backoff. Rejected. Unqualified layouts, missing cursors and page bounds are evidence-quality failures; they already block financial completeness and should not pause a healthy account for a day.

### Keep the one refresh, then stop the run

The in-history refresh stays, including its rule that pagination input is repeated and the replacement page is still qualified. If the repeat is the same failure, the bridge exits with a dedicated non-zero code, distinct from exit 3 (login required) and from the generic exit 1. It emits no successful orders envelope. Groovy maps that code to "record cooldown and skip Amazon enrichment," not to "empty orders, continue matching."

Alternative considered: return the orders fetched before the ledger failed and only suppress `payments_complete`. That is the current behavior, and it still performs the order-history requests that a cooldown is meant to stop on the next run. After a confirmed load failure, this run does not enrich from a partial session.

### Persist cooldown beside the journal, not inside it

Store one small owner-only JSON document next to the configured Amazon journal, using `ProtectedJournal.atomic` for the write and the same symlink, size and permission checks on read. Suggested name: the journal path with a `.load-cooldown` suffix, so it follows `journal_file` across machines without a new config key. Fields: version, failure class, consecutive failure count, cooldown start, cooldown expiry. No order IDs, cookies, or response bodies.

Do not add this document to the enrichment journal. `ProtectedJournal.read` rejects a version other than 1 and requires `plans` and `mappings`. A sidecar keeps a corrupt cooldown from blocking category recovery, and keeps a cooldown write from looking like an enrichment plan.

A missing sidecar means no backoff. An unreadable, unsafe, or unsupported sidecar fails closed for Amazon only: skip Amazon, log that the cooldown record is unsafe, and still run Walmart and Sheetz. Do not delete or rewrite the operator's file automatically.

An owner-only lock file beside the sidecar serializes the fresh sidecar read, gate decision, retrieval and outcome update. A contending run skips Amazon without waiting, while other retailers continue. Re-read under the lock so an older successful run cannot delete a cooldown written by another run. Dry runs may acquire the retrieval lock but never change the cooldown sidecar.

Alternative considered: set `retailers.amazon.enabled: false` and have the operator set it back. That is the current manual cooldown. It requires editing the protected config, does not grow, and does not clear itself after a successful load. It remains the operator override and is not written by the importer.

Alternative considered: in-memory or process-local state. Hourly restarts would discard it, which is the bug.

### Progressive schedule, clock-based, no sleep

Default schedule, indexed by consecutive confirmed load failures: 1, 2, 4, 8, 16, 32 hours, then the cap. The cap defaults to 48 hours, so the seventh failure stays at 48 rather than doubling to 64. Further failures stay at the cap. Expiry is an absolute UTC timestamp, compared with the process start time. The process never sleeps. A run that starts during the cooldown skips Amazon and returns immediately to the other retailers.

The first step matches the hourly restart interval, so a failure cannot be retried on the next scheduled start. The 48-hour default matches the manual cooldown the operator already chose. `retailers.amazon.transaction_load_backoff.max_hours` is optional. Absence means 48. Validation rejects zero, negative, and non-integer values and names that key without printing credentials. Schema version stays 2. No migration.

A successful resumed fetch that requested transaction history sets consecutive failures to zero and removes the sidecar, or writes an inactive record. The next failure starts again at 1 hour. A resumed fetch that hits the same load failure increments the count and writes a new expiry from that fetch's start, not from the old expiry. A successful orders-only fetch, with transaction evidence disabled, does not clear the sidecar: it never asked the page whose failure started the cooldown. The Nextcloud deployment enables transaction evidence by using Python mode, so its resumed fetch does request that page.

Dry-run reads the sidecar and logs the decision. During an active cooldown it does not contact Amazon or show Amazon transaction previews, and it logs the expiry. With no active cooldown, including after expiry, it fetches and previews Amazon normally. It never creates, extends, or clears the sidecar, whether the fetch succeeds or encounters a transaction-load failure.

### Resume the normal fetch; do not probe

`BudgetAssistant` already branches on `config.amazonEnabled` before constructing work that calls Amazon. Add a second gate: enabled, and no active load cooldown. When the cooldown has expired, open the gate and run the existing fetch. Python mode with transaction evidence, the Nextcloud default, already calls `payment_history` inside that one bridge process. A separate probe would log in again and request the same page before the fetch requests it.

A dedicated non-zero exit for this failure means the bridge emits no envelope. Groovy records the longer cooldown and discards the run's Amazon results, so orders fetched before the ledger failed are not enriched. A successful schema-v1 envelope from a fetch that passed `--transaction-evidence` clears the cooldown, then enrichment proceeds with that envelope. There is no second bridge invocation.

`AmazonService.getOrders` remains responsible for not launching the Python bridge, the email fetcher, or supplemental refund email while the gate is closed. CSV loading is also skipped during cooldown so a stale file cannot be enriched as if the account had just been read.

### Observability

Log one secret-safe line for each decision: `active` with expiry, `resumed fetch recovered`, or `resumed fetch failed` with the next expiry. Include the failure class `transaction_load_failure` and the consecutive count. Do not log alert HTML, URLs with query tokens, or order identifiers. `AMAZON.md` documents that this pause is automatic and separate from `enabled: false`, that the cap defaults to 48 hours, and that clearing the sidecar by hand is only for after a manual browser test.

## Risks / Trade-offs

- [Backoff cannot tell throttling from a broken Amazon page] → The schedule is the mitigation the operator asked for. Logs call it a load failure, not a confirmed throttle. The manual browser test after 2026-12-15 13:40:14 UTC remains the recovery check.
- [The 48-hour cap still contacts Amazon every two days while the page is broken] → Accepted. Unbounded silence would hide a recovered account. The operator can set a higher `max_hours` or `enabled: false`.
- [Skipping CSV and email during a Python ledger failure delays memo enrichment that does not need Payments] → Accepted. The observed failure happened in a session that had already logged in and fetched orders. Stopping the whole Amazon integration is what keeps the next hourly run from opening another session.
- [Wallet is not requested, so a Wallet-only outage would not start this cooldown] → Accepted. The observed Payments page is the page `payment_history` already posts. Adding a Wallet request would double the session this change is trying to thin. The operator's manual browser test remains the check that Wallet itself recovered.
- [A clock step or timezone change moves expiry] → Store UTC instants and compare instants. Do not store local civil time.
- [A corrupt sidecar pauses Amazon until an operator removes it] → Fail closed on Amazon only. The log says the record is unsafe. Walmart and Sheetz still run. Enrichment journal recovery is unaffected.
- [Exit-code coupling between Python and Groovy can drift] → Pin the new code in both the bridge contract test and the Groovy fetcher test. Do not overload exit 3.

## Migration Plan

No config migration and no journal migration. Existing deployments have no sidecar, so the first run after install behaves as today until a load failure is observed. Rollback is removing the sidecar reader; an orphaned sidecar is then ignored. Do not deploy this by flipping `retailers.amazon.enabled` on Nextcloud. That switch stays false through the manual cooldown.

Implementation and tests use recorded fixtures only. They must not log in, fetch live orders, or call Amazon.

## Open Questions

None. Memo-only enrichment of orders fetched before a failed ledger is deferred to a separate change. This change discards that run's Amazon results.
