# Request measurements and guardrails

Measured at the loopback HTTP servers in `YNABRequestEfficiency_IT` and `AmazonEnrichment_IT`, not inferred from planned writes. The baseline was the merged `origin/master` implementation at `b592fee8657b0a8c886c4ef5c57ae96ea138dfe6` with the fixture files copied in; both runs used the same receipt/order, transaction and journal inputs. For a baseline rerun, omit the optimized request ceilings and run `.agents/scripts/run-integration-tests.sh --tests '*YNABRequestEfficiency_IT.offline*' --tests '*AmazonEnrichment_IT.purchase*' --tests '*AmazonEnrichment_IT.null fallback*'`. The `HTTP FIXTURE` lines in the Gradle XML results record the per-endpoint counts.

| Offline fixture | Baseline | Optimized |
| --- | ---: | ---: |
| Cold no-op | 1 | 1 |
| Single Amazon memo | 6 | 6 |
| Three retailers: 12 Amazon memos, two Walmart links, one Sheetz fallback | 66 | 43 |
| Same three retailers, dry run | 19 | 18 |
| Sheetz lookback-edge competitor | 63 | 40 |
| Incomplete Sheetz feed | 63 | 40 |
| Amazon approval changes before dispatch | 48 | 28 |
| Amazon confirmation reaches 429, then restart | 6 + 7 | 8 + 4 |
| Amazon loses the first accepted memo-write response, then restart | 10 + 4 | 9 + 4 |
| Amazon applies one of two memo updates, then restart | 10 + 7 | 8 + 7 |
| Amazon purchase/refund split loses write response and read-back, then restart | 7 + 2 each | 7 + 2 each |
| Amazon explicit null: dry preview, lost-response PUT, progression to split | 4 + 7 + 7 | 4 + 7 + 7 |
| Amazon mixed explicit null and new split at the enrichment boundary | 11 | 8 |
| Amazon payment account setup, Amazon categories, Walmart categories | 2 each | 2 each |

Burst breakdown (baseline → optimized): dated discovery GET 2 → 2, settings GET 3 → 2, accounts GET 1 → 1, categories GET 1 → 1, point GET 44 → 32, point PUT 15 → 3, collection PATCH 0 → 2. Walmart still freshly rechecks currency before enrichment. The 429 fixture applies the first dispatch before rejecting confirmation: that dispatch covers one parent on baseline and two on optimized. Both ultimately confirm the same two journal entries without rewriting an already-applied parent. The optimized first run makes two more requests for fresh checks on the second parent; the restart makes three fewer.

The lost-response and partial-application memo fixtures each start with one dated discovery GET and one accounts GET. On the initial run, the baseline makes six point GETs and two PUTs. After response loss, the optimized run makes six point GETs and one PATCH (both rows need read-back); for partial application it makes five point GETs and one PATCH (only the unconfirmed row needs read-back). Restart adds two point GETs in both cases, plus one discovery GET and one accounts GET. Only the partial case adds another two point GETs and one PUT, to validate, apply, and confirm the previously unapplied second row. Both versions apply each memo exactly once and finish with both journal entries confirmed.

The split and explicit-null totals start at the enrichment boundary with the parsed transaction supplied as fixture input. On both versions each seven-request phase uses settings, accounts, and categories GETs, three point GETs, and one PUT. The split restart reads accounts and the parent once without rewriting it; the explicit-null preview reads settings, accounts, categories, and the parent without writing. The split tests assert exact amounts and categories on both purchase and refund. The mixed fixture has the same three metadata reads on both versions: point GETs drop from six to four, and two individual PUTs become one collection PATCH. To rerun the mixed baseline, omit its optimized batch assertions and select `--tests '*AmazonEnrichment_IT.refunded purchases*'`.

## Why requests remain

- The [published OpenAPI](https://api.ynab.com/papi/open_api_spec.yaml) describes updates by existing ID and a response with saved IDs and optional `TransactionDetail` rows. Accept documented 200 and reference-page 209 only for collection PATCH. A unique matching ID and complete matching details can confirm an individual result; otherwise read that parent. Offline tests cover both statuses, omitted details, partially applied chunks, lost responses, and 429 during confirmation. A chunk of ten is an application bound, not a claimed vendor limit. Compatible Amazon memos and non-null parent category changes can batch; unmodified fields are omitted. Existing login-notice batches now spend a fresh read per candidate to avoid overwriting an edited memo or restoring stale approval, and journal uncertain outcomes.
- A singleton Amazon enrichment still uses guarded PUT. After live qualification, Amazon can batch explicit category clearing and new, fully categorized splits on previously unsplit parents. The batch preserves explicit null even if the baseline category was already null, omits unchanged approval, and requires distinct, active split IDs attached to the intended parent. Existing-split edits stay on PUT. Walmart keeps ordered group preflight and per-parent confirmation so failure of one write does not make subsequent writes in the same group eligible. Sheetz keeps fresh individual writes and read-back; it has no durable batch journal.
- Dated discovery, Sheetz competition discovery, and full-plan historical learning have different coverage. Sheetz still reads its wider range after Amazon and can write only original target IDs. Learning can share its complete run-local snapshot only until a mutation is attempted. A documented delta cursor would reduce payload but not eliminate the refresh; no delta or sparse collection is used for point verification. Interactive setup does not enable the cache and rechecks each selected resource after confirmation.
- Budget checks reserve requests for read-back when a usable `X-Rate-Limit` header is available; 429 stops all later HTTP attempts even if the header is absent. Reservations are best effort for a shared token, not a guarantee that another process cannot use the budget first.

## Approved live contract check

On the disposable QA plan, two newly created, categorized sandbox transactions were updated using one-row `PATCH /plans/{plan_id}/transactions` requests. Both returned HTTP 200, acknowledged exactly the intended ID and returned details that matched a separate point GET:

- An explicit `category_id: null` removed the existing category without adding splits or altering approval or other checked parent fields.
- `category_id: null` with two subtransactions converted a categorized, approved outflow into a split. Both distinct split rows kept their specified categories, memos and exact amounts (−2,140 and −3,590 milliunits, summing to −5,730), and the parent stayed approved.

A fresh pair of dummy transactions then received both mutations together in one two-row collection PATCH. The response was HTTP 200, acknowledged exactly the two intended IDs, and returned complete matching details for both. Independent point GETs verified category clearing, the exact split lines, and preservation of the checked parent fields.

After each run, both dummy transactions were deleted with HTTP 200, both subsequent point GETs returned 404, and the active transaction list matched its pre-test state. These checks verify the two shapes separately and together in a two-row request, not larger live chunks, atomicity, or updates to existing splits.
