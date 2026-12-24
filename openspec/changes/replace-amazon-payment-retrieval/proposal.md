# Replace Amazon payment retrieval only if requests is inadequate

This is a deferred contingency, not an optional collector in the requests proposal. Consider replacing the entire payment-fetching path with standard Playwright only if `capture-amazon-payment-observations` fails its agreed retrieval needs in authorized instrumented trials and Justin approves proceeding. If requests works, do not implement this change.

## Why

Justin wants one reliable payment retrieval method, not two maintained methods or automatic requests/browser fallback. Current evidence establishes neither current requests reliability nor authenticated browser payment access. An isolated headed browser reached sign-in with zero payments; that is a blocker for a browser replacement, not evidence of an upgrade.

The primary proposal first tests the existing `amazon-orders`/requests path with stage diagnostics, retained observations and first-page capture. See its [evidence and decision gate](../capture-amazon-payment-observations/design.md). A single failed request, an unsolved shared sign-in problem or the existence of browser scraping projects does not establish that replacing requests will help.

## What Changes

- Require a reviewed primary-trial result showing requests cannot retrieve usable recent data or meet the agreed coverage needs. Obtain separate activation approval; the spec's presence does not activate work or allow new account requests.
- Prove actual authenticated payment access with a bounded, separately authorized standard-Playwright trial before committing to a production browser implementation. If this fails, stop and revise the replacement choice; do not ship an unproven optional backend.
- Replace all requests/amazon-orders payment acquisition, including global history and order-ledger requests, with one browser-owned payment collector. Remove obsolete requests payment retrieval and transport-selection/fallback code and tests. No backward compatibility for the replaced payment implementation is required. `amazon-orders` may remain for Amazon orders; this is a payment-only replacement.
- Reuse the primary proposal's result, observation, coverage, cache and financial-authority contracts. Browser rendering cannot turn partial rows into new financial write authority.
- Use a small collector with ordinary Chromium resources/JavaScript, native identity and a protected account-bound profile. Require recognized payments data, bounded cleanup and local fixture coverage. Do not adopt a candidate framework, stealth package or unlicensed source.
- Preserve active cooldown, manual disable, protected state, dry-run, other retailers and the guarded order-only enrichment path. No browser attempt after a failed requests attempt in the same run; after cutover there is no requests payment method to fall back to.

## Capabilities

### New Capabilities

- `amazon-payment-replacement`: Conditional activation, proven authenticated browser access, bounded collection and single-method cutover.

### Modified Capabilities

- `amazon-payment-observations`: Replace its requests-only acquisition contract with browser-only payment acquisition while retaining history/first-page capture and all financial-evidence limits.

### Dependency and application order

This change depends on implementing and evaluating `capture-amazon-payment-observations` after its backoff/cache dependencies. It remains deferred unless that approach fails the agreed needs. Apply its deltas only after the primary change, including its effective observation requirements, is available. Do not archive or implement any dependency during proposal work. If another replacement technology proves preferable, revise and review this proposal before implementing it instead of adding a runtime choice.

## Impact

Payment acquisition in the Python bridge, pinned browser runtime/setup, protected browser profile, fixture tests, payment-source scoping and documentation would change. Orders may keep their existing library and session path. Enrichment journals, YNAB matching guards and partial-observation authority do not change. Any cache rebind/reset, credential setup, deployment, configuration change or service run needs its own approval; no such action is part of this proposal revision.

## Review decision

Keep this contingency deferred. If the requests-first implementation meets the agreed needs, close it without implementation. If requests fails, review the failure evidence and approve a replacement investigation before proceeding; require authenticated browser success before choosing Playwright for production.
