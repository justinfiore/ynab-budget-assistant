# Preserve useful Amazon payment observations

Keep the existing `amazon-orders` requests/JSON payment fetcher, retain independently qualified order/payment facts across partial failures and hourly runs, and distinguish matching authority from complete ledger coverage. Justin approved implementation of independent source cooldowns and best-effort ledger verification on December 26. This change contains no Playwright payment collector or transport selector; deployment and live trials still require separate approval.

## Why

The December 26 history trial parsed 79 qualified payments and one pending row across four global pages, then failed at the first order ledger. The prior implementation retained observations but discarded new matching events. Earlier December 24 bootstrap failures had no accepted pages and remain a different, unexplained failure.

Requests returned 20 initial records on December 17; November 25 evidence shows four pages / 80 rows and three order histories. Neither establishes current reliability. Browser trials reached sign-in with zero payments. Our pinned library already supports JSON pagination; retaining it is the smaller testable change.

First-page observations may be useful with regular runs, but a recent slice does not prove complete history, unique occurrences or permission to change categories. Stage diagnostics must establish which request actually fails.

## What Changes

- Add secret-safe request-stage diagnostics to distinguish global bootstrap, global continuation, order-ledger bootstrap and order-ledger continuation. Report transport, method, status, recognized layout, row counts and bounded reason codes, never request bodies, cursors, tokens, order IDs or page contents.
- Coordinate bridge/caller source outcomes, qualified events, observations, coverage and terminal health. A later handled failure, including authentication or throttling, retains earlier independently qualified facts in a complete validated envelope. Arbitrary or malformed partial stdout remains untrusted; old protocol compatibility is not required.
- Add an explicit `first_page` capture mode alongside the current `history` mode. First-page mode intentionally omits continuation and order-ledger requests, retains the first recognized global result and declares partial coverage unless the source proves global exhaustion. It never claims complete order-ledger coverage.
- Retain bounded account-scoped observations in the payment cache, with source-date expiry, multiplicity, provenance and stop reason. Repeated snapshots are observations of possible occurrences, not additional charges. Absence from a page is not deletion evidence.
- Keep unqualified observations out of automatic payment association. Qualified Approved events from first-page, partial history or cache use the same matching rules. Independently qualified unexpired order/payment facts may reconcile an allocation across runs without certifying a complete ledger; exact financial, ambiguity and ownership guards remain.
- Keep `amazon-orders`/requests as the sole payment retrieval method. The deferred [replacement proposal](../replace-amazon-payment-retrieval/proposal.md) is considered only if instrumented requests trials fail to meet the agreed retrieval needs. It would replace payment retrieval entirely, not add an option or automatic fallback. Amazon order retrieval is outside that replacement's transport scope.
- Give orders and Payments independent cooldown/gating. Preserve existing payment cooldown state, protected locks, dry-run immutability and other-retailer isolation. Successful live qualified pages reset payment failure history; a later named global load failure starts fresh count one. Ledger verification prioritizes qualified global-payment orders and stops at the configurable refresh-required failure limit (default 5); successful ledgers neither consume nor reset this budget. Only the exact refresh-required failure permits continuation before the limit. Other failures stop remaining ledgers. Ledger failures never create/extend cooldown or discard earlier facts.

## Capabilities

### New Capabilities

- `amazon-payment-observations`: Validated partial captures, bounded requests continuation, first-page mode and explicit limits on financial authority.

### Modified Capabilities

- `amazon-order-fetching`: Negotiate partial observations independently from authoritative orders/payments and retain graceful fallback without trusting malformed process output.
- `amazon-retrieval-cache`: Retain observations without changing occurrence identity, source-date retention or complete-ledger qualification.
- `amazon-transaction-load-backoff`: Independent source recovery/gating, partial-success reset followed by count-one global failure, best-effort ledger exceptions and explicit diagnostic decisions.

### Dependency and application order

Build on the branch baseline `c37150f`, including guarded order-only categorization. The implemented changes `detect-amazon-transaction-load-failure` and `persist-amazon-retrieval-cache` remain unarchived. Their effective requirements, rather than today's older main specs alone, are the baseline. Archive them in that order before applying this change's dependent deltas; validation uses a disposable composed copy rather than archiving the real changes.

## Impact

- Python bridge and fixture tests: extraction/result boundaries, source progress and coordinated result validation. Reuse existing JSON/form continuation; do not import candidate packages or add a transport framework.
- `PythonAmazonOrderFetcher`, its retrieval-result model, `AmazonService`, `AmazonRetrievalCache`, `AmazonCacheRecords`, `AmazonCacheCodec` and payment-cache version handling: carry observations without laundering them into authoritative `paymentEvents`.
- `AmazonEnrichment` and `AmazonAllocation`: order-backed allocation from facts captured on different runs, with bank-window competitor rejection and public-boundary conflict/expiry/user-edit tests. `payments_complete=false` alone does not prohibit independently justified allocation.
- `Configuration`, `ConfigSchema`, `config.example.yml` and `AMAZON.md`: history/first-page capture selection, partial-data limits, protocol/cache upgrade and safe rollback. No browser configuration or new browser dependency is introduced.
- No changes to production source, installed distribution, credentials, cookies, journals, caches, cooldown, systemd or protected configuration are included in this proposal. No updater run, Amazon request, package adoption, commit, push or deployment is implied by approval of the document alone.

## Review decision

On December 26, Justin confirmed that first-page coverage is sufficient for now. Continue requests-based payment retrieval and leave the Playwright payment replacement deferred. This decision does not change the existing optional browser sign-in workflow.

Justin approved qualified first-page payment matching on December 25, accepting limited historical coverage while preserving row qualification and downstream financial guards. On December 26 he separately approved healthy live first-page retrieval clearing expired cooldown and resetting its failure count. Implementing the deferred replacement requires evidence that this approach fails the agreed retrieval needs and a new approval; a single failed request or a shared sign-in problem does not automatically select Playwright.

The subsequent December 26 resilience approval broadens qualified-event retention to interrupted history and auth/challenge/throttle stops, makes ledger verification best-effort, separates order/payment cooldowns, and permits the existing order-backed financial rule across unexpired captures from different runs. It does not approve guessed item allocation, pending matching, ignoring contradictions, extending retention or a production deployment.

See [design.md](design.md) for contracts and rollout gates, [research.md](research.md) for all four source analyses, and [tasks.md](tasks.md) for implementation and verification work.
