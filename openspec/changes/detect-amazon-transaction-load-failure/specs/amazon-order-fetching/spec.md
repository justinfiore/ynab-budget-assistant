# Spec Delta

## MODIFIED Requirements

### Requirement: Graceful empty-result behavior
A fetch-level Python integration failure SHALL be contained within the Python fetcher and SHALL produce an empty order list so the updater can safely continue without creating Amazon matches from partial or untrusted process output. A recognized transaction-load failure SHALL NOT be represented as a successful empty history. An active transaction-load cooldown SHALL skip Amazon retrieval instead of reducing it to an empty list. Walmart and Sheetz SHALL continue independently.

#### Scenario: Python fetching fails during a normal update
- **WHEN** any launch, timeout, output-limit, non-zero-exit, envelope, schema, or transformation-level failure prevents trustworthy processing
- **THEN** `PythonAmazonOrderFetcher.fetchOrders()` returns an empty list and `AmazonService` reports no Python-fetched orders rather than propagating the failure

#### Scenario: No orders reach matching
- **WHEN** the selected fetcher and optional CSV source both return empty lists without a transaction-load failure
- **THEN** downstream matching receives an empty Amazon order list and no Amazon transaction update is attempted

#### Scenario: The transactions page fails to load
- **WHEN** transaction retrieval returns the recognized refresh-required error page with no transaction form or transaction JSON
- **THEN** the fetcher does not emit a successful empty transaction history, financial completeness is not claimed, and the transaction-load backoff capability records the failure

#### Scenario: Amazon is in transaction-load cooldown
- **WHEN** a persisted transaction-load cooldown has not expired
- **THEN** no Amazon login, order fetch, transaction retrieval or enrichment starts, and enabled Walmart and Sheetz processing still runs

## ADDED Requirements

### Requirement: Transaction-load failure is distinct from authentication failure
A Python bridge transaction retrieval SHALL identify the refresh-required transaction-history page as a transaction-load failure, separate from login-required, CAPTCHA, browser-challenge and sign-in-rejection results. Authentication failures SHALL keep the existing login-required exit and notice behavior. Other retrieval failures SHALL remain non-zero failures and SHALL NOT start transaction-load backoff. The importer SHALL NOT add a request whose only purpose is to probe that page.

#### Scenario: Sign-in is required
- **WHEN** the persisted session cannot authenticate without interactive input
- **THEN** the bridge uses the existing login-required result and does not record a transaction-load cooldown

#### Scenario: The error page is not the refresh-required alert
- **WHEN** a transactions response lacks the exact refresh-required alert or already contains a transaction form or transaction JSON
- **THEN** existing qualification and failure behavior applies and transaction-load backoff does not start
