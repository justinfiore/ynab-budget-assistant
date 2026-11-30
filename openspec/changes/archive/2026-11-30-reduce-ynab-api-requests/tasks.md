## 1. Establish the post-Sheetz baseline

- [x] 1.1 Capture offline counts by endpoint and workflow against the merged post-Sheetz implementation; use the current inventory in `design.md` and check it for drift.
- [x] 1.2 Verify collection PATCH response status, per-ID confirmation, supported mutation shapes and safe chunk bounds; verify collection/delta freshness and field coverage. Keep unsupported cases on guarded individual requests.
  - Disposable-plan checks verified explicit null and new split creation separately and together in a two-row PATCH. Eligible Amazon operations now use the existing bounded batch path; larger mixed chunks were not tested live. See [verification.md](verification.md). No delta substituted for freshness checks.

## 2. Reduce requests without changing retailer behavior

- [x] 2.1 Consolidate accounting and transport; share plan metadata and transaction snapshots where equivalent. Preserve the wider Sheetz competition window, original write targets, post-write freshness, onboarding revalidation and recovery checks.
- [x] 2.2 Dispatch verified write shapes in bounded chunks with per-transaction durable intent and confirmation. Cover all retailer paths and existing memo batches; reconcile uncertain outcomes before retry.
- [x] 2.3 Defer safely on known quota constraints or 429 and identify unfinished work without logging sensitive data.

## 3. Verify and document

- [x] 3.1 Compare complete before/after HTTP counts and resulting states using post-Sheetz baseline fixtures for all retailers, dry runs, no-op, onboarding, Sheetz lookback-edge competitors and incomplete feeds, approval races, explicit null, splits, partial responses, lost responses and 429 recovery. See [verification.md](verification.md).
- [x] 3.2 Document reductions and retained individual requests with their reasons. Run the repository's unit and integration suites.
