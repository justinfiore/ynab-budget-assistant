# Preserve observations with one requests payment fetcher

Keep `amazon-orders==6.0.0` and its requests/JSON payment path. Add stage diagnostics, a coordinated v3 result, bounded observation retention and `first_page` capture. No Playwright collector, transport selector, browser profile or automatic fallback belongs to this change. The conditional [replacement design](../replace-amazon-payment-retrieval/design.md) is a separate proposal, inactive unless this approach fails its evidence gate and Justin approves a replacement.

## The loss mechanism is verified; the current failed stage is not

`payment_history()` POSTs initial global and `?transactionTag=<order>` histories. Form continuation repeats HTML POSTs; JSON continuation uses the pinned dependency's iris endpoint, token and cursor. Exact HTTP-200 refresh-required HTML without recognized form/JSON gets one repeat and then `TransactionLoadFailure`, exit 4. That exception originates in HTML loading, but retained production logs do not identify the global/order/page request that failed. JSON continuation can have other failures.

The function accumulates page events locally and returns them only after traversal. An exception before return loses those local events. The outer load-failure handler and `history_records()` also clear payment events on a failed payment outcome. Synthetic fixtures verify global-success/order-ledger-failure clearing. This proves a loss mechanism, not that it caused the current observed empty payment cache.

| Evidence | What it establishes | What it does not establish |
| --- | --- | --- |
| November 25 `.amp/in/payment-fixed-live-summary.json` and `payment-parser-attempt-summary.json` | Requests read four global pages / 80 rows and three one-page order histories; the requests/JSON path has worked | Current account/session health or current first-page success rate |
| December 17 `.amp/in/artifacts/amazon-bounded-comparison-20261217.json` | One isolated requests POST and one Chromium GET each returned 20 embedded initial-page records | A later request was attempted or failed; successful normalized full history or order coverage |
| December 24 headed-browser and sign-in trial artifacts linked in `research.md` | The browser reached sign-in, returned zero payments, and a filled password-form click produced no observed sign-in POST | Successful authentication, password rejection, browser superiority or cause of the production load failure |
| Current bridge source and synthetic failure fixtures | A later failure can discard earlier observations | That the first page succeeded in any particular failing production run |

No captured failing production attempt proves the sequence “first page succeeds, later page fails.” Requests-first is the smaller testable approach because this library already supports JSON continuation and has retrieved data before. No measured reliability estimate justifies calling it likely to fix the current failure. If the bootstrap itself fails, retaining earlier pages or selecting `first_page` cannot manufacture data.

## Keep the existing responsibility boundaries

`scripts/amazon_orders_bridge.py` owns order retrieval and payment orchestration. Capture validated page observations before later traversal can fail, without creating a generic transport framework. `PythonAmazonOrderFetcher` owns subprocess bounds and strict result decoding. `AmazonService` owns fetch gates and recovery. Existing cache classes own retention/replay. `AmazonEnrichment` and `AmazonAllocation` retain final matching and write guards. Add no second runner or journal.

## Select capture scope, not a second method

Add only `retailers.amazon.transaction_evidence.capture_mode`, accepting `history` or `first_page` and defaulting to `history`. Reject unknown values. Reuse the configured Python interpreter, bridge, persisted requests session, timeout and output limits. No transport or browser-profile setting is introduced.

History mode keeps current form and iris continuation, cursor checks, the 20-page per-history cap, 200-detail request budget and process bounds. Keep initial POST behavior until an authorized authenticated comparison demonstrates a reason to change it. This proposal does not replace the pinned library's JSON pagination.

First-page mode requests only the global payments bootstrap. It skips global continuation, order-ledger fan-out and payment-observation-driven old-order-detail backfill. Independently fetched orders remain available. It reports an intentional partial capture when continuation exists; explicit authenticated terminal data can establish global exhaustion but never an unrequested order's ledger completeness. A single page may miss activity after outages, transaction bursts, backdated entries or settlement changes.

## Use one coordinated v3 result

Upgrade the current bridge and caller together to one v3 envelope. Keep existing order/cancellation facts and separate order/payment outcomes. Do not maintain v1/v2 output negotiation, dual decoders or old caller support solely for compatibility; mismatched versions fail closed with an actionable diagnostic. Update preflight and fixtures with the same contract. This does not change the order model's sign convention or relax field validation.

| Field | Meaning |
| --- | --- |
| `payment_observations` | Bounded normalized rows from recognized successful responses; separate from authoritative `orders[].payment_events` |
| `payment_capture` | Requested scope, observed date bounds, page count, coverage, terminal stage, stop reason and health |

Payment outcomes are `success`, `partial`, `failed` or `not_requested`. Success requires qualified requested authoritative history. Partial means validated observations exist or an intentionally bounded recognized capture completed without full history qualification. A healthy intentional first-page result also carries qualified payment events; failed partial captures carry observations only. Failed means no qualified capture can be consumed. Explicit authenticated empty history differs from unknown HTML and from an empty-but-continuing first page.

Coverage is `unknown`, `partial`, `requested_range` or `exhausted`, with separate order-ledger qualification. Observed minimum/maximum dates describe rows, not proven boundaries. Only explicit terminal source evidence or a validated monotonic global traversal covering the inclusive requested range establishes coverage. One old row, repeated/missing cursor, timeout, no growth or a cap does not establish exhaustion. Stop reasons distinguish intentional first page, source terminal, date boundary, repeated cursor, page/time budget, schema failure, authentication and recognized load failure.

Health is `loaded`, `load_failed`, `auth_required`, `unavailable` or `not_requested`. `loaded` requires a recognized authenticated payments response and no later attempted request failing authentication, schema/loading or transport validation. An intentional first-page stop can be healthy while its coverage remains partial. An unexpected failure cannot be relabeled healthy because earlier rows existed.

Exit 0 may carry complete history or a deliberately partial capture. Named exit 4 may carry independently qualified orders and earlier validated observations, but reports `load_failed`, never authoritative payment success. Authentication exit 3 publishes no newly trusted result and preserves safe prior caches. Unsupported exits, killed processes, hard timeout/output overflow, truncated JSON and malformed envelopes invalidate all new stdout. A soft deadline must leave time to serialize a complete bounded envelope before the hard subprocess deadline. Partial stdout is not recoverable data.

“Retain what was seen” means validated bounded observations from recognized successful responses. It does not mean raw HTML, every malformed row, data from a failed response, or salvage after an untrusted process/protocol outcome.

## Preserve financial facts and occurrence uncertainty

Normalize all observed order references, completed date, signed integer cents, explicit currency, recognized status, payment method/last-four when available, source occurrence ID when actually present, parser version and capture provenance. Omit addresses, tokens and unneeded page/order text. Unknown dates/currency/status/identity stay unknown. Never default a missing amount to zero or infer a completed charge from an order total.

Preserve expense/refund signs. Pending, unsupported-currency, malformed and multi-order rows are not independently qualified events. Do not flatten `orderData` to its first member or assign a multi-order amount to every order. Retain safely representable limited observations and rejected-row counts, but downgrade coverage rather than dropping malformed rows while claiming completeness.

Use a stable source ID only when observed and validated. Otherwise preserve within-capture multiplicity and group matching order/date/amount/payment-identity facts as potentially repeated occurrences. Fingerprints, array positions and snapshot ordinals are not durable occurrence IDs. Overlapping captures must neither append the same row as a new charge nor collapse distinct equal charges into one trusted event. Conflicts and uncertain overlap remain ambiguous after reload. Keep existing `python:<method>:<last4>` account identities and source/account scoping; no browser scope is needed in this change.

## Keep observation storage separate and bounded

Extend the existing payment cache with a separately versioned observation representation, distinct from authoritative events and ledger markers. Keep source/account scope, bounded provenance and ambiguity under existing document limits. Merge overlapping groups conservatively rather than keeping an unbounded batch per hourly run. Uncertain reconciliation cannot mint a trusted occurrence.

Payments expire by completed date under existing retention, not capture time; orders retain original-date expiry. Missing, invalid or future payment dates are preview-only and not persisted. A failed response adds no rows. Qualified earlier observations can be retained after a handled failure, but partial captures cannot create, refresh or extend a complete-ledger marker. Absence does not delete unexpired observations or events. New contradictions invalidate affected coverage/associations instead of being ignored behind an older complete marker.

Old payment-cache readers need not understand the new representation. New code may reject the prior disposable payment format as unavailable rather than adding a legacy compatibility layer. Reject unsafe or unsupported files without silently overwriting them; an explicit operator-approved rebuild/removal or migration is a deployment action. Rollback has the same fail-closed boundary. Never rewrite the enrichment journal, credentials, order-cache or cooldown formats for protocol compatibility. Preserve locking, atomic writes, cache disable/disposal and dry-run immutability.

## Healthy first-page events may match without claiming complete history

Justin explicitly authorized first-page payment matching in the continuation thread on December 25. A healthy intentional first-page capture now emits qualified Approved rows through the same `paymentEvents` structure as history mode. The caller requires each complete event to agree with an unambiguous non-pending observation. The service caches and matches those events while retaining a partial outcome, false order-ledger completeness and false per-order `payments_complete`. Failed partial captures still supply observations only. This policy accepts unseen-history risk without inventing complete coverage.

Known competing observations must participate in rejection: competing equal-value candidates, contradictory card/status or multi-order evidence cannot disappear to make the order-only path look unique. Do not double-count a corroborating copy when equality is actually established; uncertain overlap blocks the affected association instead of inventing equality. Test this at the public enrichment boundary.

Qualified first-page events may use the existing order-backed allocation alternative only when its independent accounting requirements hold. Preserve exact amount, mapped account, date, uniqueness, gift/reward, fresh-parent, ownership and journal guards. Pending and ambiguous rows do not create matching events. First-page events create no complete-ledger cache markers. Healthy live first-page cooldown recovery was separately approved on December 26.

## Expose the failed stage without exposing account data

Record global/order-ledger bootstrap/continuation, method, status, recognized HTML/JSON layout, page count, validated/rejected row counts, health and stop reason. Count observations captured before failure so an actual failing attempt can distinguish bootstrap failure from later loss. Omit query strings, order/payment/account identifiers, cursors, tokens, bodies and purchase contents. Do not persist raw pages, HAR, screenshots or traces by default. Diagnostics add no probe requests.

## Review recovery separately from completeness

Preserve exact refresh-required detection and progressive backoff. A deliberately healthy live first-page capture clears expired cooldown and resets the failure count while still reporting partial coverage, under Justin's December 26 approval. A later attempted request's recognized load failure wins over earlier rows and extends backoff. Authentication, schema or transport failure cannot clear it. Cache replay, orders-only success and disabled payments cannot clear it.

Active cooldown, manual disable and unsafe state/locks remain stronger gates. No setting change bypasses them. Dry-run may preview allowed live/cached observations but cannot change caches, cooldown, journals, credentials or YNAB. Walmart and Sheetz remain independent.

## Measure requests before considering replacement

1. Implement diagnostics and the coordinated result contract with local synthetic fixtures. Preserve default requests/history behavior; remove obsolete protocol paths rather than maintaining old callers.
2. Add observation retention, first-page capture, cache replay/previews and financial barriers. Verify complete-history and guarded order-only behavior separately.
3. Obtain separate approval for a bounded instrumented requests trial after cooldown permits it. Capture recognized initial rows and their normalized quality first; attempt continuation/order histories only within the approved scope. Space acquisition attempts by at least 30 seconds and stop on authentication/challenge/load errors. Do not clear cooldown, refresh credentials or run the updater implicitly.
4. Report which stages actually succeeded/failed, usable rows, rejected rows, coverage, gaps and terminal outcomes across the agreed trial scope. One successful page is not proof of reliability; an initial failure is not a later-page failure. No production deployment, setting switch or service run follows without its own authorization.
5. If this approach meets the agreed recent-data needs, stop: do not implement a browser. If authorized instrumented trials still cannot retrieve usable initial data or cannot meet the agreed coverage needs, document the failure and ask Justin to activate the separate replacement proposal. A shared authentication problem must be identified, not assumed to be solved by changing methods.

The contingency replaces only payment acquisition with one proven method, proposed as Playwright; order retrieval may continue using `amazon-orders`. It adds no requests/browser switch, dual acquisition path, automatic fallback or legacy-payment compatibility. This proposal's approval does not activate that contingency.
