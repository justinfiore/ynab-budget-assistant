# Proposal

## Why

Amazon login and order fetching can succeed while Payments transactions and Wallet return HTTP 200 with the refresh-required error page and no transaction form or JSON. The importer already refuses to treat that page as a complete ledger, but the next hourly process still contacts Amazon, so a suspected account throttle can be retried every hour until an operator edits the protected config. Detect that load failure and back off progressively until a successful transactions load, without stopping Walmart or Sheetz.

## What Changes

- Recognize the observed refresh-required Payments transactions response as a transaction-load failure: HTTP 200, the exact "Oops. Something went wrong." / "We encountered an error. Please refresh your page." alert, and no transaction form or transaction JSON. This is not an empty successful history and not an authentication failure. The same classification applies if that page is returned for an order-specific ledger. Wallet is the same failure only when the existing transaction retrieval already received that page; this change adds no Wallet request.
- Keep the existing one-refresh retry inside a single retrieval. A second identical page starts progressive backoff. Do not loop refreshes.
- Persist the backoff across hourly process restarts. While it is active, skip Amazon login, order fetching, transaction evidence, refund-email retrieval, enrichment and login notices. Leave `retailers.amazon.enabled` unchanged so the manual pause at `5a9feb0` remains the operator control.
- Continue Walmart and Sheetz on their own settings. A failed Amazon load must not disable them, and their failures must not start or extend the Amazon backoff.
- Do not send a separate probe when the backoff elapses. Resume the normal `amazon-orders` fetch, which already requests transaction history when transaction evidence is enabled. A successful schema-v1 envelope from a fetch that requested transaction history clears the backoff, including a qualified empty ledger. A successful orders-only fetch does not. The same load failure lengthens the wait and discards that run's partial Amazon results. Authentication challenges, sign-in rejection and other fetch failures keep their current handling and do not use this schedule.
- Add an optional cooldown cap, defaulting to 48 hours. The schedule doubles from one hour and never exceeds the configured cap. Absence of the setting keeps 48 hours. Schema version stays 2.
- Surface the active backoff, its expiry and whether the resumed fetch recovered or failed, without logging page bodies, cookies or account data.
- Do not contact Amazon, change the protected Nextcloud config, or clear the manual cooldown that runs through 2026-12-15 13:40:14 UTC. The first resumed fetch happens only after an operator re-enables Amazon following that cooldown and a manual browser test.

Account throttling is a hypothesis, not a confirmed cause. The same error is visible in the signed-in browser through Amazon's own navigation, while another household account loads. Backoff reduces request pressure; it does not claim to repair the account.

Keeping memo-only enrichment when orders load but the ledger fails is a separate change. This change discards that run's Amazon results.

## Capabilities

### New Capabilities

- `amazon-transaction-load-backoff`: Detect a failed Amazon transactions load, distinguish it from an empty ledger and from authentication failure, and pause only Amazon across process restarts until a later normal fetch loads transactions successfully.

### Modified Capabilities

- `amazon-order-fetching`: A recognized transaction-load failure must not be reported as a successful empty history, and an active backoff must skip Amazon retrieval while other retailers continue.

## Impact

- Python bridge transaction retrieval (`scripts/amazon_orders_bridge.py`) and its fixture tests. The bridge already refreshes this error page once per history and then raises; it does not yet name the failure for the scheduler. No new Wallet request is added.
- `AmazonService`, `PythonAmazonOrderFetcher` and `BudgetAssistant.executeWorkflow`, which today skip all Amazon work only when `retailers.amazon.enabled` is false.
- A new owner-only persisted cooldown record beside the Amazon journal, using the existing protected atomic write. The enrichment journal's `parent_changed` and `unknown_write_outcome` guards stay separate and are not reused as the cooldown store.
- `Configuration`, `ConfigSchema` and `config.example.yml` for the optional cooldown cap. No schema migration and no change to the default `enabled: true`.
- `AMAZON.md` and `config.example.yml`: document detection, the progressive schedule, the 48-hour default cap, persistence across restarts, and the difference from the manual pause.
- No new dependency, no Amazon contact, and no change to Walmart or Sheetz configuration. Verification stays on fixtures; no live Amazon login or order fetch.
