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

### Requirement: Separate protected cache documents
Orders and payment transactions SHALL persist in separate versioned owner-only files, separate from enrichment intent and cooldown state. Reads SHALL reject unsafe permissions, symlinks, oversized, malformed or unsupported documents. Writes SHALL be locked and atomic. Missing or rejected state SHALL make only that cache unavailable, without bypassing journal guards or preventing other retailers from running.

#### Scenario: Payment cache is unsafe
- **WHEN** the payment cache is a symlink, group/world-accessible, oversized, malformed or unsupported
- **THEN** it is not used or automatically overwritten, the order cache remains independently usable, and a secret-safe diagnostic reports unavailable payment evidence

#### Scenario: Atomic replacement fails
- **WHEN** writing a successfully fetched part fails before atomic replacement
- **THEN** the prior file remains intact, independently valid live data remains usable for that run, and no other cache, cooldown or enrichment-intent record is overwritten by that failure

### Requirement: Independent record expiry
Each record SHALL retain its own UTC last-successful-retrieval timestamp. It SHALL expire when its age reaches the configured retention duration, independent of other records and file modification time. Cache reads, failed requests and backoff skips SHALL NOT renew timestamps. Expired records SHALL be excluded before matching and pruned on the next safe non-dry-run cache maintenance write.

#### Scenario: Records age differently across files
- **WHEN** the retention is 10 days, one order is exactly 10 days old, another is 9 days old, and a payment is 2 days old
- **THEN** only the first order expires, and neither the newer order nor the payment is renewed or expired by the other's age

#### Scenario: Replay and restart do not extend retention
- **WHEN** successive processes read cached data during a cooldown
- **THEN** expiry remains based on each record's last successful retrieval, not process start, read time, order date or payment completed date

### Requirement: Refresh successful records without erasing history on failure
Each successfully retrieved part SHALL upsert its validated records and refresh only those records' retrieval timestamps. Unexpired records absent from a successful fetch SHALL remain until expiry. A failed, unqualified or incomplete retrieval SHALL NOT replace or renew that part's cache. A qualified empty success SHALL be distinct from failure and SHALL NOT erase retained records or refresh their timestamps.

#### Scenario: Orders succeed while transactions fail
- **WHEN** valid orders load but transaction retrieval fails
- **THEN** the order cache refreshes successfully retrieved orders, the payment cache retains its prior timestamps and records, and enrichment combines usable orders with unexpired cached payments

#### Scenario: Transactions succeed while orders fail
- **WHEN** valid transactions load but order retrieval fails
- **THEN** the payment cache refreshes successfully retrieved transactions, the order cache retains its prior timestamps and records, and enrichment combines unexpired cached orders with usable transactions

#### Scenario: A successful empty response follows a populated cache
- **WHEN** a part returns a qualified successful empty result
- **THEN** it is recorded as successful without deleting or renewing retained records, and a successful requested transactions load can clear backoff under the dependent recovery contract

### Requirement: Fallback respects retrieval controls
For each failed or backoff-suppressed part, the importer SHALL load unexpired cached records and continue Amazon enrichment with available evidence. Cache fallback SHALL NOT initiate requests, clear backoff or imply live recovery. Disabled evidence sources SHALL remain disabled, and `retailers.amazon.enabled: false` SHALL suppress both live Amazon work and cache-based enrichment.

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
