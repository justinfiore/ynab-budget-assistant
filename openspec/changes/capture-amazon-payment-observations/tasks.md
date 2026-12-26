# Requests-only implementation tasks

Justin authorized implementation on a branch, pushing commits, coordinated Nextcloud deployment and production first-page trials in the [implementation thread](https://ampcode.com/threads/T-01a2a98a-d705-720d-95f6-ca74e4aa8c5e) on December 24. Later December 26 approvals cover recovery, independent order/payment cooldowns, best-effort ledger verification and cross-run evidence qualification below. Earlier deployment/run/reset approvals do not authorize another deployment, credential refresh or the deferred payment replacement.

## 1. Expose stages and define one result contract

- [x] 1.1 Reconcile the effective backoff/cache specs and deployed guarded order-only behavior. Preserve requests/history retrieval, locks and accounting guards. Do not add a payment transport abstraction, browser dependency or runtime selector.
- [x] 1.2 Add secret-safe global/order-ledger bootstrap/continuation diagnostics: method, status, layout, page/validated/rejected counts, observations before failure and terminal health/reason. Fixture-test first-page failure separately from later-page and order-ledger failure. Omit queries, tokens, cursors, order/account identifiers and bodies.
- [x] 1.3 Establish the coordinated result envelope separating authoritative events from observations/coverage/health, with no legacy decoder. The resilience extension in task 5.1 updates the protocol and preflight together.

## 2. Capture validated observations before later failure

- [x] 2.1 Retain recognized page observations incrementally across handled continuation/schema/load failures. Exclude failed-response rows and reserve soft-deadline serialization time. Task 5.1 extends qualified-event/order retention to handled authentication stops; arbitrary process errors, malformed/truncated output, hard timeouts and overflow remain non-salvageable.
- [x] 2.2 Add only history/first-page capture configuration, defaulting to history. First-page mode must skip continuation, order-ledger fan-out and payment-observation-only detail backfill; unknown modes fail validation. No browser/profile configuration belongs here.
- [x] 2.3 Preserve existing JSON/form continuation and bounds. Cover explicit empty versus unknown HTML, alert text beside valid JSON, repeated/missing cursors, overlapping/reordered pages, inclusive cutoff and page/time budgets. Do not infer exhaustion from a cap or single old row.
- [x] 2.4 Cover asymmetric charge/refund values, pending/settled changes, all multi-order references, missing currency/date/identity, two equal refunds and malformed rows among valid ones. Preserve uncertainty instead of defaulting values or silently claiming complete coverage.

## 3. Retain safely and qualify matching authority

- [x] 3.1 Extend the versioned payment cache with bounded account-scoped observation groups, provenance, multiplicity and overlap/conflict uncertainty. Preserve source-date expiry, atomic locking, cache disable/disposal and dry-run immutability. No third journal or unbounded hourly snapshots.
- [x] 3.2 Test overlapping snapshots/restarts, indistinguishable equal occurrences, card/status conflicts, incompatible account scope, absent unexpired rows and exactly-at-retention expiry. Reobservation must not renew source dates or original order facts.
- [x] 3.3 Keep observation groups separate from authoritative events and ledger markers. Contradictions invalidate affected authority; corroborating copies do not manufacture duplicates; uncertain overlap stays ambiguous after serialization.
- [x] 3.4 Add read-only previews and conservative conflict rejection at the enrichment boundary. Unqualified observations cannot authorize writes; healthy intentional first-page events use the separately approved matching path in task 3.7. Complete-history and guarded order-only scenarios remain covered.
- [x] 3.5 Justin approved full failure-count reset after healthy live first-page retrieval on December 26. Clear the expired cooldown record, including for recognized empty captures; preserve active cooldown, dry-run, later-failure precedence, and cache/order-only exclusion. Regression tests verify the next failure starts at count one and a one-hour wait.
- [x] 3.6 Test unsupported prior/new cache versions failing closed without unsafe overwrite. Document any operator-approved disposable payment-cache rebuild/migration for deployment; do not add old-reader support or modify journals/credentials solely for compatibility.
- [x] 3.7 Implement Justin's December 25 approval for first-page matching: emit the history-mode event structure, retain partial coverage and false ledger completeness, cache qualified events, and test decoder-to-service-to-cache-to-matcher behavior with pending-event rejection. Preserve cooldown recovery policy and all downstream accounting/ownership guards.

Task 3.5 established first-page recovery under the December 26 approval. Task 5.2 extends this to independent source progress and explicitly distinguishes global failures after success from optional ledger failures. No disposable cache removal or migration is approved by this implementation.

## 4. Verify requests and decide whether replacement is needed

- [x] 4.1 Run documented build/unit/integration and bridge fixture suites without live credentials. Cover public enrichment outcomes and the order-backed branch, not just parsing. Strictly validate the proposal with dependency order accounted for.
- [x] 4.2 Document capture scope, partial-data limits, coordinated protocol/cache upgrade, rollback and approved recovery policy in example configuration and `AMAZON.md`. Make clear that no alternate payment fetcher is installed or selectable.
- [x] 4.3 Obtain explicit approval for a bounded instrumented requests trial after cooldown permits it. Hash protected state, space acquisition attempts at least 30 seconds apart and stop on authentication/challenge/load errors. No new request, credential refresh, cooldown reset or updater run is implied by this task list.
- [x] 4.4 Record bootstrap rows/quality before attempting continuation/order stages within the approved scope. Report the observed success/failure stages and coverage across the agreed trial scope; distinguish first-page failure, later loss and authentication problems. Do not infer reliability from one successful page or claim the historical cause from synthetic fixtures.
- [x] 4.5 Justin confirmed on December 26 that first-page coverage is sufficient to keep requests-based payment retrieval for now. Leave `replace-amazon-payment-retrieval` deferred; any future replacement requires separate approval. This decision does not approve task 3.5 or further deployment/configuration/service actions.

Tasks 4.3 and 4.4 cover the authorized trials below. After the later approved login and parser fixes, the December 26 manual first-page run retrieved 20 rows, qualified 19 payments, retained one pending observation and rejected zero rows. One payment-backed YNAB category/memo update was verified. This establishes successful first-page retrieval and matching, not full-history coverage or durable authentication. The earlier December 24 POST failure remains unexplained. No replacement is activated.

## 5. Accumulate qualified evidence across independent failures

- [x] 5.1 Retain individually qualified orders and payment events across later global, order-detail, ledger, authentication/challenge/rate-limit failures in a coordinated bounded envelope. Stop relevant requests, preserve failure classification and reject malformed/unrecognized process output.
- [x] 5.2 Persist and honor independent order/payment cooldowns. Preserve existing payment state. Reset from recognized live progress, start fresh count one after later named global load failure, and never create/extend payment cooldown for ledger failure. Verify independent source execution, skipped-source behavior, unsafe locks and dry-run immutability.
- [x] 5.3 Make ledger verification best-effort after global pagination; preserve qualified facts and truthful coverage. Prioritize qualified global-payment orders and stop at the configurable positive `ledger_failure_limit` (default 5), with successful ledgers neither consuming nor resetting the budget. Continue only on the named failure before that limit; stop on other failures. Validate default, custom boundary and invalid settings in configuration, caller and bridge tests.
- [x] 5.4 Permit independently captured unexpired order/payment evidence to use existing order-backed allocation without a same-run ledger marker. Public-boundary tests cover both acquisition sequences and delayed bank arrival, plus conflict, pending, duplicate, expiry and human-edit controls; the prior cache gate fails the positive regressions.
- [x] 5.5 Log source/stage/status/cause/retained progress and explicit cooldown skip/reset/increment/unchanged decisions without private response content. Update operational documentation and effective OpenSpec deltas, validate in a disposable dependency-composed tree, and run combined offline suites.

Offline verification covers 705 unit cases, 292 integration cases and 56 Python bridge tests. Nine synthetic bridge/caller cases cover approved, pending-only, recognized empty, rejected, later global load/auth/rate-limit failure, completed-ledger retention and later order authentication failure. The cross-run allocation regression fails the previous cache gate while its negative controls pass. OpenSpec validation composes dependencies only in a disposable tree; the real changes remain unarchived.

Justin subsequently approved deployment of these changes, increasing deployed cache retention to 30 days, and one manual run. Keep first-page mode, the enabled schedule, existing cooldown state and local logging policy unchanged. A separate history-mode trial or cooldown reset is not included in that approval.

## Production trial, December 24, 2026

The [Nextcloud deployment thread](https://ampcode.com/threads/T-01a22784-9aac-77e1-9c1a-0eb47c92f35a) ran deployed commit [29fbdb3](https://github.com/justinfiore/ynab-budget-assistant/commit/29fbdb3357f3910938427f7817455cc9a1b878de) in `first_page` mode. It backed up and reset the single shared transaction/payment cooldown under the existing locks, then ran one manual service invocation from 20:08:24 to 20:09:12 UTC.

- The service exited 0, which does not mean Amazon retrieval succeeded; the numeric bridge exit was not independently captured.
- Payment bootstrap reported `global_bootstrap`, POST, HTTP 200, `layout=html`, zero accepted pages, zero validated/rejected rows and zero observations. Health was `unavailable`, coverage `unknown`, reason `schema_failure`; both order and payment source outcomes were `failed`. No continuation or order-ledger stage was logged.
- Cached orders remained unchanged, no payment cache was created and no YNAB mutating requests were attempted. Protected-state changes were limited to the authorized cooldown deletion, ordinary Amazon response-cookie persistence and automatic Sheetz token renewal.
- The schema failure did not trigger named transaction-load backoff, so the cooldown remained absent at completion. No second manual reset or acquisition was performed. The existing hourly timer remained enabled.

This establishes an initial-bootstrap failure, not first-page success followed by later loss. `layout=html` is assigned before page parsing and does not prove a recognized payment page; HTTP 200 does not prove authentication. The broad `schema_failure` code and lack of retained raw responses or finer structural diagnostics cannot distinguish an unexpected layout, parser error or unrecognized authentication response. The next investigation needs secret-safe structural diagnostics. Detailed evidence remains private on the runner and in the deployment thread.

## Diagnostic trials, December 24, 2026

Justin authorized finer diagnostics, deployment, another controlled first-page trial and diagnostic-driven iteration within an additional $25 Amp budget. Commit [d1b611a](https://github.com/justinfiore/ynab-budget-assistant/commit/d1b611a1a127f64f5e115eacf80577c06c396418) added allowlisted parser/error codes, location classes and bounded selector counts without raw response or exception text.

- The 20:30:29–20:31:07 UTC production run failed at `global_bootstrap`, POST HTTP 200, `operation=parse_page`, `error=AmazonAuthError`, `location=other`. All payment/sign-in/challenge/alert selector counts were zero. There were no accepted pages, observations, continuation/order-ledger stages or YNAB mutating requests. Only ordinary Amazon response-cookie persistence changed protected runtime state; cooldown remained absent.
- At 20:34:22 UTC, one isolated GET using existing cookies returned HTTP 302 with a sign-in redirect target. Redirect following was disabled; no sign-in request, parser replay, credential refresh, updater call or state change occurred. This establishes a current payment authentication requirement, not the exact cause of the prior POST response or superiority of GET.
- Further live acquisition stopped at the authentication gate. A regression fix now recognizes sign-in routes throughout payment response redirect history, so a later HTTP-200 page cannot conceal that evidence. It preserves exit 3/no new stdout, cooldown and financial guards. Successful retrieval still requires an explicitly authorized session refresh and another controlled trial; neither a transport replacement nor a reset follows from these findings.

## Offline verification at the December 24 revision

- `.agents/scripts/build.sh --offline` and `.agents/scripts/run-tests.sh --offline` passed with Java 25 and the checked-in Gradle wrapper.
- The pinned `requirements-amazon-orders.txt` environment passed all 36 bridge fixture tests and package compatibility checks. Preflight reports schema 3 and amazon-orders 6.0.0 without constructing a session. Sign-in redirect regression fixtures fail on the preceding code while lookalike paths and query-string mentions remain negative controls.
- Nine generated real-parser v3 envelopes passed through the Groovy decoder: first-page, empty continuing first-page, complete history, later load failure, bootstrap load failure, malformed row, unsupported currency, missing cursor and authentication exit. The last accepts no new stdout.
- Public enrichment fixtures verify no writes from observations alone, conflict vetoes, and unchanged complete-payment and guarded order-only writes. Cache fixtures cover source-date expiry, restarts, uncertainty, conflicts, account scope, unsupported versions and dry-run preservation.

## Proposal validation

OpenSpec strict validation passed against a disposable copy: apply `detect-amazon-transaction-load-failure`, then `persist-amazon-retrieval-cache`, validate this change, apply its deltas in the copy, then validate the deferred replacement against that effective baseline. The real dependencies and this change remain unarchived. Document validation and synthetic fixtures do not establish live retrieval or authentication success, or prove the historical first-page-success/later-failure hypothesis.
