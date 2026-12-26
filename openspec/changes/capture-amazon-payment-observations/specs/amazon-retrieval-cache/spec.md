# Spec Delta

## MODIFIED Requirements

### Requirement: Refresh successful records without erasing history on failure
Qualified live facts SHALL retain precedence within source-date retention and conflict guards. Validated observations MAY update separate payment-cache groups, but SHALL NOT overwrite authoritative events, refresh ledger markers or renew expiry. Unexpired absent records SHALL remain, failed responses SHALL add no rows, and expiry pruning SHALL continue.

#### Scenario: Live data differs from a cached copy
- **WHEN** a qualified authoritative retrieval supplies new facts for a cached record
- **THEN** live facts take precedence within retention and contradictions remain subject to existing evidence safeguards

#### Scenario: A recent payment references an expired original order
- **WHEN** a recent payment refers to an order beyond retention
- **THEN** payment retention does not extend the order's expiry; independently fetched old details may serve only the current run under existing guards

#### Scenario: Orders succeed while transactions fail
- **WHEN** orders qualify but payment retrieval fails after some recognized observations
- **THEN** orders update independently, earlier individually qualified payment events and safe cached payments remain available, and unqualified observations retain their separate non-authoritative representation

#### Scenario: Transactions succeed while orders fail
- **WHEN** payment history qualifies but order retrieval fails
- **THEN** payments update independently and unexpired safe cached orders remain available without inventing purchase eligibility or ledger completeness

#### Scenario: A successful empty response follows a populated cache
- **WHEN** a source returns qualified empty history
- **THEN** absent unexpired records are not deleted or renewed, ordinary expiry pruning continues, and health recovery follows its own qualified-live-load contract

#### Scenario: Partial observations overlap or conflict
- **WHEN** successive captures overlap, contain indistinguishable occurrences or contradict an authoritative cached fact
- **THEN** replay preserves multiplicity/uncertainty without minting charges, and affected coverage or associations cannot remain trusted by ignoring the contradiction

#### Scenario: Healthy first-page events are cached
- **WHEN** an intentional first-page capture emits qualified matching events
- **THEN** the existing event cache retains them with the same source-date expiry and conflict rules as history-mode events, without creating or refreshing complete-ledger markers

## ADDED Requirements

### Requirement: Independently captured evidence can reconcile a purchase
Unexpired independently qualified order and payment facts SHALL be eligible for the same order-backed matching and allocation rules as live evidence, without requiring identical retrieval timestamps or a complete ledger marker. Exact amount/account/date, reconciled costs, purchase scope, duplicate/conflict and ownership guards SHALL remain. Cache replay SHALL NOT imply acquisition recovery or complete ledger coverage.

#### Scenario: Order and payment arrive on different runs before the bank transaction
- **WHEN** a qualified order and payment are retained on different runs in either sequence and a later bank transaction meets the existing matching and accounting rules
- **THEN** a subsequent cache-only run may update its memo, category or item splits without a new Amazon request or complete-ledger claim

#### Scenario: Independent facts conflict or expire
- **WHEN** retained facts contradict one another, have unresolved occurrence ambiguity or lack required unexpired purchase/accounting evidence
- **THEN** combining captures does not authorize a financial allocation and diagnostics preserve the applicable rejection reason

### Requirement: Raw diagnostic storage cannot block independent retrieval
During live retrieval, unavailable raw-cache storage SHALL disable raw recording for that run and emit a fixed safe warning, without discarding independently qualified order or payment results. Unsafe or incompatible files SHALL remain untouched. Session cleanup SHALL cover raw-cache initialization. Offline replay SHALL fail when its required raw cache is unavailable.

#### Scenario: Optional raw storage fails before or during acquisition
- **WHEN** raw-cache access fails because of incompatible scope, unsafe storage, lock contention, size limits, write failure or unsupported platform APIs
- **THEN** retrieval continues without further raw-cache attempts in that run, while payment qualification and all financial safeguards remain unchanged

### Requirement: Observation retention remains scoped and bounded
Observation storage SHALL preserve source/account scope, bounded provenance and ambiguity. It SHALL use existing source-date retention and reject undated, invalid or future dates. A versioned payment format SHALL make incompatible readers fail closed; backward-compatible payment-cache readers SHALL NOT be required. Existing cache safety, disable/disposal and dry-run protections SHALL apply; journal/cooldown formats SHALL remain unchanged.

#### Scenario: Account scope changes
- **WHEN** configuration points to an incompatible source/account scope
- **THEN** prior observations are unavailable for replay and no cross-account identity is inferred

#### Scenario: A payment-cache format is unsupported
- **WHEN** an upgraded or rolled-back binary encounters an unsupported payment format
- **THEN** that cache is unavailable rather than misread or silently overwritten, safe order processing remains independent, and disposable-cache rebuild/removal requires operator approval

#### Scenario: Refetch reaches the retention boundary
- **WHEN** an observed payment reaches exactly the configured source-date retention age despite repeated captures
- **THEN** it expires and cannot be renewed by a recent capture timestamp
