# Spec Delta

## MODIFIED Requirements

### Requirement: Refresh once, then back off
The importer SHALL repeat the exact refresh-required payment request at most once with the same pagination input. A repeated named global failure SHALL stop payment requests and update payment backoff. Named ledger failures permit continuation until five have occurred in the run, without starting or extending payment backoff. Successful ledgers neither consume nor reset that budget. Other ledger failures SHALL stop remaining ledgers. Earlier qualified facts SHALL remain available in a validated partial result.

#### Scenario: The repeated request loads transactions
- **WHEN** the single repeat returns a recognized qualified response
- **THEN** retrieval continues and the original transient load failure does not start backoff

#### Scenario: The repeated request fails the same way
- **WHEN** the single repeat again matches the named load failure
- **THEN** global failures stop further payment requests and follow payment cooldown rules; named ledger failures permit bounded continuation without incrementing cooldown, and history is not certified complete

#### Scenario: The repeated global request fails the same way
- **WHEN** the single global repeat again matches the named transaction-load failure
- **THEN** global retrieval stops, payment cooldown follows the successful-page reset rule, and earlier qualified records are retained without complete coverage claims

#### Scenario: The repeated ledger request fails the same way
- **WHEN** a per-order repeat again matches the named failure
- **THEN** another order ledger may be attempted before five named ledger failures have occurred, earlier evidence remains usable and this optional failure does not create or extend cooldown

### Requirement: Persist progressive backoff across restarts
Order and payment retrieval SHALL have separate owner-only atomic cooldown records that survive hourly process restarts. A source's first qualifying failure SHALL wait one hour; consecutive failures without successful live source evidence SHALL double the delay up to the positive configured cap, default 48 hours. The pre-existing payment cooldown SHALL retain its count and expiry on upgrade. Cooldowns SHALL NOT change manual enablement or enrichment intent.

#### Scenario: One source is cooling down
- **WHEN** an order or payment cooldown is active
- **THEN** that source is not contacted, the other source remains independently eligible, and safe cache processing may continue

#### Scenario: A source repeatedly fails without qualified progress
- **WHEN** the source resumes after expiry and again encounters a qualifying failure without live recovery evidence
- **THEN** its count and delay increase without changing the other source's cooldown

#### Scenario: The next hourly process starts during cooldown
- **WHEN** a new process starts before a source's persisted cooldown expires
- **THEN** it does not contact that source and the cooldown remains in force

#### Scenario: The same failure repeats after expiry
- **WHEN** a qualifying source failure repeats after expiry without successful live progress
- **THEN** its delay doubles without exceeding the configured cap

#### Scenario: The cap is omitted
- **WHEN** the cap setting is absent
- **THEN** both sources use the default cap of 48 hours

#### Scenario: The cap is not a positive whole number of hours
- **WHEN** the cap is zero, negative or fractional
- **THEN** configuration validation rejects it without logging credentials

#### Scenario: The cooldown record is missing or unreadable
- **WHEN** a source's cooldown record is absent
- **THEN** no cooldown is invented and the source follows its configured enabled state

### Requirement: Pause only Amazon during backoff
Cooldown SHALL gate the affected Amazon source rather than suppressing all Amazon retrieval. Orders SHALL be retrievable while Payments cools down, and Payments SHALL be retrievable while orders cool down without payment-driven order-detail backfill. Enabled safe cached evidence SHALL remain usable. Walmart and Sheetz SHALL remain independent. Manual Amazon disable and protected-state safety gates SHALL remain effective.

#### Scenario: Payment cooldown does not suppress orders
- **WHEN** payment cooldown is active and orders are permitted
- **THEN** order retrieval may refresh qualified facts without any Payments request or payment cooldown mutation

#### Scenario: Order cooldown does not suppress Payments
- **WHEN** order cooldown is active and Payments is permitted
- **THEN** payment retrieval may refresh qualified facts without order list/detail requests, including indirect backfill

#### Scenario: Both sources are cooling down
- **WHEN** both cooldowns are active
- **THEN** no Amazon network acquisition starts, independently usable cache records may reach enrichment, and other retailers continue

#### Scenario: Amazon is manually disabled
- **WHEN** the operator disables Amazon
- **THEN** neither source nor Amazon enrichment is re-enabled by cooldown expiry or cache availability

#### Scenario: Walmart and Sheetz are enabled during an Amazon cooldown
- **WHEN** one or both Amazon sources are cooling down
- **THEN** Walmart and Sheetz continue independently, eligible Amazon cache processing continues and only the affected Amazon source requests are suppressed

#### Scenario: The operator has paused Amazon manually
- **WHEN** retailers.amazon.enabled is false
- **THEN** Amazon remains disabled, including cache-assisted enrichment

### Requirement: Resume only after a successful transactions load
Payment recovery SHALL require a recognized live parsed Payments page containing qualified data or an explicitly empty recognized result. Recovery SHALL reset prior payment failure history independently of coverage. HTTP 200 alone, unknown HTML, all-rejected rows, cache replay and orders-only success SHALL NOT qualify. A subsequent named global load failure SHALL create a new count-one cooldown after recovery. Ledger failures SHALL NOT create or extend payment cooldown.

#### Scenario: Global success is followed by a named global failure
- **WHEN** at least one qualifying live page succeeds before a later global named load failure
- **THEN** prior accumulated failure history resets, a fresh count-one cooldown starts, and earlier qualified records remain available

#### Scenario: Global success is followed by ledger failure
- **WHEN** global pages qualify and optional ledger verification fails
- **THEN** successful live page evidence clears prior payment failure history, no new payment cooldown is created, and partial verification is reported

#### Scenario: Empty versus rejected results
- **WHEN** the page is explicitly recognized as empty, or instead has rows but no qualified data
- **THEN** only recognized empty success qualifies as recovery; rejected or pending-only observations cannot establish recovery or matching authority

#### Scenario: Authentication or throttling follows progress
- **WHEN** a later request requires authentication, encounters a challenge or is rate limited
- **THEN** further requests stop and earlier qualified facts remain usable; diagnostics retain the actual stop cause rather than treating it as the named refresh-required global failure

#### Scenario: Cache processing succeeds
- **WHEN** cached evidence produces a successful match without live retrieval
- **THEN** neither source's failure count or expiry changes because of that match

#### Scenario: The resumed fetch loads transactions
- **WHEN** a normal post-expiry fetch obtains a recognized live page with qualified payment data
- **THEN** payment failure history resets, qualified facts refresh their own cache and guarded enrichment may combine live and retained facts

#### Scenario: The resumed fetch returns a qualified empty ledger
- **WHEN** a requested live Payments page is explicitly recognized as empty
- **THEN** payment failure history resets without refreshing unrelated retained facts or manufacturing financial completeness

#### Scenario: Transaction evidence is disabled
- **WHEN** orders succeed but Payments is not requested
- **THEN** payment cooldown remains unchanged and only successfully retrieved order facts refresh

#### Scenario: The resumed fetch fails again
- **WHEN** global retrieval again has the named failure after its repeat
- **THEN** payment failure count increments, starting at one if qualified live progress first reset it, while earlier facts and independently safe caches remain usable

#### Scenario: Cached processing succeeds during cooldown
- **WHEN** cache-assisted enrichment succeeds without a live Payments load
- **THEN** neither cooldown count nor expiry changes because of cache processing

### Requirement: Observable cooldown and recovery
Each run SHALL report source-specific skip/reset/increment/unchanged decisions, their fixed reason, prior/resulting counts and applicable expiry. Acquisition diagnostics SHALL identify source/stage, HTTP status where available, error classification, retained progress and partial failures separately from coverage. Logs SHALL NOT include bodies, credentials, cookies, tokens, queries, order/account identifiers or purchase contents.

#### Scenario: Partial success resets then restarts backoff
- **WHEN** qualified global progress is followed by a named global failure
- **THEN** logs explain the recovery reset and fresh count-one failure separately so an operator can distinguish it from an increment of old history

#### Scenario: Optional ledger fails
- **WHEN** ledger verification fails
- **THEN** logs identify the failing stage and reason, retained evidence, bounded continuation or stopped ledger work and the fact that the ledger failure did not increment payment cooldown

#### Scenario: A run skips Amazon because of cooldown
- **WHEN** a source is suppressed by its active cooldown
- **THEN** logs name that source, its count and expiry, and distinguish the other source's independent decision

#### Scenario: The resumed fetch recovers
- **WHEN** qualifying live source progress clears prior failure history
- **THEN** logs identify the source, qualifying progress and cleared count

### Requirement: Dry-run honors cooldown without changing it
Dry-run SHALL obey each source's active cooldown while allowing otherwise permitted source retrieval and safe cached previews. It SHALL NOT mutate either cooldown, caches, enrichment journals or YNAB. Locking and unsafe-state safeguards SHALL still apply.

#### Scenario: Only Payments is cooling down during dry-run
- **WHEN** payment cooldown is active but order retrieval is permitted
- **THEN** dry-run may retrieve orders and preview qualified cached/live evidence without a Payments request or persisted state changes

#### Scenario: Dry run finds an active cooldown
- **WHEN** either source has an active cooldown
- **THEN** dry-run skips that source and reports its expiry without changing persisted state

#### Scenario: Dry run has no active cooldown
- **WHEN** neither source has an active cooldown
- **THEN** dry-run may retrieve and preview normally but does not change caches, cooldowns, journals or YNAB regardless of outcome
