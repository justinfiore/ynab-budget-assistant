## Why

YNAB allows 200 requests per access token per rolling hour. Budget Assistant already shares some reads and batches Amazon login notices, but guarded enrichment still reads, writes and verifies individual transactions. The merged Sheetz workflow also fetches a second transaction list with a wider date range.

## What Changes

- Use the merged Sheetz implementation as the baseline. Measure every YNAB call before changing it, covering normal runs, dry runs, recovery, learning and interactive onboarding across Amazon, Walmart and Sheetz, including any reachable legacy path.
- Share equivalent reads, reduce duplicate freshness checks, and use bounded plan-level batch updates where the API preserves the existing operation's semantics. Retain narrower reads and individual writes where needed for correctness or when batching would cost more.
- Preserve approval, split reconciliation, retailer eligibility, durable intents, per-transaction confirmation and recovery. Stop safely on rate-limit exhaustion or an uncertain write; do not replay whole batches blindly.
- Measure total HTTP attempts and resulting YNAB state against deterministic post-Sheetz baseline fixtures. Do not count delta pagination or payload savings as request savings unless the number of calls actually falls.

## Capabilities

### New Capabilities

- `ynab-request-efficiency`: App-wide request accounting, shared reads, safe batch dispatch and rate-limit-aware deferral.

### Modified Capabilities

None. Retailer-facing behavior and write eligibility are unchanged.

## Impact

Touches YNAB transport, sync orchestration, retailer write/recovery paths and onboarding. No runtime changes in this proposal. The Sheetz merge prerequisite is satisfied by PR #21; Sheetz purchase-feed coverage remains a separate concern and does not block measuring or optimizing YNAB calls offline.
