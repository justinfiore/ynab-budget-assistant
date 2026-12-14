# Spec Delta

## MODIFIED Requirements

### Requirement: Graceful empty-result behavior
Fetch failures SHALL remain contained without creating matches from untrusted process output. Orders and payments SHALL have independently qualified outcomes; each failed or backoff-suppressed part SHALL use unexpired safe cached records when available. A recognized transaction-load failure SHALL NOT count as successful empty history. Automatic cooldown SHALL suppress live Amazon retrieval, not cache-assisted enrichment. Walmart and Sheetz SHALL continue independently.

#### Scenario: Python fetching fails during a normal update
- **WHEN** any launch, timeout, output-limit, non-zero-exit, envelope, schema, or transformation-level failure prevents trustworthy processing
- **THEN** the affected part contributes no live records, unexpired safe cached records for that part are used if available, and untrusted output is not matched or cached

#### Scenario: No orders reach matching
- **WHEN** the selected fetcher and optional CSV source return no orders and no usable cached orders or payment-linked order records exist
- **THEN** downstream matching receives an empty Amazon order list and no Amazon transaction update is attempted

#### Scenario: The transactions page fails to load
- **WHEN** transaction retrieval returns the recognized refresh-required error page with no transaction form or transaction JSON and its allowed repeat also fails
- **THEN** transaction-load backoff records the failure, successful qualified orders refresh their cache, failed payment retrieval does not overwrite its cache, and usable live orders plus cached payments can reach enrichment without claiming a live successful ledger

#### Scenario: Amazon is in transaction-load cooldown
- **WHEN** a persisted transaction-load cooldown has not expired
- **THEN** no Amazon login, live order fetch or transaction retrieval starts, unexpired safe cached parts can reach enrichment, and enabled Walmart and Sheetz processing still runs

## ADDED Requirements

### Requirement: Independent qualified retrieval outcomes
The importer SHALL distinguish success, failure and not-requested outcomes for orders and payments, including qualified empty success. A successful part SHALL remain usable when the other fails. Failed parts SHALL use cache fallback. Fatal process or protocol failures SHALL invalidate untrustworthy output; a structured partial result SHALL be accepted only through an explicitly validated bounded contract that preserves failure classification.

#### Scenario: One part fails without ending the process
- **WHEN** the bridge returns a qualified orders success and a named payment failure, or a qualified payment success and a named orders failure
- **THEN** the successful part is retained independently and the failed part uses its cache without being mislabeled empty-success

#### Scenario: Process output cannot be trusted
- **WHEN** the process times out, exceeds its bounds, emits malformed or unsupported output, or exits with an unrecognized error
- **THEN** no successful part is inferred from partial stdout and independently usable cached records are considered instead

#### Scenario: A supplemental source succeeds
- **WHEN** CSV or supplemental email succeeds while the selected automatic order source fails
- **THEN** that success does not disguise the automatic source's failure, refresh its cached records or turn display-only evidence into complete payment evidence

#### Scenario: Authentication fails
- **WHEN** sign-in requires interaction or rejects the session
- **THEN** existing login-required classification and notice rules remain, the failure does not start transaction-load backoff, and independently usable cached evidence can still be considered without starting another login
