# Spec Delta

## MODIFIED Requirements

### Requirement: Resume only after a successful transactions load
After expiry, normal retrieval SHALL resume without a probe. Qualified v3 live health SHALL control recovery independently of coverage; healthy intentional first-page capture SHALL clear cooldown and reset the failure count. Confirmed load failure SHALL extend it despite earlier rows. Detection, one-refresh limits, schedule and safety gates SHALL remain. Cached replay, orders-only success and disabled payments SHALL NOT clear cooldown.

#### Scenario: The resumed fetch loads transactions
- **WHEN** normal retrieval completes with qualified requested payment history
- **THEN** cooldown clears and live/retained evidence remains subject to its independent qualification

#### Scenario: Healthy first-page mode intentionally stops
- **WHEN** explicitly selected first-page mode obtains recognized authenticated payments data without any attempted-request failure
- **THEN** terminal health clears the expired cooldown record and resets the failure count while coverage remains explicitly partial and order-ledger completeness remains unproven

#### Scenario: The resumed fetch returns a qualified empty ledger
- **WHEN** a recognized authenticated terminal response explicitly reports empty history
- **THEN** cooldown clears without deleting unexpired retained records or inventing payment events

#### Scenario: Transaction evidence is disabled
- **WHEN** orders load without requesting payment history
- **THEN** orders may refresh independently but cooldown remains unchanged

#### Scenario: The resumed fetch fails again
- **WHEN** a global continuation or order-ledger request returns the recognized load failure after its allowed refresh
- **THEN** cooldown extends despite earlier valid rows, no alternate-method attempt starts, and validated earlier observations remain non-authoritative

#### Scenario: Cached processing succeeds during cooldown
- **WHEN** cache-assisted processing succeeds without a live transactions load
- **THEN** neither failure count nor expiry changes, and observation replay is not endpoint recovery

#### Scenario: Retrieval ends in another failure
- **WHEN** a retrieval ends with authentication/schema/transport failure
- **THEN** that outcome does not clear cooldown or claim complete live history, and only the named load-failure classification starts or extends its specialized schedule

### Requirement: Observable cooldown and recovery
Each run SHALL report active cooldown/expiry and terminal recovery/failure separately from coverage. It SHALL identify the failed global/order-ledger bootstrap/continuation stage with bounded secret-safe reasons. It SHALL NOT expose request queries, bodies, credentials, tokens, cursors, account/payment/order identifiers or purchase contents.

#### Scenario: A run skips Amazon because of cooldown
- **WHEN** cooldown is active
- **THEN** diagnostics name expiry and cache-only behavior without starting live Amazon retrieval

#### Scenario: The resumed fetch recovers
- **WHEN** a qualified complete-history load or otherwise healthy intentional first-page capture clears expired cooldown
- **THEN** diagnostics state endpoint recovery and the actual coverage, without calling partial history complete
