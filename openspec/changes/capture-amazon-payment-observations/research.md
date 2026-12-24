# Retain requests first; defer replacement until evidence requires it

Retain our requests/JSON bridge and use incremental observation capture first. DOM extraction belongs only to the deferred [payment replacement](../replace-amazon-payment-retrieval/proposal.md), not a parallel optional collector. The candidates rely on authenticated consumer website access; none demonstrates that changing user-agent settings fixes Justin's session or that a recent page represents complete payment history.

All four analyses inspected pinned source without installing/running the projects, contacting Amazon or using account credentials. Their source behavior is evidence about implementation, not proof of account access or data completeness.

## The useful techniques are small and separable

| Candidate and revision | Retrieval/session | Useful idea | Do not copy |
| --- | --- | --- | --- |
| Marcus Quinn MCP, `07a8e5b872f2420f3f802605c7a0997ab669e982` | Persistent headed Playwright profile; DOM global history | APX date/row parsing, explicit Next control, changed-content wait | Stale macOS Chrome 120 UA, weak auth checks, lossy deduplication, success without coverage, order-total-derived payment exports |
| Amazon Order History Reporter (AZAD), `3ff49a2a6e4320dff3d10c5d9a394152abc9f1b1` | Extension iframe in the user's existing browser session | Harvest virtualized rows before removal; preserve multiple order references | Largest-parser-result selection, discarded status, account-unscoped cache, premature overlap stop, identity-free JSON-string deduplication |
| Amazon Exporter for YNAB, `9a84c602cc32772be97049f4894c1e86ce369f10` | Extension `fetch(credentials: include)`; HTML and embedded JSON | Small bootstrap/parser boundary; first-page utility | `orderData[0]`, float dollars, status-only refund inference, greedy matching, redesigned-history continuation omission |
| EdgeCaseLabs scraper, `b42c92bee4656964389ca308268d49ca590d8b70` | Playwright saved state; rendered transaction-link rows | Charge/refund event separation, virtualized snapshot multiset | Ordinal event identity, pending rows in totals, stall-as-end assumptions, parallel browser/AI stack, unlicensed source copying |

## Marcus Quinn's getter and export read different sources

The [entrypoint](https://github.com/marcusquinn/amazon-order-history-csv-download-mcp/blob/07a8e5b872f2420f3f802605c7a0997ab669e982/src/index.ts#L48-L104) uses a headed persistent profile at a 1280×800 viewport with a fixed macOS Chrome 120 UA. It depends on human session setup. Generic navigation elements can pass its separate auth checker, and the dedicated getter does not call that checker before extraction.

The [global-history extractor](https://github.com/marcusquinn/amazon-order-history-csv-download-mcp/blob/07a8e5b872f2420f3f802605c7a0997ab669e982/src/amazon/extractors/transactions-page.ts#L189-L329) tries APX, legacy and generic DOM strategies. Its [Next handling](https://github.com/marcusquinn/amazon-order-history-csv-download-mcp/blob/07a8e5b872f2420f3f802605c7a0997ab669e982/src/amazon/extractors/transactions-page.ts#L687-L754) waits for changed APX row text, but conflates timeout/failure with exhaustion. The 50-advance limit, three unchanged counts and any old row are heuristic stops. Deduplication by date/order IDs/amount omits card identity and can collapse distinct charges. Public output drops status/refund metadata.

The CSV transaction export instead visits order details. A [successful strategy can synthesize a payment from Grand Total](https://github.com/marcusquinn/amazon-order-history-csv-download-mcp/blob/07a8e5b872f2420f3f802605c7a0997ab669e982/src/amazon/extractors/transactions.ts#L144-L183), using an order date or today's date. It is unsuitable as independent payment evidence. [MIT licensing](https://github.com/marcusquinn/amazon-order-history-csv-download-mcp/blob/07a8e5b872f2420f3f802605c7a0997ab669e982/LICENSE) requires retaining the copyright and permission notice for substantial copied portions; independent ideas avoid importing that code.

Analysis: [MCP source review](https://ampcode.com/threads/T-01a2a934-ad5b-7262-a989-ba5cc603bf9a).

## AZAD handles virtualization but has an overlap bug

The extension loads the payments page in a [normal iframe](https://github.com/philipmulcahy/azad/blob/3ff49a2a6e4320dff3d10c5d9a394152abc9f1b1/src/js/iframe-worker.ts#L124-L179), relying on browser login and JavaScript. Its transaction path has no new JSON-cursor or unattended authentication method. ExtPay gates product access, not a better extraction algorithm.

The [Next loop](https://github.com/philipmulcahy/azad/blob/3ff49a2a6e4320dff3d10c5d9a394152abc9f1b1/src/js/transaction.ts#L188-L267) computes overlap from cached/accumulated rows before merging the current page, allowing premature termination when cache dates differ. The [scroll path](https://github.com/philipmulcahy/azad/blob/3ff49a2a6e4320dff3d10c5d9a394152abc9f1b1/src/js/transaction.ts#L281-L448) captures virtualized rows but stops after no growth or 25 iterations without proving exhaustion. Its source reports 429 observations; that is not evidence of throttling in our trials.

Output lacks native event ID, currency and status; JSON-string deduplication can erase identical occurrences. Cache keys omit account/marketplace scope. The [Apache-2.0 license](https://github.com/philipmulcahy/azad/blob/3ff49a2a6e4320dff3d10c5d9a394152abc9f1b1/LICENSE) permits reuse with applicable license, notices and modification attribution. No NOTICE file was found in the reviewed revision.

Analysis: [AZAD source review](https://ampcode.com/threads/T-01a2a934-b4e7-74a3-93f4-9af6c6465cb9).

## The YNAB exporter's missing JSON continuation is already implemented here

Its [initial fetch and form loop](https://github.com/jparavisini/amazon-exporter-for-ynab/blob/9a84c602cc32772be97049f4894c1e86ce369f10/lib/amazon.ts#L195-L279) use GET for bootstrap and POST for legacy widget continuation. The redesigned parser reads `transactionResponseState.visibleTransactionResponse.transactionList`, but the loop looks only for legacy form continuation. That is the first-page limitation.

Our pinned dependency [already reads JSON cursors and sends the iris continuation request](https://github.com/alexdlaird/amazon-orders/blob/749f20012ad1c9b393a917613738330227cb4b36/amazonorders/transactions.py#L88-L146). It carries `hasMore`, `lastEvaluatedPageKey`, token, locale and widgetName into `GetTransactions`, then reads `displayResponse.transactionsList`/`lastEvaluatedKey`. We should preserve that capability rather than reimplement pagination from a weaker example. GET-versus-POST bootstrap remains an untested explanatory difference, not an established fix.

The [candidate parser](https://github.com/jparavisini/amazon-exporter-for-ynab/blob/9a84c602cc32772be97049f4894c1e86ce369f10/lib/amazon.ts#L116-L192) flattens the first order reference, uses floating dollars, treats only exact `Refund` status as credit, and drops rows without required fields. Browser-cookie reuse avoids a separate login implementation; it does not provide an unattended session solution. [MIT licensing](https://github.com/jparavisini/amazon-exporter-for-ynab/blob/9a84c602cc32772be97049f4894c1e86ce369f10/LICENSE) requires Joe Paravisini's copyright and permission notice if copying substantial code.

Analysis: [YNAB exporter source review](https://ampcode.com/threads/T-01a2a934-bc80-77e9-b13e-248670b614eb).

## EdgeCaseLabs preserves rows but cannot establish occurrence identity

The [transaction-list parser](https://github.com/EdgeCaseLabs/amazon-transaction-scraper/blob/b42c92bee4656964389ca308268d49ca590d8b70/src/transaction-list.ts#L22-L115) reads rendered text, requires a signed USD amount and order reference, and retains individual charge/refund rows. Per-order totals sum observed charges, including pending rows, rather than proving lifetime order value.

The [virtualization collector](https://github.com/EdgeCaseLabs/amazon-transaction-scraper/blob/b42c92bee4656964389ca308268d49ca590d8b70/src/transaction-list.ts#L123-L209) keeps a multiset of text across snapshots. It preserves duplicates visible together, but indistinguishable events never mounted together can collapse; status changes can duplicate one event. The persisted [occurrence key](https://github.com/EdgeCaseLabs/amazon-transaction-scraper/blob/b42c92bee4656964389ca308268d49ca590d8b70/src/order-charges.ts#L9-L90) includes an ordinal and omits card/status. It is not a safe cross-run identity model for our use.

Exclude the parallel browser instances, raw order capture and Anthropic summarization. Its prompts do not redact shipping data before sending order text. No LICENSE/NOTICE or package license field exists at the reviewed revision; [README terms](https://github.com/EdgeCaseLabs/amazon-transaction-scraper/blob/b42c92bee4656964389ca308268d49ca590d8b70/README.md#L224-L231) allow educational/personal use and prohibit commercial use. Public source availability is not permission to copy code/tests. Independently implement the ideas or obtain permission.

Analysis: [EdgeCaseLabs source review](https://ampcode.com/threads/T-01a2a934-c461-71ac-9a7f-49d5cf061687).

## Local evidence leaves authentication and the failed historical stage unresolved

- `.amp/in/payment-fixed-live-summary.json` and `.amp/in/payment-parser-attempt-summary.json` (November 25): requests retrieved four global pages / 80 rows and three one-page order histories. This shows that pagination has worked, not that the current failure occurs after a successful first page.
- `.amp/in/artifacts/amazon-payments-investigation-20261224/findings.json`: local bridge/dependency/log investigation.
- `.amp/in/artifacts/amazon-headed-20261224/headed-native-payments.json`: standard headed Chromium resource/DOM inspection ending at sign-in; no usable payment JSON.
- `.amp/in/artifacts/amazon-headed-20261224/alternatives.json`: initial candidate/API research. Seller SP-API Finances and merchant Amazon Pay APIs do not supply a verified personal retail ledger; Request Your Data remains manual and its ledger parity is unverified.
- `.amp/in/artifacts/amazon-login-submit-20261224/result.json`: correctly filled isolated password form and enabled submit; no observed sign-in POST, no payment records, no authentication success claim.
- `.amp/in/artifacts/amazon-bounded-comparison-20261217.json`: initial-page-only comparison, not evidence for pagination/order-ledger reliability.

These are sanitized local review artifacts, not tracked account fixtures. Do not copy credentials, raw pages or purchase data into this proposal. No captured failing production run establishes first-page success followed by later-page failure. The December 17 result proves only that an initial response contained 20 records on that occasion. The bridge's local accumulation and failure-clearing paths prove potential data loss, not the current failed stage. There is no measured basis for a current requests success rate or a claim that first-page mode will fix the account.

The current proposal adds no live probe. Stage diagnostics and a separately authorized requests-only trial are the next steps. Retention preserves validated earlier data if it exists; it cannot fix a failed bootstrap or authenticate a rejected session. If instrumented requests trials cannot meet the agreed retrieval needs, review evidence before activating the separate replacement. Successful requests collection means no browser implementation is needed. Backward-compatible old protocol paths and an optional transport selector are outside both proposals.
