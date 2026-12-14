# Proposal

## Why

Credit-card transactions often reach YNAB several days after Amazon data was successfully fetched. Discarding that data when a later Amazon request fails or enters backoff prevents otherwise eligible memo updates and categorization of those newly arrived transactions.

## What Changes

- Persist retrieved Amazon orders and payment transactions in two separate owner-only cache files across process restarts. Expire each order from its order date and each payment from its transaction completed date, never from retrieval time. Repeated fetching must not keep old records alive or reinsert expired history.
- Add `retailers.amazon.cache.enabled`, defaulting true. When false, disable cache reads, updates and fallback and delete the two cache files on the next non-dry-run execution without disabling live Amazon fetching or its backoff. Dry-run never deletes files.
- Add one optional retention setting, `retailers.amazon.cache.retention_days`, defaulting to 10 positive whole days. **Assumption:** the user's “period” means one retention setting for both files, with record-level expiry, not two file-level timers. The existing configuration structure can express this without a second retention knob.
- Track orders and payment retrieval outcomes separately. Successfully fetched records take precedence over cached copies and update the corresponding cache when within source-date retention, even when the other part fails. Use unexpired cached records for failed parts. Failures, partial/unqualified responses and errors disguised as empty lists must not replace good cached records. Recent payments do not extend retention of older linked orders; successfully retrieved older details can still serve the current run without being persisted.
- During automatic fetch backoff, make no live Amazon requests and use both caches for enrichment. Retain the recognized transaction-load failure classification, one-refresh limit, progressive schedule, recovery rules and retailer isolation from the active backoff change. Generic order/payment failures get cache fallback but do not gain a new backoff classification.
- Preserve record identity, duplicate-event multiplicity, source provenance and completeness uncertainty. Cached data can support ordinary memo and category processing, but cannot bypass financial qualification, fresh YNAB reads, ownership checks or journal recovery. Cache absence or expiry means missing evidence, never invented facts.
- Keep the manual `retailers.amazon.enabled: false` pause stronger than cache fallback: no Amazon enrichment or fetching while disabled. Do not alter the protected Nextcloud configuration or the pause through 2026-12-15 13:40:14 UTC.

## Capabilities

### New Capabilities

- `amazon-retrieval-cache`: Configurable cache enablement, protected persistent order and payment caches, one retention setting, independent source-date expiry and per-part fallback for delayed YNAB arrivals.

### Modified Capabilities

- `amazon-order-fetching`: Separate trustworthy retrieval outcomes from empty data; preserve a successful part and use cached evidence for failed parts without treating arbitrary failed process output as trustworthy.
- `amazon-transaction-load-backoff` (**implemented but unarchived dependency**): Replace the whole-Amazon enrichment skip and discard of successful results with cache-assisted processing, including dry-run cached previews during cooldown, while retaining the live-fetch cooldown and normal live dry-run behavior outside cooldown.

### Dependency and application order

This proposal depends on `openspec/changes/detect-amazon-transaction-load-failure/`, implemented in `bc436b2fb0dd58bad4b54ae18a99a7517eb274c9` and merged to `origin/master` by PR #26 at `c0d2d0bd3c44209becd3b19e0981c9a13c48c868`. The change remains unarchived: `amazon-transaction-load-backoff` does **not** yet exist under `openspec/specs/`. Its merged spec is the dependency contract. This proposal intentionally supersedes its “Pause only Amazon during backoff”, “Resume only after a successful transactions load” and “Dry-run honors cooldown without changing it” requirements, plus its modified order-fetching failure requirement. Detection, schedule, persistence and observability otherwise remain in force, including protected serialization of retrieval and cooldown updates.

The dependency's implementation is already on master; do not reimplement it. Archive its completed change before archiving these dependent deltas. Build this proposal on the merged exit-code-4 failure result, `AmazonLoadCooldown` retrieval lock, and service/workflow gates, replacing their discard/enrichment-block behavior only as specified here. Do not archive this proposal against today's main specs as if the dependency were already archived.

## Impact

- `AmazonService`, `PythonAmazonOrderFetcher`, bridge result models, `scripts/amazon_orders_bridge.py` and workflow gates in `BudgetAssistant`: distinguish orders from payment outcomes, carry qualified successful parts, select cache fallback and permit cache-only enrichment during automatic backoff.
- Protected state beside `amazonJournalFile`, reusing `ProtectedJournal.atomic` and its owner-only safety pattern without adding cache records to enrichment intent or cooldown documents.
- `Configuration`, `ConfigSchema`, `config.example.yml`, and `AMAZON.md`: optional retention setting without a schema-version bump, privacy/expiry behavior, fallback limits and independent cache health diagnostics.
- Deterministic bridge, configuration, persistence and workflow fixtures only. This change remains proposal-only: no live Amazon login, fetching, protected config edits, application implementation, push or deployment. Proposal commits do not authorize implementation.
