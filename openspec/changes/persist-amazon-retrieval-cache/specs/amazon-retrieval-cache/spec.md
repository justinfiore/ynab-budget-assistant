# Spec Delta

## Purpose

Retain successfully retrieved Amazon orders and payment evidence across runs so delayed YNAB transactions can still receive safe enrichment during retrieval failures and live-fetch backoff.

## ADDED Requirements

### Requirement: One configurable retention period
The importer SHALL support optional `retailers.amazon.cache.retention_days`, defaulting to 10 when absent. It SHALL accept only positive whole days, reject explicit null, zero, negative, fractional, boolean and nonnumeric values with a secret-safe key-specific error, and retain configuration schema version 2. The one period SHALL apply to records in both caches.

#### Scenario: Existing configuration omits cache retention
- **WHEN** a valid schema-version-2 configuration has no cache retention setting
- **THEN** both caches use a retention period of 10 days without migration

#### Scenario: Retention is configured or invalid
- **WHEN** retention is set to 3 days or to an invalid value
- **THEN** 3 applies to both caches, while invalid values fail validation naming `retailers.amazon.cache.retention_days` without exposing credentials

### Requirement: Cache can be disabled independently
The importer SHALL support boolean `retailers.amazon.cache.enabled`, defaulting true when omitted. When false, it SHALL disable cache payload reads, updates, ordinary maintenance and fallback for both parts without disabling live retrieval, successful-part enrichment or transaction-load backoff. Explicit null and non-boolean settings SHALL fail with a secret-safe key-specific error. Only protected disposal of existing cache files SHALL remain permitted while disabled.

#### Scenario: Cache setting is omitted
- **WHEN** a valid configuration omits cache.enabled
- **THEN** caching is enabled with the configured retention period, defaulting to 10 days

#### Scenario: Disabled cache with live fetching allowed
- **WHEN** caching is explicitly disabled and live Amazon retrieval is permitted
- **THEN** successful live parts can reach enrichment without reading or updating either cache, while failed parts have no cache fallback

#### Scenario: Disabled cache during cooldown
- **WHEN** caching is disabled and an automatic cooldown is active
- **THEN** Amazon fetching remains suppressed, no cached enrichment runs, and the existing cooldown and other retailers are unaffected

### Requirement: Disabling cache disposes of existing documents
With caching disabled, the next non-dry-run execution SHALL delete only the two derived cache documents under protected locks and no-follow owner/path checks, independently of live-fetch gates. Missing files SHALL be a no-op. Unsafe paths or deletion failures SHALL produce a secret-safe diagnostic without enabling cache use. Dry-run SHALL neither delete files nor create cleanup locks. Journal and cooldown state SHALL remain untouched.

#### Scenario: Cache disabled with existing safe documents
- **WHEN** a non-dry-run execution starts with caching disabled and both cache documents safely accessible
- **THEN** both documents are deleted without Amazon contact, including during cooldown or manual Amazon pause, and durable journal/cooldown files remain unchanged

#### Scenario: Disabled dry run or unsafe cache path
- **WHEN** cache disable is evaluated during dry-run or a document path is unsafe
- **THEN** dry-run leaves files unchanged, unsafe paths are not followed or deleted, diagnostics expose no payloads, and no cached records reach enrichment

### Requirement: Separate protected cache documents
Orders and payment transactions SHALL persist in separate versioned owner-only files, separate from enrichment intent and cooldown state. Reads SHALL reject unsafe permissions, symlinks, oversized, malformed or unsupported documents. Writes SHALL be locked and atomic. Missing or rejected state SHALL make only that cache unavailable, without bypassing journal guards or preventing other retailers from running.

#### Scenario: Payment cache is unsafe
- **WHEN** the payment cache is a symlink, group/world-accessible, oversized, malformed or unsupported
- **THEN** it is not used or automatically overwritten, the order cache remains independently usable, and a secret-safe diagnostic reports unavailable payment evidence

#### Scenario: Atomic replacement fails
- **WHEN** writing a successfully fetched part fails before atomic replacement
- **THEN** the prior file remains intact, independently valid live data remains usable for that run, and no other cache, cooldown or enrichment-intent record is overwritten by that failure

### Requirement: Independent record expiry
Each order SHALL expire from its placed date and each payment from its completed date when UTC calendar age reaches retention days. Retrieval time and file age SHALL NOT determine expiry. Refetches SHALL NOT extend expiry for an unchanged source date. Expired records SHALL be excluded from replay and upserts, and pruned during every permitted non-dry-run maintenance pass, including fetch failure and cooldown. Missing, invalid or future source dates SHALL prohibit persistence and replay.

#### Scenario: Records age differently across files
- **WHEN** the retention is 10 days, one order is exactly 10 days old, another is 9 days old, and a payment is 2 days old
- **THEN** only the first order expires, and neither the newer order nor the payment is renewed or expired by the other's age

#### Scenario: Replay and restart do not extend retention
- **WHEN** successive processes read cached data during cooldown or refetch the same records successfully
- **THEN** expiry remains based on each order's placed date or payment's completed date, and expired history is neither renewed nor reinserted

#### Scenario: Recently retrieved old history is not retained
- **WHEN** retention is 10 days and a successful fetch today returns a 30-day-old order and a 2-day-old payment
- **THEN** the order is not persisted under the strict source-date rule, the payment can be persisted independently, and missing order facts are not invented

#### Scenario: Maintenance during a failed fetch prunes expired history
- **WHEN** an enabled non-dry-run run encounters a fetch failure or timed cooldown with safe cache files containing expired records
- **THEN** those records are excluded and removed by protected maintenance without replacing unexpired records with empty failure results

### Requirement: Refresh successful records without erasing history on failure
Validated live records SHALL take precedence over cached copies of the same identity and update enabled caches only within source-date retention, without renewing expiry. Existing conflict safeguards SHALL remain. Unexpired absent records SHALL remain until expiry. Failed/unqualified retrieval SHALL NOT replace good payloads with empty/error data. Qualified empty success SHALL remain distinct from failure. Independent expiry pruning SHALL remove only expired records.

#### Scenario: Live data differs from a cached copy
- **WHEN** a successful retrieval supplies updated facts for an already cached record
- **THEN** the live facts take precedence for that run and update the enabled cache if still within retention, while contradictions remain subject to existing financial-evidence safeguards

#### Scenario: A recent payment references an expired original order
- **WHEN** a recent payment references an order beyond retention and the old order details are successfully fetched
- **THEN** those live details can serve the current run under existing guards but are not cached or retained until the payment expires; if live details fail later, the expired order does not reappear as fallback

#### Scenario: Orders succeed while transactions fail
- **WHEN** valid orders load but transaction retrieval fails
- **THEN** eligible retrieved orders update their cache, unexpired cached payments remain unchanged except for independent expiry pruning, and enrichment combines usable orders with those payments

#### Scenario: Transactions succeed while orders fail
- **WHEN** valid transactions load but order retrieval fails
- **THEN** eligible retrieved transactions update their cache, unexpired cached orders remain unchanged except for independent expiry pruning, and enrichment combines those orders with usable transactions

#### Scenario: A successful empty response follows a populated cache
- **WHEN** a part returns a qualified successful empty result
- **THEN** it is recorded as successful without deleting unexpired retained records or renewing expiry, ordinary pruning still removes expired history, and a successful requested transactions load can clear backoff

### Requirement: Fallback respects retrieval controls
When caching is enabled, each failed or backoff-suppressed part SHALL load unexpired cached records and continue enrichment with available evidence. Cache fallback SHALL NOT initiate requests, clear backoff or imply live recovery. Disabled evidence sources SHALL remain disabled, and `retailers.amazon.enabled: false` SHALL suppress both live Amazon work and cache-based enrichment.

#### Scenario: Both fetches fail or are suppressed
- **WHEN** both parts fail or live Amazon fetching is suppressed by automatic cooldown
- **THEN** both caches are independently evaluated, usable records reach enrichment, and cooldown suppresses every live Amazon request

#### Scenario: No usable cache exists
- **WHEN** a failed part has no unexpired safe cached records
- **THEN** that evidence stays unavailable, independently valid evidence can still support eligible operations, and no empty result is promoted to financial completeness

#### Scenario: Operator pause overrides fallback
- **WHEN** Amazon is manually disabled, including the protected deployment pause through 2026-12-15 13:40:14 UTC
- **THEN** no Amazon cache-based enrichment or live fetching runs and the switch and protected configuration remain unchanged

#### Scenario: Transaction evidence is disabled
- **WHEN** transaction evidence is not enabled for the configured source mode
- **THEN** cached payment records do not enable payment retrieval or payment-authorized categorization implicitly

#### Scenario: Retrieval health cannot be safely coordinated
- **WHEN** cooldown state is unsafe or the protected retrieval lock cannot be acquired safely for an otherwise permitted live fetch
- **THEN** all Amazon processing remains blocked for that run, including cache-based enrichment, while Walmart and Sheetz continue independently

### Requirement: Preserve identities and evidence safety
Cached records SHALL preserve source identity, event occurrence multiplicity, signed amounts, currency, matching dates, order references and evidence known/completeness state. Replay SHALL NOT infer completeness from age, merge incompatible source scopes or count a live and cached copy as two events. Missing, expired or contradictory evidence SHALL block the affected financial operation under existing enrichment rules.

#### Scenario: Equal-value refunds recur for one order
- **WHEN** two distinct same-order refund occurrences have the same value
- **THEN** both occurrences survive persistence and reload, and unresolved identity remains ambiguous rather than being collapsed or assigned by ordering

#### Scenario: Live records overlap cached records
- **WHEN** a successful fetch reobserves an existing order or payment occurrence
- **THEN** it refreshes that identity without duplicating a match or erasing legitimate repeated occurrences, and conflicting evidence remains disqualifying

#### Scenario: Only older order facts and newer payment facts survive
- **WHEN** retained order and payment records come from different successful retrievals
- **THEN** combining them does not certify a jointly complete session or remove uncertainty, and item allocation proceeds only if all existing evidence gates independently pass

### Requirement: Preserve refund-notice occurrences
The order cache SHALL distinguish purchase facts from refund notices. Refund notices SHALL retain return status, event-specific item evidence and source occurrence identity, keyed by source scope, original order and occurrence rather than shared display order ID. Corroborating notices SHALL deduplicate only when they identify the same occurrence; distinct credits and unresolved identity SHALL remain distinct or ambiguous as appropriate.

#### Scenario: Two refund notices survive restart and cooldown
- **WHEN** separate notices for one original order identify different refunded items and distinct $10 and $20 credits, then processing restarts into cooldown
- **THEN** both notices and payment occurrences survive independently and can supply their own item evidence for eligible newly arrived YNAB credits

#### Scenario: Equal-value notices cannot establish occurrence identity
- **WHEN** same-order equal-value notices cannot be uniquely associated with separate payment credits
- **THEN** persistence and replay preserve ambiguity and do not create an event-specific item allocation by merging notices or assigning them by order

### Requirement: Reconstruct purchase scope from qualified order provenance
Failed order traversal SHALL NOT by itself classify a payment as historical competition-only. Assembly SHALL establish purchase scope only from unexpired compatible order provenance that positively establishes eligibility within the current purchase lookback and has no contradictory exclusion. Unknown, historical or excluded orders SHALL remain competition-only. Scope reconstruction SHALL NOT imply financial completeness or renew order timestamps.

#### Scenario: New live payment matches an eligible cached order
- **WHEN** live orders fail, a live payment succeeds, no usable cached payment exists, and an unexpired compatible cached order establishes current purchase eligibility
- **THEN** the payment can support an otherwise eligible linked uncategorized fallback despite absence from that run's order traversal, without inventing item-allocation evidence

#### Scenario: Historical or unknown order cannot gain eligibility
- **WHEN** live orders fail and a new payment has only out-of-lookback, expired, incompatible, positively excluded or unknown order provenance
- **THEN** it remains competition-only and cannot authorize purchase category writes by replaying or clearing an old eligibility flag

### Requirement: Enrich delayed YNAB arrivals with current safeguards
Unexpired cached evidence SHALL be eligible input to normal memo and opt-in category processing for newly arrived YNAB transactions. Existing lookback, exact-cent association, account mapping, completeness, fresh-parent, ownership, approval, human-edit and journal recovery rules SHALL remain in force. Cached source facts SHALL NOT serve as saved authorization to write a budget transaction.

#### Scenario: A bank transaction arrives during cooldown
- **WHEN** a YNAB transaction arrives three days after a successful Amazon retrieval and both matching cached records remain usable during cooldown
- **THEN** eligible memo-only or configured item-category processing can proceed without contacting Amazon and with fresh YNAB validation

#### Scenario: A human changed the parent
- **WHEN** cached evidence matches a YNAB parent that was approved or human-edited since saved intent
- **THEN** cache fallback does not override the existing skip or review requirement

### Requirement: Observable cache use without exposing records
Logs SHALL identify live versus cached evidence by part, usable/expired counts and cache-unavailable reasons without order contents, payment identities, cookies or account identifiers. Dry runs SHALL NOT create, refresh, prune or replace cache or cooldown files or write YNAB transactions. They SHALL preserve normal live fetching outside cooldown and preview usable cached evidence without Amazon contact during cooldown, subject to manual-disable and safety gates.

#### Scenario: Dry run reads an aged cache
- **WHEN** a dry run during active cooldown finds both usable and expired cache records
- **THEN** it reports only usable evidence for preview and expiry counts while all persisted state and budget transactions remain unchanged

#### Scenario: Dry run has no active cooldown
- **WHEN** a dry run starts without active cooldown and no manual-disable or safety gate blocks Amazon
- **THEN** normal live fetching and preview proceed with per-part cache fallback, but no cache records or cooldown state are changed
