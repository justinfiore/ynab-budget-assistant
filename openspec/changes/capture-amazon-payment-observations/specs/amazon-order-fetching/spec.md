# Spec Delta

## MODIFIED Requirements

### Requirement: Independent qualified retrieval outcomes
The importer SHALL qualify orders and payments independently as success, failure or not-requested. A coordinated v3 bridge/caller contract SHALL add partial payment capture, with observations, coverage and health separate from authoritative events. Legacy v1/v2 caller compatibility SHALL NOT be required. Only complete validated bounded envelopes SHALL carry observations after handled failures; fatal process/protocol failures SHALL invalidate new stdout.

#### Scenario: One part fails without ending the process
- **WHEN** the bridge returns qualified orders and a named payment failure, or qualified payments and an order failure
- **THEN** the successful authoritative part remains usable independently and the failed part uses safe cache fallback

#### Scenario: A later request fails after global observations load
- **WHEN** a v3 retrieval handles a continuation or order-ledger failure after validating global rows
- **THEN** it may retain those rows as observations with partial coverage and terminal failure, without emitting authoritative payment success or suppressing load-failure backoff

#### Scenario: Intentional first-page capture is healthy
- **WHEN** first-page mode returns a loaded validated page and stops intentionally
- **THEN** qualified events use the history-mode order payment-event structure and enter matching, while the outcome remains partial, order-ledger completeness remains false, and observations still constrain conflicting matches

#### Scenario: Process output cannot be trusted
- **WHEN** the process is killed, exceeds hard timeout/output bounds, emits malformed/truncated/unsupported output or exits with an unrecognized error
- **THEN** no live part or observation is inferred from partial stdout and only independently safe cached evidence is considered

#### Scenario: Bridge and caller versions do not match
- **WHEN** a legacy or unsupported bridge envelope reaches the upgraded v3 caller
- **THEN** the caller rejects it with a secret-safe version diagnostic and does not infer live events or observations through a legacy compatibility path

#### Scenario: A supplemental source succeeds
- **WHEN** CSV or supplemental email succeeds while the selected automatic order source fails
- **THEN** that success does not disguise the automatic-source failure, refresh its cached facts or turn display-only evidence into complete payment evidence

#### Scenario: Authentication fails
- **WHEN** sign-in requires interaction, a challenge is presented or the session is rejected
- **THEN** existing login-required classification and safe-cache fallback remain, no newly trusted stdout is accepted on the authentication exit, and no alternate-method/login retry starts

### Requirement: Python order transformation
The Python fetcher SHALL validate the coordinated bridge schema version 3 and transform valid order records into the existing AmazonOrder and AmazonOrderItem models. Observations SHALL remain separate from authoritative payment events. Supporting old bridge protocol versions SHALL NOT be required.

#### Scenario: Complete expense order is transformed
- **WHEN** a valid v3 order record contains an order number, ISO order date, positive grand total, payment metadata and item details
- **THEN** the fetcher maps identifiers/dates/items/payment fields, converts the grand total to the negative expense sign convention and defaults isReturn to false

#### Scenario: Item quantity is absent
- **WHEN** an otherwise valid item omits quantity
- **THEN** the transformed AmazonOrderItem uses quantity 1

#### Scenario: Required order fields are absent
- **WHEN** an individual order record lacks order number, order date or grand total, or represents a cancelled order
- **THEN** the fetcher excludes that record with a bounded non-secret warning and continues transforming independently valid records

#### Scenario: Duplicate order numbers are emitted
- **WHEN** valid output contains the same order number more than once
- **THEN** the fetcher deterministically returns one order for that number and logs a warning without relaxing conflict safeguards

#### Scenario: Envelope is malformed or unsupported
- **WHEN** stdout is invalid JSON, lacks an orders array or declares a version other than the supported v3 contract
- **THEN** no live part is trusted and safe cache fallback remains independent

### Requirement: Graceful empty-result behavior
Fetch failures SHALL NOT create matches from untrusted output or count as empty success. Failed parts SHALL use safe enabled caches. Partial observations SHALL remain separate from authoritative events. Cooldown SHALL suppress live Amazon retrieval while allowing permitted cache processing; other retailers SHALL remain independent.

#### Scenario: Python fetching fails during a normal update
- **WHEN** launch, hard timeout, output limit, exit, envelope, schema or transformation failure prevents trustworthy processing
- **THEN** untrusted live data contributes no matching authority and safe independent cached records remain available

#### Scenario: No orders reach matching
- **WHEN** sources and caches contain no usable orders or qualified payment-linked records
- **THEN** no Amazon transaction update is attempted, even if separate observation previews are available

#### Scenario: The transactions page fails to load
- **WHEN** the recognized refresh-required response repeats after its allowed refresh
- **THEN** backoff records the failure, successful orders remain independently usable, and only v3-validated earlier observations may be retained without live payment authority

#### Scenario: Amazon is in transaction-load cooldown
- **WHEN** persisted cooldown has not expired
- **THEN** no Amazon login/order/payment request starts, safe cached evidence/observations may be processed under their own limits, and other retailers continue
