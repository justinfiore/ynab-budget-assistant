# Spec Delta

## MODIFIED Requirements

### Requirement: Explicit capture selection with one payment method
The importer SHALL replace all requests/amazon-orders payment acquisition with the approved standard-Playwright collector, retaining history/first-page scope and existing retrieval gates. It SHALL ship one payment method with no runtime transport selector or automatic fallback. Order acquisition MAY continue using amazon-orders.

#### Scenario: Existing configuration is unchanged
- **WHEN** the approved replacement is deployed and capture mode is omitted
- **THEN** payment history uses the sole replacement method with history scope and no legacy requests payment path is selected

#### Scenario: First-page capture is selected
- **WHEN** enabled payment evidence selects first-page mode and live retrieval is permitted
- **THEN** the replacement captures only the recognized global bootstrap, skips continuation and order-ledger fan-out, and reports coverage separately from endpoint health

#### Scenario: Capture mode changes during active cooldown
- **WHEN** the operator selects first-page capture while cooldown is active
- **THEN** no live Amazon request starts and the acquisition replacement does not clear or bypass cooldown

#### Scenario: Requests does not meet retrieval needs
- **WHEN** reviewed primary trial evidence establishes requests inadequacy and Justin separately approves activating this contingency
- **THEN** replacement investigation may proceed, but authenticated success and deployment approval remain required before single-method cutover

#### Scenario: Replacement acquisition fails
- **WHEN** the sole replacement method reports authentication, load or schema failure
- **THEN** the importer reports the failure under existing cooldown/cache rules and does not fall back to requests or another payment method
