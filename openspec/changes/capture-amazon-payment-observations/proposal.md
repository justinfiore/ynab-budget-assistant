# Preserve useful Amazon payment observations

Keep the existing `amazon-orders` requests/JSON payment fetcher, retain validated observations separately from complete payment evidence, and add diagnostics and an explicit first-page capture mode. This proposal contains no Playwright collector or transport selector. It requests review; it does not authorize implementation or deployment.

## Why

Current code can discard valid page observations when a later global or order-ledger request fails. We verified this loss mechanism, but no captured failing production run proves that its first page succeeded.

Requests returned 20 initial records on December 17; November 25 evidence shows four pages / 80 rows and three order histories. Neither establishes current reliability. Browser trials reached sign-in with zero payments. Our pinned library already supports JSON pagination; retaining it is the smaller testable change.

First-page observations may be useful with regular runs, but a recent slice does not prove complete history, unique occurrences or permission to change categories. Stage diagnostics must establish which request actually fails.

## What Changes

- Add secret-safe request-stage diagnostics to distinguish global bootstrap, global continuation, order-ledger bootstrap and order-ledger continuation. Report transport, method, status, recognized layout, row counts and bounded reason codes, never request bodies, cursors, tokens, order IDs or page contents.
- Replace the current bridge/caller payment result with one coordinated v3 contract separating authoritative events from partial payment observations, coverage and terminal health. Maintaining old v1/v2 callers or parallel protocol paths is not required. A later handled failure can retain earlier validated observations without reporting payment success or accepting arbitrary partial stdout.
- Add an explicit `first_page` capture mode alongside the current `history` mode. First-page mode intentionally omits continuation and order-ledger requests, retains the first recognized global result and declares partial coverage unless the source proves global exhaustion. It never claims complete order-ledger coverage.
- Retain bounded account-scoped observations in the payment cache, with source-date expiry, multiplicity, provenance and stop reason. Repeated snapshots are observations of possible occurrences, not additional charges. Absence from a page is not deletion evidence.
- Keep unqualified observations out of automatic payment association. Under Justin's December 25 approval, healthy intentional first-page captures also emit qualified Approved payment events for matching and event caching. They retain partial coverage and never create complete-ledger markers; all existing allocation, conflict and write guards remain.
- Keep `amazon-orders`/requests as the sole payment retrieval method. The deferred [replacement proposal](../replace-amazon-payment-retrieval/proposal.md) is considered only if instrumented requests trials fail to meet the agreed retrieval needs. It would replace payment retrieval entirely, not add an option or automatic fallback. Amazon order retrieval is outside that replacement's transport scope.
- Preserve active cooldown, manual disable, protected locks, dry-run rules and other-retailer isolation. A confirmed load failure still takes precedence over earlier rows. A deliberately bounded, otherwise healthy first-page capture may report endpoint recovery separately from historical completeness.

## Capabilities

### New Capabilities

- `amazon-payment-observations`: Validated partial captures, bounded requests continuation, first-page mode and explicit limits on financial authority.

### Modified Capabilities

- `amazon-order-fetching`: Negotiate partial observations independently from authoritative orders/payments and retain graceful fallback without trusting malformed process output.
- `amazon-retrieval-cache`: Retain observations without changing occurrence identity, source-date retention or complete-ledger qualification.
- `amazon-transaction-load-backoff`: Distinguish endpoint recovery from coverage and expose the failed stage while preserving detection, stop, schedule and safety gates.

### Dependency and application order

Build on the current checkout at `6b47ad9`, including guarded order-only categorization. The implemented changes `detect-amazon-transaction-load-failure` and `persist-amazon-retrieval-cache` remain unarchived. Their effective requirements, rather than today's older main specs alone, are the baseline for this proposal. Archive them in that order before applying this change's dependent deltas; do not archive or reimplement them during proposal work.

## Impact

- Python bridge and fixture tests: extraction/result boundaries, stage diagnostics and a coordinated v3 result. Reuse existing JSON/form continuation; do not import candidate packages or add a transport framework.
- `PythonAmazonOrderFetcher`, its retrieval-result model, `AmazonService`, `AmazonRetrievalCache`, `AmazonCacheRecords`, `AmazonCacheCodec` and payment-cache version handling: carry observations without laundering them into authoritative `paymentEvents`.
- `AmazonEnrichment` and `AmazonAllocation`: explicit regression coverage for the separate order-backed allocation path; `payments_complete=false` alone is not an adequate partial-data barrier.
- `Configuration`, `ConfigSchema`, `config.example.yml` and `AMAZON.md`: history/first-page capture selection, partial-data limits, protocol/cache upgrade and safe rollback. No browser configuration or new browser dependency is introduced.
- No changes to production source, installed distribution, credentials, cookies, journals, caches, cooldown, systemd or protected configuration are included in this proposal. No updater run, Amazon request, package adoption, commit, push or deployment is implied by approval of the document alone.

## Review decision

On December 26, Justin confirmed that first-page coverage is sufficient for now. Continue requests-based payment retrieval and leave the Playwright payment replacement deferred. This decision does not change the existing optional browser sign-in workflow.

Justin approved qualified first-page payment matching on December 25, accepting limited historical coverage while preserving row qualification and downstream financial guards. On December 26 he separately approved healthy live first-page retrieval clearing expired cooldown and resetting its failure count. Implementing the deferred replacement requires evidence that this approach fails the agreed retrieval needs and a new approval; a single failed request or a shared sign-in problem does not automatically select Playwright.

See [design.md](design.md) for contracts and rollout gates, [research.md](research.md) for all four source analyses, and [tasks.md](tasks.md) for implementation and verification work.
