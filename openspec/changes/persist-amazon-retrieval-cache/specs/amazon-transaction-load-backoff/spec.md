# Spec Delta

## MODIFIED Requirements

### Requirement: Pause only Amazon during backoff
While Amazon is enabled and a transaction-load cooldown is active, the importer SHALL skip Amazon login, live order fetching, transaction evidence retrieval, supplemental refund-email retrieval and login notices. It SHALL allow enrichment from unexpired safe caches. It SHALL continue Walmart and Sheetz according to their own settings. A Walmart or Sheetz failure SHALL NOT start or extend this cooldown.

#### Scenario: Walmart and Sheetz are enabled during an Amazon cooldown
- **WHEN** an hourly run starts with Amazon enabled, an unexpired transaction-load cooldown, and Walmart and Sheetz enabled
- **THEN** Walmart and Sheetz are fetched and processed, no Amazon request is made, and Amazon can process eligible transactions using independently usable cached evidence

#### Scenario: The operator has paused Amazon manually
- **WHEN** `retailers.amazon.enabled` is false
- **THEN** Amazon stays paused through that existing switch, including cache-based enrichment, and this capability does not re-enable it or alter the manual cooldown

### Requirement: Resume only after a successful transactions load
At or after expiry, the first enabled run SHALL resume the normal fetch without a separate probe. A qualified successful requested transaction history, including empty history, SHALL clear cooldown. The same load failure SHALL extend it, retain successful parts, and use caches for failed parts. Cached replay or a fetch without transaction history SHALL NOT clear it. Existing detection, refresh and schedule rules SHALL remain unchanged.

#### Scenario: The resumed fetch loads transactions
- **WHEN** the normal post-expiry fetch returns a qualified successful requested transaction history with transaction form or JSON
- **THEN** cooldown clears, successfully retrieved records refresh their own cache, and enrichment uses qualified live and retained evidence

#### Scenario: The resumed fetch returns a qualified empty ledger
- **WHEN** the normal fetch requested transaction history and returns qualified empty success
- **THEN** cooldown clears, the history is not a load failure, and retained records remain subject to their original per-record expiry

#### Scenario: Transaction evidence is disabled
- **WHEN** the normal fetch succeeds without requesting transaction history
- **THEN** cooldown remains until a fetch that requested transaction history succeeds without a load failure, and orders success refreshes only successfully retrieved order records

#### Scenario: The resumed fetch fails again
- **WHEN** the normal fetch again matches the transaction-load failure after its one allowed refresh
- **THEN** cooldown extends, successful qualified order retrieval refreshes its cache, the failed payment part uses unexpired safe cached payments, available evidence can reach enrichment, and Walmart and Sheetz still run

#### Scenario: Cached processing succeeds during cooldown
- **WHEN** cache-assisted enrichment succeeds without a live transactions load
- **THEN** neither the failure count nor the cooldown expiry is cleared, extended or otherwise changed by that success

### Requirement: Dry-run honors cooldown without changing it
Dry-run mode SHALL report the cooldown decision and SHALL NOT create, extend, or clear the sidecar, regardless of fetch outcome. During an active cooldown it SHALL NOT contact Amazon but SHALL allow previews from unexpired safe cached evidence. With no active cooldown, including after expiry, it SHALL fetch and preview Amazon normally. Cache files SHALL remain unchanged in either mode, and manual-disable and safety gates SHALL still apply.

#### Scenario: Dry run finds an active cooldown
- **WHEN** a dry run starts during an active cooldown
- **THEN** it skips Amazon contact, reports the cooldown expiry and eligible cached previews, and leaves persisted cache and cooldown state unchanged

#### Scenario: Dry run has no active cooldown
- **WHEN** a dry run starts with no cooldown record or at or after cooldown expiry
- **THEN** it fetches and previews Amazon normally with cache fallback for failed parts and does not change caches or create, extend, or clear the sidecar, including on a successful fetch or transaction-load failure
