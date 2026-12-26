# Amazon enrichment: setup and safety

Set `retailers.amazon.enabled: false` to pause Amazon order fetching, enrichment
and login notices while Walmart and Sheetz continue with their own settings.
Amazon is enabled by default. Keep the Amazon configuration, session and journal
in place so it can be resumed by setting `enabled: true` after a cooldown.

## Independent order and payment cooldowns

If an existing transactions request returns HTTP 200 with the exact alerts
"Oops. Something went wrong." and "We encountered an error. Please refresh your page."
and no transaction form or JSON, the bridge repeats the request once. If that
page persists on global payment retrieval, it reports `transaction_load_failure`,
retains earlier independently qualified facts, and updates payment cooldown.
A per-order refresh-required failure permits bounded best-effort continuation:
stop at the configured refresh-required ledger failure limit (default five), prioritizing qualified global payment evidence.
Other ledger failures stop remaining ledger requests. Neither creates or extends cooldown. This is distinct from authentication,
an empty qualified result, and other retrieval errors. It does not
confirm account throttling and adds no Wallet request or recovery probe.

The automatic schedule is 1, 2, 4, 8, 16, 32, then 48 hours. Optional
`retailers.amazon.transaction_load_backoff.max_hours` sets a positive whole-hour
cap; omission defaults to 48. Owner-only atomic sidecars store separate failure
histories: `<journal_file>.load-cooldown` for Payments and
`<journal_file>.orders-load-cooldown` for orders. The existing payment sidecar keeps
its count and expiry on upgrade. Protected locks serialize retrieval and updates;
unsafe state or lock contention fails closed without rewriting protected files.

An active payment cooldown skips payment requests, not order retrieval. An active
order cooldown skips order list/detail requests, including payment-driven backfill,
not payment retrieval. Both sources can use compatible unexpired cached facts.
Walmart and Sheetz remain independent. Manual `enabled: false` still pauses all
Amazon retrieval and enrichment; cooldown never changes that setting.

A recognized live payment page with qualified data or an explicitly empty result
resets prior payment failure history. A subsequent named global load failure starts
a fresh count-one cooldown; without qualifying progress, the failure increments
the previous count. Ledger failure never increments it. HTTP 200 alone, unknown
HTML, pending-only or all-rejected rows, orders-only success and cache replay do
not establish payment recovery. Successful live order pages or details reset order
failure history; a later order retrieval failure starts count one again. Order
retrieval failures other than authentication or rate limiting increment only order
cooldown. Fatal process/protocol failures cannot supply trusted recovery metadata
and leave both cooldowns unchanged. Order cooldown also gates configured email,
CSV and supplemental refund-email sources; their caches remain usable.
Authentication, CAPTCHA and rate limits stop further requests but are not relabeled
as the named refresh-required failure. Earlier qualified facts remain usable.

Dry-run obeys each source's cooldown, previews otherwise permitted live/cached
evidence, and never creates, extends or clears either sidecar. Do not delete a
cooldown or the enrichment journal to force recovery. Fixture tests use no Amazon
account. No implementation or configuration change authorizes a live trial.

## Disposable retrieval caches

The JSON payment parser accepts the observed masked card description (for example,
`Visa Debit Card •••• 0012`) and nested `statusInfo.status`. By explicit matching
policy, `Approved` qualifies for the existing internal `settled` eligibility
label; this is not a claim about bank settlement. `Pending` rows remain diagnostic
observations and never become matching payment events. Their presence alone does
not invalidate an otherwise qualified page. Unknown or conflicting statuses and
conflicting card digits remain unqualified. Healthy first-page captures also emit
qualified matching events, without claiming complete history. The composite `transactionKey`
is not treated as a proven unique payment identifier.
Payment observations accept both numeric and `Dxx-xxxxxxx-xxxxxxx` order references.
This does not add digital-order purchase-detail retrieval.

`retailers.amazon.cache.enabled` defaults to true and `retention_days` defaults
to 10. Retention accepts only positive whole days. The parsed owner-only, locked,
atomically replaced files are `<resolved journal_file>.orders-cache.json` and
`<resolved journal_file>.payments-cache.json`. They start empty. Qualified source
facts populate their authoritative records; validated partial payment observations
populate separate non-authoritative groups. Order facts, refund notices, payment
occurrences and observation groups remain separate from durable enrichment intent and cooldown state.
No credentials, addresses, raw bridge responses, pages, YNAB snapshots or provider
decisions belong in these files.

The separate `<resolved journal_file>.payments-raw-cache.json` stores unchanged
JSON transaction rows before financial parsing, including rows the parser rejects.
It excludes page envelopes, authentication pages and pagination tokens. This file
contains private account data and must not be printed, committed, or shared as a
debug log. It uses mode 0600, POSIX locks compatible with Java, atomic replacement,
a 32 MiB/1,000-row bound, and scope based on config/session paths, Amazon origin
and Household selection. Unknown or unsafe existing files are not overwritten.
The bridge validates this optional storage before contacting Amazon when recording is enabled.
If storage is unsafe, incompatible, locked, full or unsupported on the platform,
it logs one fixed warning and disables raw recording for that run without blocking
order/payment retrieval. Failed page writes have the same behavior. Existing unsafe
files are not overwritten. Offline replay still fails if its required raw cache is unavailable.

Raw rows use the same source-date cutoff described below, not a new capture-time
TTL. Only date extraction is needed before storage; the other source fields remain
unchanged. Missing, invalid, future and expired dates are not persisted. Repeated
captures do not renew source dates or add duplicate occurrences. Raw capture is
enabled with the existing cache setting for non-dry-run payment requests. It does
not capture legacy HTML payment rows or unsuccessful/unrecognized responses.

For offline parser iteration, invoke the same Python bridge/config with
`--raw-payment-cache <resolved journal_file>.payments-raw-cache.json`,
`--cache-retention-days <configured retention_days>` and `--replay-payments`.
Include `--account-only` if it was used for capture. Replay makes no network or
login calls and does not write cookies, caches, cooldown or YNAB. Its JSON is a
diagnostic report, deliberately not an acquisition envelope accepted by the app.
It filters expired records on read; physical raw-cache pruning occurs on the next
live cache-maintenance pass. Raw data never grants financial write authority.
Safe field diagnostics log only fixed presence/type/format failure counts.

Expiry uses UTC calendar dates from the source, never retrieval time. With ten
days of retention, a December 1 order expires at December 11 00:00 UTC even when
refetched hourly. A December 9 payment does not extend that order's life. Older
details retrieved successfully can support that run but cannot reappear from
cache after a later failure. Missing, invalid or future dates are not retained.
Expired records are immediately excluded; physical pruning waits for a permitted
non-dry-run pass, including failures or automatic cooldown. Manual pause and
dry-run leave the files untouched. Shortening retention applies on the next read.

Successful live observations take precedence without deleting unexpired omitted
history. Orders and payments can fail independently; qualified records obtained
before a later handled failure can still refresh their own cache. Failed responses
add no records. A successful empty payments response can clear cooldown
without erasing retained history. Cache replay never clears or extends cooldown.
Unsafe health state or an unavailable retrieval lock blocks all Amazon work;
an unsafe cache makes only that file unavailable and is not overwritten.

Mixed retrieval times do not establish a complete ledger. The payment document
retains a coverage record identifying its order facts and every required payment
group. Replay restores payment completeness only when the matching observations,
scope, fingerprints and all members survive without contradictions. Independently
qualified order facts can instead reconcile a payment using the same order-backed
rules regardless of retrieval mode or timestamp. A missing complete-ledger marker
alone does not block that route. Exact amount/account/date, reconciled item costs,
purchase scope, gift/reward restrictions and duplicate/conflict guards still apply.
Unknown or contradictory facts cannot be combined to manufacture completeness.
When allocation evidence is insufficient, a qualified association may still support
a memo without a category/split. Order-only matching remains independently guarded.
Refund notices preserve source occurrence identity and multiplicity, and ambiguous
equal-value credits stay ambiguous. Cancellations suppress retained purchase facts
and preserve negative payment occurrences as competitors.

When order traversal fails, a payment marked `order_traversal_failed` can regain
purchase scope only from compatible unexpired order facts that positively establish
eligibility within the current lookback. This does not restore ledger completeness;
item allocation must qualify separately from the actual retained order facts.
Replay reevaluates the current lookback, so purchase authorization
does not survive beyond that window just because retention is longer. Historical
refund payments also remain competitors. Historical, cancelled, excluded and
unknown orders stay competitors. A retained charge whose original purchase facts
have expired or no longer establish current scope stays a competitor; its newer
payment date cannot preserve purchase authorization.
All account mapping, fresh-parent/read-back, human ownership and journal-recovery
checks still run against YNAB; a cached record is never write authorization.

Scope includes the source/session location, selected purchase source, Household
setting, mailbox/CSV identity, lookback and evidence opt-ins, without credential
values. Incompatible scopes are unavailable. **When an upstream account changes
in place at the same config/session path, stop the updater and discard only these
three disposable cache documents before restarting.** Do not delete the journal
or cooldown. Paths cannot detect that account switch without a new request.

Setting `cache.enabled: false` bypasses reads, ordinary maintenance and fallback.
The next non-dry run independently disposes of the three safe documents under their
protected locks, even during cooldown or manual Amazon pause. Missing files are a
no-op; unsafe paths or failed deletion remain unused and produce a diagnostic.
Dry-run neither deletes them nor creates disposal locks. Deletion does not erase
backups. The default names match the existing `amazon-journal.json*` ignore rule;
custom journal locations need equivalent ignore and backup exclusions and
owner-only directory access. Deployment policy for these disposable files is
**exclude them from backups**; durable journal backups remain separate. Confirm
that exclusion on the deployment host before deployment without changing the
protected pause.

Cache diagnostics report part, origin/count, excluded dates and bounded failure
reasons, never record contents. Dry-run can preview retained evidence during
cooldown and live-plus-cache evidence otherwise, without changing cache, cooldown,
journal or YNAB data. Existing dry-run previews themselves contain private
transaction details and must be reviewed before sharing.

The application and Python bridge use one **schema-v4 contract**, including preflight.
It separates orders, cancellations, authoritative payment events, `payment_observations`
and `payment_capture`, plus source acquisition progress and failure metadata.
Partial source outcomes do not remove individually qualified earlier facts.
There is no legacy decoder: deploy caller and bridge together. Only complete,
validated bounded results from explicitly handled acquisition outcomes contribute
new facts. Hard timeouts, arbitrary process failures, output overflow and malformed
or truncated output invalidate new stdout. Authentication/challenge/throttle stops
can retain earlier evidence without continuing requests or claiming the session
is still healthy. A non-authentication order failure may leave payment retrieval
available independently. The one-refresh, request/output bounds and
no-probe/no-Wallet restrictions remain unchanged. Email parse failures and invalid
CSV rows cannot certify that source as a complete successful retrieval.
Regular purchase emails need a valid explicit `Ordered on …` placed date to
qualify for retention. Missing/invalid placed dates and Subscribe & Save delivery
dates keep their established live display behavior but make that email batch
live-only. CSV retention requires the documented header, original ISO order dates,
numeric prices and positive explicit quantities; permissive live parsing does not
certify malformed rows for caching.

## Requests capture and partial observations

`retailers.amazon.transaction_evidence.capture_mode` accepts `history` (the default)
or `first_page`. Both use the pinned `amazon-orders` requests/JSON fetcher and the
same session. No alternate payment fetcher is installed or selectable by this change.
Existing optional manual browser login is not a payment collector or fallback.

`history` preserves form and JSON continuation, inclusive date bounds, the 20-page
per-history limit and 200-detail budget. After global pagination, per-order ledgers
are best-effort: prioritize orders with qualified global payment events and stop
at `retailers.amazon.transaction_evidence.ledger_failure_limit` refresh-required
ledger failures per run (default `5`, positive whole number). Successful ledgers neither
consume nor reset this budget; a failed order including its refresh counts once.
Only the exact refresh-required failure permits moving to another order before
that limit; other failures stop remaining ledgers. Existing page/time bounds
and the single refresh remain unchanged. Safe `ledger_policy` diagnostics explain
continuation, failure stops and budget exhaustion without order identifiers.
Earlier evidence survives, failed/unattempted ledgers remain incomplete, and ledger
failures never start/extend payment cooldown. `first_page` reads only the global payments
bootstrap, skipping payment continuation, order-ledger fan-out and payment-driven
old-order detail backfill. Independent order retrieval still runs. A recognized
first page reports partial capture even when explicit terminal data proves global
exhaustion; it never qualifies unrequested order ledgers. Empty-but-continuing data
does not prove exhaustion. Unknown HTML, missing/repeated cursors, malformed rows,
page budgets and soft time limits cannot certify complete history. The soft deadline
reserves up to five seconds for serialization; hard process limits still fail closed.

Observations preserve signed cents, available currency/date/payment identity, status,
all order references, validated source IDs and bounded provenance. Missing fields stay
unknown. Equal rows retain maximum observed multiplicity across snapshots; uncertain
overlap and conflicting card/status facts remain ambiguous after restart. Missing,
invalid or future dates can appear in a private preview but are not persisted.
Repeated captures do not renew source-date expiry or delete absent unexpired rows.

Observations cannot create memo associations, clear categories, allocate refunds or
create splits, including through the order-backed path. They can corroborate an
independently qualified match or veto conflicting writes and ledger coverage. Existing
complete-history and guarded order-only matching still require their own evidence.
Qualified Approved rows from successful responses use the same
`orders[].payment_events` structure for first-page and history modes, including
after a later handled failure. These events can enter matching and the payment
cache without claiming complete capture or unverified order ledgers. Each partial
qualified event must agree with an unambiguous non-pending observation. Duplicates
and data from failed responses cannot gain matching authority. Purchase scope, account/amount/date matching,
allocation, conflict, ownership and fresh-parent guards still apply. First-page
events never create a complete-ledger cache marker or infer absence of older payments.
Private dry-run previews include observation facts; production diagnostics contain
only stages, method/status/layout, page and row counts, health, coverage and reason codes.
They also report the failed parser operation, allowlisted exception type, URL location
class and bounded counts of known payment, sign-in, password, CAPTCHA and alert elements.
These indicators do not prove authentication or a valid payment layout. The dependency's
generic `AmazonAuthError` also represents unknown payment layouts, not just auth errors.
No exception messages, URLs, queries, tokens, cursors, identifiers, raw pages or purchase
details enter these logs. Diagnostic inspection adds no requests.
An observed payment redirect through the configured sign-in route requires login even
if its final response is HTTP 200. The bridge reports `auth_required` and stops
requests without retrying login. Qualified earlier responses remain usable; the
sign-in response itself does not qualify. Source progress logs distinguish earlier
recovery from the later failure and state the cooldown decision explicitly.

**Live successful pages reset failure history, not coverage.** A later named global
load failure starts a new count-one cooldown; a ledger failure does not. Active
cooldown still prevents requests for that source. Manual pause and unsafe locks
remain stronger gates; selecting `first_page` bypasses neither. Cache replay cannot
reset any cooldown.

Deploy the v4 caller and bridge together under the deployment's updater lock, since
a configured bridge can point directly into the source checkout. Payment caches use
version 2; order caches remain version 1. Prior/newer payment formats are unavailable
and are not silently overwritten. If an incompatible disposable payment cache exists,
obtain operator approval for its removal or migration before expecting persistence.
Do not change journals, order caches, credentials or cooldown for compatibility.
Rollback must restore the caller and bridge together. The existing payment cooldown
and new order cooldown are not disposable caches. Do not remove them during rollback;
the older application will not enforce the new order-specific policy.

Live trials require deployment authorization and an expired cooldown. Record protected
state hashes, space acquisitions at least 30 seconds apart, and stop on authentication,
challenge or load errors. Report bootstrap quality and terminal stage before expanding
to continuation or order ledgers. One successful page does not establish reliability.
The December 26 history trial parsed 80 global rows before an order-ledger failure;
the December 24 bootstrap failures had no accepted pages and remain distinct.
Keep `replace-amazon-payment-retrieval` deferred unless separate evidence
and approval activate it.

Amazon defaults to `retailers.amazon.enrichment: memo_only`. This updates summaries and
links, not categories. The optional `item_categories` mode writes categories or
item splits into the **live budget**, affecting available balances immediately
even when a transaction is approved. Existing approval is preserved. Keep `runtime.dry_run: true` until
you have reviewed the exact preview. No live account or paid inference is needed
to run the repository's offline acceptance tests.

Dry runs print each Amazon preview as JSON, including exact proposed changes,
explicit null categories and skip reasons. The summary counts transactions with
proposed changes, not completed writes. Payload amounts are signed YNAB milliunits
(1000 = 1 currency unit). Previews contain local transaction and purchase details;
review logs before sharing them.

Live runs also emit `Amazon decision` records for unmatched transactions,
allocation fallbacks, existing completed allocations and ownership/safety skips.
`matching_reasons` distinguishes exact-amount, mapped-account, currency and
0–5-day order-date-window failures among available order candidates, as well as ties,
competing transactions, previously claimed orders and unqualified evidence.
These diagnostics describe the retrieved evidence, not orders outside the scan.
Unresolved classification logs report numeric probability, confidence and margin
against their thresholds, abstentions/conflicts and provider stage/HTTP status.
`Amazon write verified` confirms readback; a planned status or fallback memo is
not proof of categorization. Uncertain writes remain pending and are not replayed
by logging. Progress counters survive an interrupted enrichment run and count
verified updates separately from decision records (which are not unique matches).
These diagnostic records use a stable 16-character SHA-256 reference of the JSON
transaction ID, not raw IDs, item titles, order numbers, category labels or memos.
Other existing debug output and dry-run previews can still contain private data.

## Independent setup

Build the ordinary JVM distribution with `./gradlew installDist` (Java 25).
Use the generated launcher under `build/install/<project-name>/bin/` with:

- `--amazon-categories [config.yml]`: select numbered existing categories. There
  is no Amazon default. This does not change Walmart, fetching or enrichment mode.
- `--amazon-setup [config.yml]`: select OpenAI Decisions or direct TypeSafe Jev,
  read the Amazon-specific disclosure, give explicit consent and enter a hidden
  provider-issued key. Setup makes no paid probe and does not enable writes.
- `--amazon-payment-accounts [config.yml]`: confirm an exact normalized payment
  identity such as `python:visa:1234` against an eligible account ID in the
  configured plan. Repeat for each instrument. Confirm it from your own payment
  records; account names/payees and last four alone are not identity evidence.
- `--amazon-disconnect [config.yml]`: remove Amazon's provider reference after
  confirmation. A protected key still referenced by Walmart in the **same config**
  is retained. This is not remote revocation. Other config files are not scanned:
  use separate setup-created credential records for independent configs, and
  revoke a compromised key in the provider console.

Provider credentials are protected local records under `.amazon-credentials`,
not values in YAML or arguments. Retailer consent is independent even when a
credential record is intentionally shared. Only product titles and shortlisted
labels/descriptions leave the machine. Purchase titles can be sensitive. Model
thresholds are not a quality guarantee; no live Amazon model profile is qualified.
Approved local item mappings are used before inference. No provider is required
for visible uncategorized itemization. Dry runs use mappings/cache only and mark
necessary uncached inference as `inference_required`.

After setup, opt in explicitly to `retailers.amazon.enrichment: item_categories`. Maintain
the independent `retailers.amazon.categorization.categories`, `retailers.amazon.payment_accounts`
and `retailers.amazon.journal_file` settings. Do not copy Walmart's default or mappings.
Mappings are plan-specific: changing `budget.ynab.budget_id` requires reconfirmation.

## Evidence and source limits

The selected purchase source remains email or Python, with additive CSV as
before. Payment evidence defaults on in Python mode, off in email/CSV mode.
`retailers.amazon.transaction_evidence.enabled: true` elsewhere is an explicit opt-in to
launch the configured Python bridge/session; dormant paths alone launch nothing.
The Python runtime/session settings and reviewed hash-locked dependencies are
documented in [README](README.md). Email/CSV prices and order totals alone cannot
authorize allocation or category-clearing fallback. Supplemental transaction
events do not replace the selected purchase source or bless its defaulted amounts.

Python is usable without IMAP. Optional
`retailers.amazon.refund_email_evidence.enabled: true` explicitly opts Python mode into
the configured mailbox for refund-item evidence, default false. Email mode uses
its existing mailbox parser without requiring Python unless payment evidence is
explicitly enabled. An unavailable optional source fails closed with a bounded
diagnostic; it never guesses missing item amounts.

The bridge qualifies a bounded US-English detail-totals layout and JSON or
HTML-form payment history using the real pinned `amazon-orders==6.0.0` parser.
It retains nullable quantities, exact-cent costs, adjustment/funding provenance
and parse/completeness flags, never recipients or raw pages. The observed blank
quantity component may infer one only for a single, non-weighted item whose
explicit USD price exactly equals the subtotal, with no conflicting count,
quantity badge or parse failure. Inferred quantities carry `quantity_source:
single_item_subtotal`; all total, tax, funding and payment checks still apply.
The detail label `Your Coupon Savings` is accepted as the existing coupon discount,
not a second adjustment. The exact observed eligibility subtotal is informational,
not a charge or discount: its single, nonnegative USD row may be present without
changing allocated costs. Duplicates, malformed values and other unknown labels
remain disqualifying. Unknown labels,
currency, other missing quantities, overlapping promotions, count mismatches,
incomplete pages or ambiguous multi-order
references block financial authority. Qualified forms require complete row coverage,
one signed-dollar amount and masked payment identity per row, one matching order
link/reference, known status text, and valid pagination controls. Pending form
rows remain incomplete payment competitors, not completed-payment authority.
The exact HTML link labels `Order #<id>` and `Refund: Order #<id>` are recognized;
the surrounding status block must match the link label or explicitly say `Pending`.
Refund-labelled rows require a positive USD amount and retain their credit sign.
Unknown prefixes, mismatched links and negative or zero labelled refunds remain
unqualified; the refund label alone does not prove bank settlement.
Unknown or empty forms remain unqualified. Amazon's exact HTTP-success error page
asking to refresh gets at most one refresh per history retrieval, preserving any
pagination input. Persistent errors still block payment completeness; an error
page never establishes an empty ledger. History totals may be payable rather
than full order value; a residual is never assumed to be tax or gift funding. Pages are capped at
20 per history retrieval and detail orders at 200, additionally bounded by the
existing subprocess timeout/output limits. Global payment history stops on a
page wholly older than the lookback plus 14-day margin; equal-boundary dates
remain included. Rows may be reordered within pages, but page date ranges must
advance newest-first or the retrieval fails closed.
Order-specific payment ledgers are never truncated by that date window.

Recent purchase events remain payment competitors even when the order is outside
purchase lookback or its charge ledger is unavailable. Out-of-window purchase
events are competition-only: they do not fetch old purchase details or authorize
historical writes. Corroborating global/order histories count an occurrence once;
when each history has exactly one charge for the same order, amount, card and
currency, differing payment dates are retained as alternatives for that occurrence.
Repeated charges within either history are not collapsed. Global payment evidence
retains a 14-day margin before lookback to cover the bank matching window. Credits
in that margin are competition-only too; they do not trigger old-order retrieval
or historical credit writes.

Recent credit events are discovered independently of purchase lookback; an older
original order can be fetched by real ID. The pinned library has cumulative
refund totals and document metadata, **not structured per-refund item amounts**.
The email parser retains explicit product links, quantities, final `Item refund:` /
`Refund amount:` amounts, or extended `Refund merchandise:` bases with explicit
`Promo discount`, `Refund discount`, `Withheld fee`, `Refunded tax`,
`Refunded shipping` and `Refunded fees` components. Final-net amounts cannot be
combined with components. Only independently reconciled, uniquely event-associated
notices qualify. Subtotal-only, generic-title, mixed-tender or incomplete notices
remain nonallocating. Synthetic fixtures qualify these layouts; this is not a
promise that every real notification contains them.

## Accounting and fallback

Purchases first match qualified Python order details: the exact reconciled full
order total and a bank date **0–5 days after the order date**, inclusive. Both the
order and bank transaction must be unique across all candidates in that window;
the closest date does not break a tie. The bank payee must be Amazon and its
account must appear in the configured payment-account mapping. A missing order
card identity is allowed, but a known identity must map to that same account.
Gift/reward funding, incomplete item costs and contradictory payment evidence
block order-only allocation. The order must come from purchase history within
the lookback, not an older original fetched for a refund. One category or item
splits can be assigned from order items without payment history or a complete
order-specific ledger, including retained order data without payment-cache coverage.
The parent memo starts with `🤖❓` when the match lacks a completed, unambiguous
payment-history event; `🤖` indicates payment corroboration. Split item memos keep
their ordinary robot prefix. Missing-item summaries start with `❌`.

Payment history can corroborate order matches or resolve orders that cannot be
uniquely matched from their order data. Payment-based matches require a unique
completed exact-cent event, mapped payment/account identity and a bank date within
14 days of either payment-history date (purchases may also use the order date).
Refund credits never use the original purchase date. The plan/source must be
USD. Equal-distance ties and associations claimed by multiple parents remain
blocked; excluded and human-edited parents continue to compete. Known multiple
charges or conflicting payment amounts, cards or currencies cannot be bypassed
by the order-only path. Refunds still require completed payment evidence.
Unavailable optional payment history alone does not block qualified order matches.
Retries of order-only fallbacks must requalify against current order candidates;
an old journal association cannot bypass a new ambiguity or missing source.
An order-only purchase association continues to reserve that order when its bank
parent leaves the lookback window; a later payment event cannot allocate it again.
Existing trusted payment associations are retained when order details become
qualified, so metadata fallbacks can progress without changing association keys.
Already completed financial allocations are not rewritten just to change the marker.
All item costs
and nonoverlapping adjustments must explain full order value exactly. Discounts
apply to explicitly identified items first, otherwise proportionally. Known tax,
shipping and fees are proportional over discounted merchandise, rounded by stable
largest remainder. There is no default, residual plug or one-cent tolerance.

One external charge plus known gift funding is supported. Adjust full-order item
costs first, then proportionally scale to the bank charge. For $20/$40 merchandise
plus $5 tax, item costs are $21.67/$43.33; $15 gift funding leaves bank allocations
$16.67/$33.33. There is no gift offset row. Fully gift-funded purchases need no
YNAB target, write or inference. Multiple external purchase charges are deliberately
nonallocating; each independently trustworthy eligible charge may get fallback.

Partial or full refunds do not automatically disqualify the original purchase.
Its original item costs, tax and adjustments must still explain the original
total and match the original charge plus known gift funding exactly. The
cumulative refund total must be nonnegative and no greater than that original
total; it is never subtracted from purchase costs or used to identify refund
items. Pages whose totals instead describe the net after refund remain blocked.

Refunds require event-specific identified products and reconciled net credits,
not guessed percentages, original full order items or subset sums. Explicitly
refunded tax/shipping/fees follow the same allocation convention; withheld fees
are deductions, not negative rows. Approved provenance-backed original item
categories take precedence, with out-of-list/conflicting evidence unresolved.
Refunds use positive amounts; processing a credit never edits the original purchase.

Keep one nonzero row per item, even for equal categories. One nonzero item uses
a parent category-only write; zero items never learn that parent's category.
All nonzero items must have accepted categories before creating a category or
split allocation. Otherwise the parent remains a retryable metadata fallback,
not a completed categorization. Provider operational errors block item allocation,
not an independently eligible fallback. Older completed records with blank
categories can be reconsidered only while the current parent and every split
still match the saved app result. Existing partial splits are left intact until
all categories resolve. Manual category, split, memo, or approval edits block
automatic rewriting. New journal entries retain the allocation/fallback reason.

**Fallback is a category write:** in `item_categories`, a trustworthy eligible
match lacking item allocation confidence gets known robot/date/total metadata,
the full mobile order URL and explicit `category_id: null`, no splits, unchanged
amount and approval. Missing/ambiguous event identity or a human-owned
category or split blocks it. `memo_only` never clears categories.
Unknown fallback totals/dates are omitted, not invented. Parent memos preserve
user text and required fields; generated titles yield first to the 500-character
limit. If required content cannot fit, the whole update skips. The mobile URL is
constructed locally; actual phone-app handoff is not qualified.

## Review and recovery

Keep the protected Amazon journal across runs (never commit it). It stores
ownership, distinct event/item provenance, separate memo/fallback/category/split
completion, classifier scope and durable intent. A fresh baseline check precedes
each PUT; uncertain outcomes are read back before any retry. Human changes since
a saved result stop further updates. Financial writes additionally require
unsplit, unreconciled parents in eligible accounts; approved parents must be
uncategorized. Default memo-only
enrichment may add metadata to approved, split or reconciled parents, preserving
their approval, categories, split rows and all other financial fields. Neither
mode updates deleted or transfer parents. There is no distributed compare-and-swap
in YNAB: avoid editing the same transaction during a run.

Switching to `memo_only` suspends unapplied financial intents, including explicit
null-category fallback. Already accepted writes can still be confirmed by
read-back; they are not rolled back. Re-enabling `item_categories` permits replay
of the saved intent only after the normal unchanged-policy and baseline checks.

Confirmed fallback can advance once added noncontradictory evidence explains a
first allocation. Source/bank identity contradictions stop it. Completed item
allocations are frozen against source/policy/mapping drift. Lost-response and
restart recovery do not authorize replay against changed policy. Restore the
journal from backup rather than deleting it to force a retry. There is no
automatic historical backfill: legacy processed IDs and unowned robot markers
remain excluded. Later distinct credits are separate events, not prior-credit
drift. Approved stable item rows can teach retailer/plan/product mappings;
ambiguous edits, missing product IDs and zero-value rows cannot.

## Offline checks

Run `.agents/scripts/build.sh`, `.agents/scripts/run-unit-tests.sh`,
`.agents/scripts/run-integration-tests.sh`, and
`npx @fission-ai/openspec validate --specs --strict`.
For real-library parser fixtures (no network/account access), install
`requirements-amazon-orders.txt` with hash checking and run
`python -m unittest discover -s scripts -p 'test_amazon_orders_bridge.py'`.
Optional Walmart helper checks use `-Pwalmart walmartUnitTest walmartIntegrationTest`.
The ordinary JVM suites include shared-classifier and fake-YNAB recovery tests
without Go or Walmart enablement.

The implemented `amazon-item-categorization` change is archived under
[`openspec/changes/archive/2026-11-24-amazon-item-categorization/`](openspec/changes/archive/2026-11-24-amazon-item-categorization/).
Its requirements are synced into the canonical
[Amazon enrichment](openspec/specs/amazon-transaction-enrichment/spec.md),
[Amazon fetching](openspec/specs/amazon-order-fetching/spec.md),
[shared classification](openspec/specs/item-classification/spec.md) and
[Walmart enrichment](openspec/specs/walmart-transaction-enrichment/spec.md) specs.
Archiving records implementation completion, not additional live-source or model
qualification; the operational limits above still apply.
