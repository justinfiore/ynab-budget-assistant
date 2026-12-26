# Spec Delta

## MODIFIED Requirements

### Requirement: Machine-readable Python bridge
The Python CLI SHALL emit one coordinated versioned JSON envelope for handled acquisition outcomes. It SHALL report diagnostics only on stderr, retain qualified earlier records and identify partial failures without claiming overall success. Fatal bootstrap, dependency and protocol failures SHALL contribute no new evidence. Exit zero SHALL NOT alone establish authentication or source completeness.

#### Scenario: Bridge fetch succeeds
- **WHEN** permitted order/payment sources finish within bounds
- **THEN** the bridge emits independently qualified facts, requested scope, completion and source health in one envelope

#### Scenario: No upstream orders exist
- **WHEN** recognized order retrieval returns no orders in the requested window
- **THEN** it emits a successful empty order outcome without inventing payment success

#### Scenario: Bridge dependency or authentication fails
- **WHEN** dependency loading or initial authentication fails before qualified evidence is available
- **THEN** it emits no successful order payload and exits nonzero with a safe diagnostic; later handled authentication failure may instead retain earlier facts in an explicitly partial validated result

#### Scenario: Sensitive address data is available upstream
- **WHEN** upstream records include recipient or shipping-address fields
- **THEN** those fields are omitted from the envelope

### Requirement: Independent qualified retrieval outcomes
The importer SHALL qualify order and payment facts independently from source completion, coverage and endpoint health. The coordinated bridge/caller contract SHALL retain individually qualified facts from successful responses after later handled failures, including authentication, challenges and rate limits. Failed responses SHALL add no facts. Fatal process/protocol failures SHALL invalidate new stdout. Partial acquisition SHALL NOT imply complete coverage.

#### Scenario: One part fails after qualified records arrive
- **WHEN** order or payment acquisition fails after individually qualified records have been retrieved
- **THEN** those records remain usable and cacheable independently of the terminal source failure, with explicit retained progress and failure metadata

#### Scenario: One part fails without ending the process
- **WHEN** a validated result reports success for one source and failure for the other
- **THEN** independently qualified facts from both are retained and safe caches supplement them without treating failure as empty success

#### Scenario: Authentication fails
- **WHEN** sign-in requires interaction or rejects the session
- **THEN** authentication classification and notice rules remain, further requests stop, no authentication-driven cooldown starts, and qualified earlier facts and safe caches remain eligible

#### Scenario: Order details fail after earlier orders qualified
- **WHEN** a later order list/detail request fails
- **THEN** earlier completed order records and confirmed cancellations remain available without declaring traversal complete or fabricating unseen orders

#### Scenario: Authentication or challenge follows successful payment pages
- **WHEN** a later request requires sign-in, presents a challenge or is rate limited
- **THEN** further Amazon requests stop, earlier qualified records may be accepted only through a complete validated result, and authentication/throttle classification remains explicit

#### Scenario: Process output cannot be trusted
- **WHEN** the process is killed, exceeds hard timeout/output bounds, emits malformed/truncated/unsupported output or exits through an unrecognized failure path
- **THEN** no live part or observation is inferred from partial stdout and only independently safe cached evidence is considered

#### Scenario: Bridge and caller versions do not match
- **WHEN** an unsupported bridge envelope reaches the caller
- **THEN** it is rejected with a secret-safe version diagnostic and no legacy compatibility path infers authority

#### Scenario: A supplemental source succeeds
- **WHEN** CSV or supplemental email succeeds while the selected automatic order source fails
- **THEN** its success does not disguise the automatic-source failure, refresh another source's facts or create payment completeness

### Requirement: Python order transformation
The Python fetcher SHALL validate the coordinated supported schema and transform valid records into AmazonOrder and AmazonOrderItem models. Qualified payment events, uncertain observations and source outcome metadata SHALL remain distinct. Unsupported protocol versions SHALL fail closed.

#### Scenario: Complete expense order is transformed
- **WHEN** a valid record contains an order number, ISO order date, positive grand total and item/payment facts
- **THEN** the fetcher maps those facts and converts the grand total to the existing negative expense convention

#### Scenario: Item quantity is absent
- **WHEN** an otherwise valid item omits quantity
- **THEN** transformation uses the existing quantity-one default without inventing financial completeness

#### Scenario: Required order fields are absent
- **WHEN** a record lacks order number, order date or grand total, or represents a cancelled order
- **THEN** it is excluded from purchase records with a safe diagnostic while independently valid records remain usable

#### Scenario: Duplicate order numbers are emitted
- **WHEN** output repeats an order number
- **THEN** transformation returns at most one order for that number and logs a warning rather than creating another purchase

#### Scenario: Envelope is malformed or unsupported
- **WHEN** output is malformed, missing required arrays or uses an unsupported schema
- **THEN** no new records are accepted from that output

### Requirement: Graceful empty-result behavior
Fetch failures SHALL NOT count as empty success. Independently qualified partial records and safe enabled caches SHALL remain available. Source-specific cooldown SHALL suppress only the affected acquisition; manual disable and protected-state safety gates SHALL remain. Other retailers SHALL continue independently.

#### Scenario: No usable evidence reaches matching
- **WHEN** sources and caches contain no qualified order/payment evidence
- **THEN** no Amazon update is authorized merely by empty or failed retrieval results

#### Scenario: Payment cooldown is active
- **WHEN** payment cooldown has not expired but order retrieval is permitted
- **THEN** orders may refresh independently without payment requests, and retained evidence may still support guarded matching

#### Scenario: Order cooldown is active
- **WHEN** order cooldown has not expired but payment retrieval is permitted
- **THEN** Payments may refresh independently without order list/detail requests or payment-driven order backfill

#### Scenario: Python fetching fails during a normal update
- **WHEN** a fatal launch, process-bound or protocol failure prevents trustworthy processing
- **THEN** untrusted stdout contributes no facts and independently safe cached evidence remains available

#### Scenario: No orders reach matching
- **WHEN** neither live nor cached sources supply usable orders or payment-linked order records
- **THEN** no Amazon transaction update is attempted

#### Scenario: The transactions page fails to load
- **WHEN** a global payment request and its one repeat return the recognized refresh-required failure
- **THEN** payment backoff follows qualified-progress recovery rules, earlier qualified facts are retained and no complete live ledger is claimed

#### Scenario: Amazon is in transaction-load cooldown
- **WHEN** payment cooldown has not expired
- **THEN** payment requests are suppressed, independently permitted order retrieval and safe cached enrichment continue, and other retailers remain independent

### Requirement: Bounded order-specific charge history
The bridge SHALL treat order-specific ledger verification as best effort, within existing time/output limits and only when requested. Completed qualified records SHALL survive later handled failures. Missing pages, malformed rows, identity gaps and ambiguity SHALL prohibit complete-ledger claims without prohibiting independently qualified order-backed matching.

#### Scenario: A page contains multiple order references
- **WHEN** a row contains several order references
- **THEN** the full amount is not assigned to a single reference or duplicated across references

#### Scenario: Charge history exceeds process bounds
- **WHEN** a soft bound ends ledger traversal
- **THEN** retained qualified evidence may be published with incomplete coverage; hard process or output limits invalidate new stdout

### Requirement: Refund discovery independent of purchase lookback
Qualified recent refund events SHALL remain discoverable by payment date independently of purchase age. History mode MAY retrieve missing original details by real order ID only while order retrieval is permitted and neither source has signaled an authentication/challenge/throttle stop. First-page mode SHALL NOT trigger this backfill. Aggregate refund totals SHALL NOT substitute for refund item evidence.

#### Scenario: A recent refund belongs to an old purchase
- **WHEN** a recent credit refers to an older purchase
- **THEN** matching considers the credit, uses compatible retained original facts or permitted history-mode backfill, and never widens purchase scope or invents missing refund allocation evidence

### Requirement: Transaction-load failure is distinct from authentication failure
The bridge SHALL distinguish the named refresh-required payment failure from authentication, challenge, rate-limit and other failures. Only a named global load failure SHALL start or extend payment cooldown. Earlier qualified facts may survive handled failures through a validated envelope; fatal process failures SHALL remain non-salvageable. Diagnostics SHALL add no probe requests.

#### Scenario: Sign-in is required
- **WHEN** sign-in requires interaction
- **THEN** authentication classification and notices remain, no further Amazon requests are made, and authentication alone does not create either cooldown

#### Scenario: The error page is not the refresh-required alert
- **WHEN** a response lacks the exact alert or contains recognized transaction data
- **THEN** it is not classified as the named load failure and does not increment payment cooldown on that basis
