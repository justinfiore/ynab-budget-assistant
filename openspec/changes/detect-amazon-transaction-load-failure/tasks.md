# Tasks

## 1. Name the load failure in the bridge

- [x] 1.1 Add a transaction-load failure result to `scripts/amazon_orders_bridge.py` for an HTTP 200 transaction-history response whose normalized alert is "Oops. Something went wrong." / "We encountered an error. Please refresh your page." and that contains neither a transaction form nor transaction JSON. Verify with a fixture test that this page is not a successful empty ledger and is not exit code 3.
- [x] 1.2 Keep the existing single refresh, including repeated pagination input, and return the dedicated failure when the repeat matches the same page on either the recent ledger or an order-specific ledger. Verify the current recovering-page fixture still completes, and a double error-page fixture exits with the new code after exactly two requests.
- [x] 1.3 Do not add a Wallet request. Verify the bridge tests still make only the transaction-history requests `payment_history` already posts, and no test or implementation introduces a guessed Wallet URL.

## 2. Persist the cooldown

- [x] 2.1 Add an owner-only sidecar beside the configured Amazon journal, written with the existing atomic protected write, holding version, failure class, consecutive count, start and UTC expiry. Verify a missing file means no backoff, and a symlink, oversized, world-readable, or unknown-version file skips Amazon without changing the enrichment journal.
- [x] 2.2 Add optional `retailers.amazon.transaction_load_backoff.max_hours`, defaulting to 48 when omitted, and reject zero, negative, and non-integer values without printing credentials. Verify schema version stays 2 and a missing key loads as 48.
- [x] 2.3 Implement the doubling schedule from consecutive confirmed failures, capped at the configured `max_hours`, compared as UTC instants at process start. Verify a fixture clock yields 1, 2, 4, 8, 16, 32, then 48 hours at the default cap, and a configured cap of 3 hours stops at 3.

## 3. Gate Amazon without stopping other retailers

- [x] 3.1 When Amazon is enabled and the sidecar expiry is in the future, skip Amazon login, order fetching, transaction evidence, refund-email retrieval, CSV loading, enrichment and login notices, and log the failure class and expiry. Verify a workflow fixture still runs enabled Walmart and Sheetz and makes no Amazon call.
- [x] 3.2 Map the bridge's new exit code in `PythonAmazonOrderFetcher` so a confirmed load failure records the sidecar and does not continue Amazon matching in that run. Verify exit 3 still sets login-required and does not write the sidecar, and a generic non-zero exit still returns no orders without starting backoff.
- [x] 3.3 Leave `retailers.amazon.enabled: false` as the manual pause. Verify a disabled Amazon config does not clear an existing sidecar and does not re-enable Amazon.

## 4. Resume the normal fetch

- [x] 4.1 On the first enabled run at or after expiry, run the existing Amazon fetch once and do not send a separate transactions probe. A successful schema-v1 envelope from a fetch that passed `--transaction-evidence` clears the sidecar and allows that run to enrich, including a qualified empty ledger. The same load failure extends the schedule and discards that run's Amazon results. Verify all three fixture outcomes and that the bridge is invoked once.
- [x] 4.2 A successful orders-only fetch, with transaction evidence disabled, does not clear the sidecar. Verify the cooldown expiry is unchanged after that envelope.
- [x] 4.3 During an active cooldown, dry-run skips Amazon contact and transaction previews and logs the skip and expiry. With no active cooldown, including after expiry, it fetches and previews normally. Verify that dry-run never creates, extends, or clears the sidecar on success or transaction-load failure, and that existing sidecar bytes remain unchanged.

## 5. Document the operator-visible pause

- [x] 5.1 Document in `AMAZON.md` and `config.example.yml` that a transaction-load cooldown is automatic, separate from `enabled: false`, survives hourly restarts, defaults to a 48-hour cap, and is cleared only when a normal fetch that requested transaction history succeeds. Verify the docs name `max_hours`, the schedule, the sidecar, and the manual cooldown boundary, and do not instruct a live Amazon request from the test suite.

## Workflow follow-up

- Archive the change only after implementation is applied and the fixture tests above pass.
- Do not clear the Nextcloud `retailers.amazon.enabled: false` cooldown that runs through 2026-12-15 13:40:14 UTC as part of applying this change.
