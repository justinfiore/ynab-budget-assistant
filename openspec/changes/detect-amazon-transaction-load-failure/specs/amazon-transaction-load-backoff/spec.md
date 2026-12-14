# Spec Delta

## Purpose

Detect an Amazon transactions-page load failure and pause only Amazon, across process restarts, until a later normal fetch loads transactions successfully.

## ADDED Requirements

### Requirement: Recognize a transaction-load failure
The importer SHALL treat an HTTP 200 transaction-history response as a transaction-load failure when it contains the refresh-required error alert and neither a transaction form nor transaction JSON. The alert SHALL match "Oops. Something went wrong." and "We encountered an error. Please refresh your page." after whitespace normalization. Any other status or alert SHALL NOT match. Detection SHALL NOT add a Wallet request.

#### Scenario: Payments returns the refresh-required page
- **WHEN** Payments transactions responds HTTP 200 with that exact alert and no transaction form or transaction JSON
- **THEN** the retrieval is a transaction-load failure and is not reported as an empty successful history

#### Scenario: The same page arrives on an existing ledger request
- **WHEN** an order-specific transaction request already made by transaction retrieval returns HTTP 200 with the same alert and no transaction form or transaction JSON
- **THEN** the retrieval is the same transaction-load failure

#### Scenario: A qualified empty ledger loads
- **WHEN** the transactions response is a qualified ledger with no rows
- **THEN** the retrieval is an empty successful history and does not start or extend backoff

#### Scenario: The response is an authentication failure
- **WHEN** the session requires interactive sign-in, presents a CAPTCHA or browser challenge, or Amazon rejects sign-in
- **THEN** the existing login-required handling applies and this backoff does not start

### Requirement: Refresh once, then back off
Within one retrieval, the importer SHALL repeat the failed transactions request once with the same pagination input. If that repeat still matches the transaction-load failure, the importer SHALL stop requesting Amazon transactions in that run and SHALL start or extend backoff. It SHALL NOT refresh in a loop.

#### Scenario: The repeated request loads transactions
- **WHEN** the first transactions response is a transaction-load failure and the single repeat returns a qualified transaction form or transaction JSON
- **THEN** the retrieval continues with the repeated response and backoff does not start

#### Scenario: The repeated request fails the same way
- **WHEN** the single repeat is also a transaction-load failure
- **THEN** the run records the failure, makes no further Amazon transaction requests, and does not certify the history as complete

### Requirement: Persist progressive backoff across restarts
After a confirmed transaction-load failure, the importer SHALL persist an Amazon-only cooldown that survives process exit and the next hourly start. The first cooldown SHALL be one hour. Each later confirmation SHALL double it without exceeding the configured cap. The cap SHALL default to 48 hours and SHALL be a positive whole number of hours. The record SHALL be owner-only and atomic, and SHALL NOT change `retailers.amazon.enabled` or enrichment intent.

#### Scenario: The next hourly process starts during cooldown
- **WHEN** a new process starts before the persisted cooldown expires
- **THEN** it does not contact Amazon and the cooldown remains in force

#### Scenario: The same failure repeats after expiry
- **WHEN** the resumed fetch after expiry again observes the transaction-load failure
- **THEN** the next cooldown is double the previous one, and still no greater than the configured cap

#### Scenario: The cap is omitted
- **WHEN** Amazon is enabled and the cooldown cap setting is absent
- **THEN** the cap is 48 hours

#### Scenario: The cap is not a positive whole number of hours
- **WHEN** the configured cap is zero, negative, or not a whole number
- **THEN** configuration validation fails and names the cooldown cap without printing credentials

#### Scenario: The cooldown record is missing or unreadable
- **WHEN** the cooldown record is absent
- **THEN** Amazon follows its configured enabled state and no backoff is invented

### Requirement: Pause only Amazon during backoff
While Amazon is enabled and a transaction-load cooldown is active, the importer SHALL skip Amazon login, order fetching, transaction evidence, supplemental refund-email retrieval, enrichment and login notices. It SHALL continue Walmart and Sheetz according to their own settings. A Walmart or Sheetz failure SHALL NOT start or extend this cooldown.

#### Scenario: Walmart and Sheetz are enabled during an Amazon cooldown
- **WHEN** an hourly run starts with Amazon enabled, an unexpired transaction-load cooldown, and Walmart and Sheetz enabled
- **THEN** Walmart and Sheetz are fetched and processed and no Amazon request is made

#### Scenario: The operator has paused Amazon manually
- **WHEN** `retailers.amazon.enabled` is false
- **THEN** Amazon stays paused through that existing switch, and this capability does not re-enable it or alter the manual cooldown

### Requirement: Resume only after a successful transactions load
On the first enabled run at or after cooldown expiry, the importer SHALL resume the normal Amazon fetch and SHALL NOT send a separate transactions probe. A successful schema-v1 envelope that requested transaction history and was not a load failure SHALL clear the cooldown. The same failure SHALL extend it, discard that run's Amazon results, and skip enrichment. A fetch that did not request transaction history SHALL NOT clear it.

#### Scenario: The resumed fetch loads transactions
- **WHEN** the normal post-expiry fetch returns a successful schema-v1 envelope whose transaction history contains a qualified transaction form or transaction JSON
- **THEN** the cooldown is cleared and Amazon enrichment proceeds in that run

#### Scenario: The resumed fetch returns a qualified empty ledger
- **WHEN** the normal fetch requested transaction history and returns a successful envelope whose ledger has no rows
- **THEN** the cooldown is cleared and the empty history is not treated as a load failure

#### Scenario: Transaction evidence is disabled
- **WHEN** the normal fetch succeeds without requesting transaction history
- **THEN** the cooldown remains until a fetch that requested transaction history succeeds without a load failure

#### Scenario: The resumed fetch fails again
- **WHEN** the normal fetch again matches the transaction-load failure after its one allowed refresh
- **THEN** the cooldown is extended, that run's Amazon results are discarded, Amazon enrichment does not run, and Walmart and Sheetz still run

### Requirement: Observable cooldown and recovery
Each run SHALL log whether an Amazon transaction-load cooldown is active, when it expires, and whether the resumed fetch recovered or failed. The log SHALL name the failure class without including response bodies, cookies, account identifiers or order contents.

#### Scenario: A run skips Amazon because of cooldown
- **WHEN** a process starts during an active transaction-load cooldown
- **THEN** the log states that Amazon transaction loading is in cooldown and includes the expiry

#### Scenario: The resumed fetch recovers
- **WHEN** the normal fetch after expiry loads transactions successfully
- **THEN** the log states that the Amazon transactions load recovered and that cooldown is cleared

### Requirement: Dry-run honors cooldown without changing it
Dry-run mode SHALL report the cooldown decision and SHALL NOT create, extend, or clear the sidecar, regardless of fetch outcome. During an active cooldown it SHALL NOT contact Amazon or show Amazon transaction previews. With no active cooldown, including after expiry, it SHALL fetch and preview Amazon normally.

#### Scenario: Dry run finds an active cooldown
- **WHEN** a dry run starts during an active cooldown
- **THEN** it skips Amazon contact and transaction previews, reports the skip and expiry, and leaves the persisted cooldown unchanged

#### Scenario: Dry run has no active cooldown
- **WHEN** a dry run starts with no cooldown record or at or after cooldown expiry
- **THEN** it fetches and previews Amazon normally and does not create, extend, or clear the sidecar, including on a successful fetch or transaction-load failure
