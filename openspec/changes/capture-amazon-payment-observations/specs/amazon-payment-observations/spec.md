# Spec Delta

## Purpose

Preserve validated Amazon payment observations across bounded or interrupted retrieval while keeping capture scope, endpoint health, historical coverage and financial write authority separate.

## ADDED Requirements

### Requirement: Explicit capture selection with one payment method
The importer SHALL use the existing amazon-orders requests/JSON payment method with history traversal by default and optional first-page capture. It SHALL NOT add a browser collector, transport selector or automatic alternate-method retry in this change. Capture selection SHALL NOT bypass cooldown, manual disable, source opt-ins or protected locks.

#### Scenario: Existing configuration is unchanged
- **WHEN** capture mode is omitted
- **THEN** the existing requests/history path remains selected and no browser runtime is required or imported

#### Scenario: First-page capture is selected
- **WHEN** enabled payment evidence selects first-page mode and live retrieval is permitted
- **THEN** it captures only the recognized global bootstrap, skips continuation and order-ledger fan-out, and reports coverage separately from endpoint health

#### Scenario: Capture mode changes during active cooldown
- **WHEN** the operator selects first-page capture while cooldown is active
- **THEN** the importer makes no live request for the cooling-down source and does not clear or bypass its cooldown; independently permitted order retrieval may continue

#### Scenario: Requests does not meet retrieval needs
- **WHEN** instrumented authorized trials show that requests cannot retrieve usable recent observations or meet agreed coverage needs
- **THEN** the run reports that result without switching methods, and implementation of a replacement requires separate activation of the deferred replacement proposal

### Requirement: Qualified observations preserve uncertainty
The collector SHALL normalize bounded recognized rows into observations with signed integer cents, available currency/date/status/payment identity, all order references and source provenance. Unknown or malformed fields SHALL remain unknown, and partial parsing SHALL NOT establish complete coverage. A source ID SHALL be used only when actually observed and validated; fingerprints and ordinals SHALL NOT be treated as unique occurrence proof.

#### Scenario: JSON contains several order references
- **WHEN** a transaction contains more than one order reference
- **THEN** the observation preserves all references and does not assign the full amount solely to the first order or to each order

#### Scenario: Equal refunds or changed status are observed
- **WHEN** two rows have equal order/date/amount/card facts or a later capture changes pending to settled
- **THEN** multiplicity and identity uncertainty remain explicit rather than silently collapsing occurrences or minting an additional trusted payment

#### Scenario: A recognized page includes malformed rows
- **WHEN** some rows parse and others lack required financial facts
- **THEN** bounded safe observations may remain available, rejected-row counts are recorded, and the retrieval does not certify a complete ledger by omitting the malformed rows

#### Scenario: An HTML ledger contains a refund and a purchase
- **WHEN** otherwise qualified rows use exact `Refund: Order #<id>` and `Order #<id>` link labels with matching status blocks and order-reference URLs
- **THEN** the parser retains both signed events, requires a positive USD amount for the labelled refund, rejects unknown label variants and mismatched references, and keeps explicitly Pending rows non-authoritative

### Requirement: Coverage requires positive source evidence
The collector SHALL report requested scope, observed date bounds, page count, terminal stage, stop reason and coverage independently of event qualification. Global coverage SHALL NOT establish lifetime order-ledger completeness. Only recognized terminal evidence or a validated traversal covering the inclusive requested range SHALL establish coverage. Caps, stalls, missing selectors and isolated old rows SHALL remain partial or unknown.

#### Scenario: Pagination stops unexpectedly
- **WHEN** a cursor repeats, continuation fails or a soft budget ends
- **THEN** earlier qualified observations can remain available with a specific stop reason, but neither exhaustion nor complete order coverage is inferred

#### Scenario: JSON exposes further history
- **WHEN** bootstrap JSON contains usable rows and continuation state
- **THEN** history mode preserves the existing JSON-cursor capability, while first-page mode records intentional partial coverage without sending continuation

#### Scenario: Empty page versus unknown page
- **WHEN** a response is either a recognized authenticated empty terminal history or unrecognized HTML with no rows
- **THEN** only the former qualifies as successful empty history, and the latter cannot clear health failure or prove no activity

### Requirement: Qualified partial events preserve coverage limits
Qualified Approved payments SHALL use the same event representation in both modes, including after later handled failures. Partial observations and complete-ledger markers SHALL remain distinct. Partial outcomes SHALL NOT imply complete ledgers. Pending, ambiguous and failed-response data SHALL NOT authorize matching. Existing financial and ownership guards SHALL remain; absence SHALL NOT count as proof.

#### Scenario: A healthy first page has a qualified charge
- **WHEN** an intentional first-page capture contains an unambiguous Approved charge with valid amount, currency, date, card and order reference
- **THEN** it enters the same matching-event path as history mode, without continuation requests or a complete-ledger claim

#### Scenario: A first-page event lacks allocation evidence
- **WHEN** a qualified first-page event matches a bank transaction but required order or refund accounting facts are missing
- **THEN** existing allocation guards prevent unsupported categorization or splits even though the event can establish an association

#### Scenario: A first-page event is pending or uncorroborated
- **WHEN** an event claims qualification without an agreeing unambiguous non-pending observation
- **THEN** the caller rejects the envelope rather than trusting the claimed event

#### Scenario: An independently qualified order-only match exists
- **WHEN** current guarded order-only evidence qualifies and partial observations provide no unresolved contradiction
- **THEN** the existing order-only behavior remains available on its own evidence, while a conflicting observed payment blocks the affected write

#### Scenario: Authentication or throttling follows qualified pages
- **WHEN** a later request requires sign-in, encounters a challenge or returns a rate limit
- **THEN** further Amazon requests stop, earlier independently qualified events remain usable through a complete validated envelope, failed-response data adds no authority, and the partial failure remains explicit

### Requirement: Per-order ledger verification is best effort
Global pagination SHALL be independent of best-effort ledgers. Prioritize qualified global-payment orders and enforce `ledger_failure_limit` (default 5). Only refresh-required failures permit continuation before the limit; other failures SHALL stop remaining ledgers. Existing page/time limits and the single refresh SHALL apply. Ledger failures SHALL NOT discard qualified facts or extend cooldown. Failed/unattempted ledgers SHALL remain incomplete.

#### Scenario: First order ledger fails after global pages succeed
- **WHEN** global payment pages qualify and the first order ledger returns a recognized load failure
- **THEN** global events remain available for guarded matching and caching, later ledgers may be requested before the configured failure budget is exhausted, no payment cooldown count is incremented, and diagnostics report bounded continuation or budget exhaustion

#### Scenario: Some ledgers complete before another fails
- **WHEN** earlier per-order requests qualify and a subsequent ledger fails
- **THEN** retained facts and independently established earlier coverage remain distinguishable from the incomplete ledger, with no fabricated overall completeness

#### Scenario: The failure budget is exhausted despite intervening successes
- **WHEN** the configured number of order ledgers have failed with the named refresh-required error, with any number of successful ledgers between them
- **THEN** no further ledger is requested, each failed order including its refresh counts once, successes neither consume nor reset the budget, earlier qualified facts survive, and safe diagnostics report the partial budget stop without creating cooldown

#### Scenario: Configure a ledger failure budget
- **WHEN** `retailers.amazon.transaction_evidence.ledger_failure_limit` is omitted or set to a positive 32-bit whole number
- **THEN** omission uses 5, an explicit value is passed to the bridge and enforced, and diagnostics report the actual limit; zero, negative, fractional, null and nonnumeric values are rejected before requests

### Requirement: Payment diagnostics identify the failed stage privately
Diagnostics SHALL identify transport, global/order-ledger bootstrap/continuation phase, method, status, recognized layout, bounded row counts and terminal reason. They SHALL omit raw page/JSON bodies, credentials, cookies, tokens, cursors, URL queries, order/payment identifiers and purchase contents. Default operation SHALL NOT retain HAR, traces or screenshots.

#### Scenario: Global history loads but an order ledger fails
- **WHEN** the global capture is recognized and a later order-ledger request returns a handled failure
- **THEN** diagnostics distinguish those stages without exposing the order identifier, and earlier observations do not disguise the terminal failure
