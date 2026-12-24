# One payment collector after an evidence-gated replacement

Replace payment acquisition, do not add a backend option. This design is inactive unless the [requests-first evaluation](../capture-amazon-payment-observations/design.md) fails the agreed needs and Justin activates the contingency. It contains no deployed change and makes no browser reliability claim.

## Complete the primary evaluation first

Record the requests bootstrap/continuation/order-ledger outcomes, usable/rejected rows, coverage and remaining gaps from the authorized trial scope. If retained recent observations satisfy the agreed needs, stop and do not build a browser. If failures are authentication-related, identify that limitation before assuming a new collector resolves it. Do not use one historical failure or a page-cap warning alone as proof that requests is unsuitable.

Only after requests inadequacy is demonstrated and activation approved should a bounded replacement trial start. A successful first page is necessary but not sufficient: prove the required capture scope, sign/currency/status/order references, terminal semantics and session behavior. Agree on the trial scope rather than inventing a reliability percentage from one attempt. If Playwright cannot satisfy the gate, report the result and review another single replacement; do not keep both implementations as options.

## Replace payment acquisition while leaving orders alone

The bridge may continue retrieving orders with `amazon-orders`. Move all payment bootstrap, continuation and order-ledger acquisition to one small standard-Playwright collector. Reuse the primary proposal's normalized result and cache/enrichment boundary. Add no generic transport registry, requests/browser configuration toggle, automatic fallback or dual payment protocol. Remove dead requests payment paths and tests once the replacement is ready for the authorized cutover; backward compatibility with that acquisition method is not required.

The existing optional browser-login tool is not a second payment collector and need not be removed just because it also uses Playwright. Scope cleanup to code that exists solely for the replaced payment method. Account mappings such as `python:<method>:<last4>` are identity labels, not instructions to retain a requests payment backend; do not rewrite journal associations merely to rename them.

## Establish authenticated access in an isolated profile

Use an explicitly approved owner-only dedicated account-bound browser profile. Do not overwrite the orders/requests cookie jar or copy browser state back automatically. Human sign-in may use secure credential/MFA entry or direct operator interaction, never transcript secrets. Unattended collection never submits passwords, repeats rejected sign-in or solves a challenge.

Require recognized payments data or an explicitly authenticated empty ledger, no sign-in/challenge controls and confirmed intended account binding. HTTP 200, nonexpired cookies, a generic header or a title does not prove access. The December 24 sign-in DOM and no-observed-POST password click establish no authentication success or password rejection. Stop and report unknown access rather than calling the browser ready.

Use native Chromium identity with JavaScript, service workers, images, styles and fonts enabled, a normal desktop viewport and coherent locale/timezone. Record version and structural outcomes without claiming detection evasion. No stealth package, stale spoofed user agent, extension framework or challenge bypass is required or proposed. Headed/headless behavior must be measured before choosing unattended settings.

## Observe actual transaction data and honest continuation

Prefer recognized embedded transaction JSON or bounded actual transaction-response JSON. Telemetry is not payment data. Use ordinary page controls for continuation, observing their responses. Use a same-origin page-generated request only if authorized evidence establishes its actual contract; do not guess token variants or move tokens between sessions.

For fixture-backed DOM-only layouts, independently implement APX or transaction-link row parsing. Harvest rows before virtualization removes them, preserve simultaneously visible multiplicity and all order references, and require changed page/cursor state after Next. Do not choose the parser yielding the largest count or infer financial facts from broad page text. Conflicting representations downgrade qualification.

An explicit terminal signal or validated monotonic traversal over the inclusive requested range establishes global coverage. Missing controls, stalled growth, unchanged row count, one old row and caps do not establish exhaustion. Order ledgers require their own terminal evidence. DOM-only collection without trustworthy terminal semantics stays partial. The primary proposal's rules for exact cents, currency/status, duplicate identity, partial observations and authority remain unchanged.

## Keep resource and state limits intact

Use one browser/context under existing retrieval locks and process deadlines. Standard sandboxing must work on the target runtime; temporary investigation display/outer-sandbox tooling is not a production design. Bound responses, rows, pages and descendants; close them on completion, timeout or interruption. Persist only protected profile state and permitted normalized cache facts, not routine raw responses, HAR, screenshots or traces.

Acquisition actions in operator trials remain at least 30 seconds apart, including navigation, submission, refresh and intentional pagination/scroll advances. Resources generated by one page load are not separate attempts. Stop on authentication/challenge/load-error responses. Active cooldown still forbids live acquisition; no configuration or acquisition-method change clears it.

Dry-run uses a disposable copy of an approved profile without sign-in or persistent-state writes. A missing runtime, unsafe profile or unavailable sandbox is an actionable unavailable outcome, never a silent browser-test pass or reason to disable security. Wrong profile/account scope invalidates observation reuse; changing accounts in the same profile requires an explicit disposable-cache rebind/reset decision. Never rewrite enrichment journal history.

## Require proof before a single-method cutover

Validate real browser behavior against local fixture servers: resource hydration, JSON continuation, delayed Next, no change after Next, virtualized duplicates, explicit terminal/empty pages, sign-in, interruption and dry-run state. Reuse public enrichment tests to prove complete and partial paths retain their separate authority. No live credentials are required in CI.

After separate trial approval, compare actual usable data and stages rather than status codes alone, and hash protected state. If authenticated access or required coverage cannot be established, do not deploy the replacement. If approved for deployment, ship one payment method and remove the obsolete payment-only requests path. Rollback may restore the prior release, but is not a permanent selectable fallback. Deployment, session setup, cache changes and service runs remain individually authorized actions.
