# Retain qualified Amazon evidence independently

Use `amazon-orders==6.0.4` and `amazon-auth==1.1.5` with the existing requests payment transport. Order details, global payment pages and optional per-order ledgers provide different evidence; a later acquisition failure must not erase facts already qualified. Justin approved this resilience policy on December 26, including independent order/payment cooldowns and combining unexpired evidence from different runs. Playwright remains an optional guarded sign-in tool, not a payment collector.

## Production evidence and limits

The December 24 bootstrap failures returned no accepted payment rows. Their exact cause remains unexplained; a separate GET established an authentication requirement at that time. Do not reinterpret those attempts as successful first pages followed by later loss.

After the approved login and parser fixes, December 26 first-page runs returned 20 rows: 19 qualified Approved payments and one pending observation. One payment-backed YNAB categorization and memo replacement was verified. The subsequent history trial returned four global pages with 80 rows, 79 qualified and one pending, then failed at the first order-ledger bootstrap. The pre-resilience implementation retained observations but promoted no live payment events after that failure. This demonstrates a specific later-stage loss mechanism, not a measured authentication lifetime or reliability rate.

## Responsibility boundaries

The Python bridge owns bounded requests, per-response qualification, partial records and secret-safe stage diagnostics. The Groovy fetcher validates a coordinated result contract and subprocess bounds. `AmazonService` owns independent source gating and cooldown transitions. Cache classes retain scoped source facts, and enrichment/allocation own matching, accounting and write authority. No transport framework or alternate payment collector is introduced.

## Global pagination and best-effort ledgers

`history` retrieves global payment pages within the existing date, cursor, request and time limits. Per-order ledger verification is a subsequent best-effort stage, with qualified global-payment orders first. Stop at the positive whole-number `transaction_evidence.ledger_failure_limit` (default 5) refresh-required ledger failures per run; each failed order including its refresh counts once. The caller passes this setting as `--ledger-failure-limit`; both boundaries validate it. Successful ledgers neither consume nor reset this budget. Only the exact refresh-required error permits proceeding to another order before the limit; all other failures stop remaining ledgers. Existing page/time bounds and the single refresh remain enforced. Failures do not discard global events or other qualified records or create/extend payment cooldown. Failed and unattempted ledgers cannot be certified complete. Safe policy logs distinguish continuation, failure stops and budget exhaustion.

`first_page` retrieves only the global bootstrap, skipping global continuation, ledgers and payment-driven old-order detail backfill. Both modes feed the same qualified event representation and matching rules. Partial coverage remains explicit. Global terminal evidence or a validated inclusive date boundary establishes global coverage, not lifetime order completeness.

Authentication, CAPTCHA, rate limits and soft bounds stop further relevant requests. Earlier independently qualified records remain publishable in a complete validated result, including after an authentication stop. A failed response contributes no facts. Do not continue network activity to improve a partial result after an authentication/challenge/throttle signal. Credential-origin checks, TLS verification, sandboxing and no-unattended-challenge-solving rules remain unchanged.

## Qualification and health are separate

Successful payment recovery evidence is a recognized live parsed page with at least one qualified payment or an explicitly empty recognized result. HTTP 200 alone, unknown HTML, all-rejected rows and cache replay are not recovery. Pending observations cannot authorize matching. A page with malformed rows can retain separately qualified events without certifying complete coverage.

Order records qualify individually; later failures retain earlier usable order facts and confirmed cancellations without claiming traversal completion. Payment events retain order reference, date, signed cents, currency, mapped card identity and occurrence uncertainty. A source that is cooling down is not contacted, including through payment-driven detail backfill.

The bridge and caller must agree on source outcomes, retained evidence and failure metadata. Unsupported versions, malformed/truncated envelopes, arbitrary process failures, hard timeout and output overflow remain non-salvageable. Only an explicitly handled failure with a complete validated envelope can carry new partial evidence. Soft deadlines reserve serialization time. Empty success and failed empty results remain distinguishable.

## Independent cooldowns

Orders and Payments have independent persisted failure histories and gating. A payment cooldown does not suppress orders; an order cooldown does not suppress Payments. Global and per-order payment requests share the payment policy, not separate timers. The pre-existing payment cooldown must survive upgrade rather than being silently reset. Manual disable still pauses Amazon as a whole; unsafe state and lock contention fail closed at their protected boundary. Dry-run never mutates cooldown.

Successful live source evidence resets its own accumulated failure history. After successful global pages, a later named global transaction-load failure starts a fresh count-one payment cooldown. With no successful page, a named global failure increments the previous count. Ledger failures do not create or extend that cooldown. Cache replay, disabled/skipped retrieval and orders-only success cannot reset Payments. HTTP/authentication/challenge failures remain correctly classified rather than being mislabeled as the named refresh-required page.

## Independent cache records can jointly support matching

An unexpired qualified order from one run and qualified payment from another can establish the same order-backed allocation available to live first-page data. Retrieval timestamps need not match. Retained purchase scope, exact signed amount, mapped account, bank-date window, occurrence uniqueness and reconciled order costs must still agree. This does not certify a complete ledger or allow unknown amounts, unsupported gift/reward funding, pending payments or fabricated item allocations.

Cached ledger markers remain a stricter form of evidence tied to exact order/payment fingerprints and timestamps. They remain useful where independent order-backed qualification is unavailable; mixed captures never manufacture such a marker. A missing marker alone does not invalidate an otherwise qualified order-backed match.

Cancellation, expired purchase scope, conflicting order/card/amount facts, equal-occurrence ambiguity and competing observations still veto affected associations. Known cross-order competitors are checked against the bank transaction's ±14-day payment window. New evidence cannot silently erase an earlier contradiction. Category confidence cannot replace financial qualification. Fresh-parent checks, user-edit ownership, durable intent, one-to-one matching and refund-specific evidence remain enforced.

## Retention and raw replay

Orders cache v1 and parsed payments cache v2 retain facts with original source-date expiry and account/source scope. Repeated fetches do not renew dates; absence is not deletion. The private raw payment cache stores bounded JSON rows before semantic parsing for offline replay, with the same source-date retention. Unsafe/incompatible raw storage or optional write failures disable raw recording with one fixed warning and do not fail acquisition. Offline replay still requires a valid raw cache and does not prove live recovery.

Current ten-day retention is shorter than the default thirty-day bank lookback. Hourly accumulation can bridge outages only while necessary facts remain retained. Changing retention is an explicit configuration decision; this change does not silently extend it. No unbounded snapshots, credential storage or raw HTML/HAR logging are added.

## Diagnostics explain partial results and cooldown decisions

Report source/stage, HTTP status where available, fixed error classification, recognized layout, completed page/record counts, retained versus rejected facts and stop reason. Summarize whether matching can consume earlier evidence and whether ledger verification was skipped, failed or completed. Cooldown logs identify source, action (skip/reset/increment/unchanged), reason, count and expiry, including partial-success-then-failure transitions. Warnings must not disguise a partial result as full success.

Use allowlisted structures and bounded values, never arbitrary exception messages, bodies, queries, cursors, tokens, cookie values, account identifiers or purchase contents. Logs describe what was observed; a generic parser exception is not proof of expired authentication. Diagnostics add no probe requests.

## Verification and rollout

Synthetic offline tests cover source-independent cooldowns, successful-empty versus all-rejected pages, later global and ledger failures, authentication/throttling stops, partial order retention and malformed-process negative controls. Cache-to-enrichment tests fetch order and payment evidence in either sequence, restart, and categorize a delayed bank transaction while preserving conflict/expiry/user-edit controls.

Deploy the bridge and caller together under the updater lock only with deployment approval. Preserve existing credentials, cooldowns, journals, logging configuration and other-retailer behavior. No live trial, reset, sign-in or schedule change is implied by implementation. Keep the dependent OpenSpec changes unarchived until their required application order is deliberately completed. The deferred payment-replacement proposal remains inactive.
