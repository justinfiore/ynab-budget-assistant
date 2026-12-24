# Requests-only implementation tasks

Justin authorized implementation on a branch, pushing commits, coordinated Nextcloud deployment and production first-page trials in thread T-01a2a98a-d705-720d-95f6-ca74e4aa8c5e on December 24. That authorization includes enabling `first_page`, but does not approve task 3.5, cooldown bypass/reset, credential refresh or the separate payment-replacement proposal. Live trials must wait for cooldown expiry.

## 1. Expose stages and define one result contract

- [x] 1.1 Reconcile the effective backoff/cache specs and deployed guarded order-only behavior. Preserve requests/history retrieval, locks and accounting guards. Do not add a payment transport abstraction, browser dependency or runtime selector.
- [x] 1.2 Add secret-safe global/order-ledger bootstrap/continuation diagnostics: method, status, layout, page/validated/rejected counts, observations before failure and terminal health/reason. Fixture-test first-page failure separately from later-page and order-ledger failure. Omit queries, tokens, cursors, order/account identifiers and bodies.
- [x] 1.3 Upgrade bridge, preflight and caller together to one v3 envelope, separating authoritative events from observations/coverage/health. Remove obsolete v1/v2 negotiation and decoder paths; backward-compatible callers are not required. Reject mismatched versions and contradictory exit/outcome combinations.

## 2. Capture validated observations before later failure

- [x] 2.1 Retain recognized page observations incrementally across handled continuation/schema/load failures. Exclude rows from failed responses. Keep authentication exits, arbitrary process errors, malformed/truncated output, hard timeouts and overflow non-salvageable. Reserve soft-deadline serialization time.
- [x] 2.2 Add only history/first-page capture configuration, defaulting to history. First-page mode must skip continuation, order-ledger fan-out and payment-observation-only detail backfill; unknown modes fail validation. No browser/profile configuration belongs here.
- [x] 2.3 Preserve existing JSON/form continuation and bounds. Cover explicit empty versus unknown HTML, alert text beside valid JSON, repeated/missing cursors, overlapping/reordered pages, inclusive cutoff and page/time budgets. Do not infer exhaustion from a cap or single old row.
- [x] 2.4 Cover asymmetric charge/refund values, pending/settled changes, all multi-order references, missing currency/date/identity, two equal refunds and malformed rows among valid ones. Preserve uncertainty instead of defaulting values or silently claiming complete coverage.

## 3. Retain safely without granting financial authority

- [x] 3.1 Extend the versioned payment cache with bounded account-scoped observation groups, provenance, multiplicity and overlap/conflict uncertainty. Preserve source-date expiry, atomic locking, cache disable/disposal and dry-run immutability. No third journal or unbounded hourly snapshots.
- [x] 3.2 Test overlapping snapshots/restarts, indistinguishable equal occurrences, card/status conflicts, incompatible account scope, absent unexpired rows and exactly-at-retention expiry. Reobservation must not renew source dates or original order facts.
- [x] 3.3 Keep observation groups separate from authoritative events and ledger markers. Contradictions invalidate affected authority; corroborating copies do not manufacture duplicates; uncertain overlap stays ambiguous after serialization.
- [x] 3.4 Add read-only previews and conservative conflict rejection at the enrichment boundary. Prove partial-only rows cannot create memo associations, clear categories, allocate refunds, create splits or enter the order-backed bypass. Separately prove complete-history and guarded order-only scenarios still work.
- [ ] 3.5 Implement the healthy-first-page expired-cooldown recovery rule only if explicitly approved. Test later failure overriding earlier rows, generic/auth/schema failures not clearing cooldown, cache/order-only success not implying recovery and active cooldown making zero live requests.
- [x] 3.6 Test unsupported prior/new cache versions failing closed without unsafe overwrite. Document any operator-approved disposable payment-cache rebuild/migration for deployment; do not add old-reader support or modify journals/credentials solely for compatibility.

Task 3.5 remains unimplemented pending explicit approval. Its safety controls are tested: first-page selection makes zero calls during active cooldown; healthy partial capture, schema/transport/auth failures and cache replay do not clear expired state; a named later load failure extends it. No disposable cache removal or migration is approved or performed by this implementation.

## 4. Verify requests and decide whether replacement is needed

- [x] 4.1 Run documented build/unit/integration and bridge fixture suites without live credentials. Cover public enrichment outcomes and the order-backed branch, not just parsing. Strictly validate the proposal with dependency order accounted for.
- [x] 4.2 Document capture scope, partial-data limits, coordinated protocol/cache upgrade, rollback and the pending recovery decision in example configuration and `AMAZON.md`. Make clear that no alternate payment fetcher is installed or selectable.
- [ ] 4.3 Obtain explicit approval for a bounded instrumented requests trial after cooldown permits it. Hash protected state, space acquisition attempts at least 30 seconds apart and stop on authentication/challenge/load errors. No new request, credential refresh, cooldown reset or updater run is implied by this task list.
- [ ] 4.4 Record bootstrap rows/quality before attempting continuation/order stages within the approved scope. Report the observed success/failure stages and coverage across the agreed trial scope; distinguish first-page failure, later loss and authentication problems. Do not infer reliability from one successful page or claim the historical cause from synthetic fixtures.
- [ ] 4.5 Review whether retained recent observations meet Justin's agreed needs. If requests succeeds, leave `replace-amazon-payment-retrieval` deferred. If it fails, present the evidence and obtain separate activation approval for a replacement, not an optional fallback. Deployment/configuration/service actions require their own authorization.

Task 4.3 has user authorization; protected-state comparisons and acquisition spacing await a permitted live trial. The deployment thread reported active cooldown through December 25, 2026 at 05:17:43 UTC. No production request or reliability claim is part of the offline verification below.

## Offline verification

- `.agents/scripts/build.sh --offline` and `.agents/scripts/run-tests.sh --offline` passed with Java 25 and the checked-in Gradle wrapper.
- The pinned `requirements-amazon-orders.txt` environment passed all 34 bridge fixture tests and package compatibility checks. Preflight reports schema 3 and amazon-orders 6.0.0 without constructing a session.
- Nine generated real-parser v3 envelopes passed through the Groovy decoder: first-page, empty continuing first-page, complete history, later load failure, bootstrap load failure, malformed row, unsupported currency, missing cursor and authentication exit. The last accepts no new stdout.
- Public enrichment fixtures verify no writes from observations alone, conflict vetoes, and unchanged complete-payment and guarded order-only writes. Cache fixtures cover source-date expiry, restarts, uncertainty, conflicts, account scope, unsupported versions and dry-run preservation.

## Proposal validation

OpenSpec strict validation passed against a disposable copy: apply `detect-amazon-transaction-load-failure`, then `persist-amazon-retrieval-cache`, validate this change, apply its deltas in the copy, then validate the deferred replacement against that effective baseline. The real dependencies and this change remain unarchived. Document validation and synthetic fixtures do not establish live retrieval or authentication success, or prove the historical first-page-success/later-failure hypothesis.
