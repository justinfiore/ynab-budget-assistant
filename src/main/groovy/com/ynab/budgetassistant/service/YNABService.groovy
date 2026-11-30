package com.ynab.budgetassistant.service

import com.ynab.budgetassistant.config.Configuration
import com.ynab.budgetassistant.model.YNABTransaction
import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.classic.methods.HttpPatch
import org.apache.hc.client5.http.classic.methods.HttpPut
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.core5.http.io.entity.EntityUtils
import org.apache.hc.core5.http.io.entity.StringEntity
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.LocalDate

/**
 * Service class for interacting with the YNAB API
 */
class YNABService {
    private static final Logger logger = LoggerFactory.getLogger(YNABService.class)
    
    private final Configuration config
    private final ObjectMapper objectMapper
    private final CloseableHttpClient httpClient
    static final int WRITE_CHUNK_SIZE = 10
    private boolean workflowCacheEnabled = false
    private boolean rateLimited = false
    private Integer remaining
    private Map<String, Integer> requestCounts = [:].withDefault { 0 }
    private String currencyCache
    private List<Map> categoryCache
    private Set<String> accountCache
    private Map<String, Map> learningCache
    
    YNABService(Configuration config) {
        this.config = config
        this.objectMapper = new ObjectMapper()
        // A lost write response has an unknown outcome; only journal/read-back may retry it.
        this.httpClient = HttpClients.custom().disableAutomaticRetries().disableRedirectHandling().build()
    }

    void beginWorkflow() {
        workflowCacheEnabled = true
        currencyCache = null
        categoryCache = null
        accountCache = null
        learningCache = null
    }

    private void countRequest(String name) {
        requireRequestBudget(1)
        requestCounts[name]++
        if (remaining != null) remaining--
    }

    void requireRequestBudget(int attempts) {
        if (rateLimited || (remaining != null && remaining < attempts)) {
            if (!rateLimited) logger.warn('YNAB quota is insufficient for safe verification; deferring unfinished work until a later run')
            rateLimited = true
            checkRateLimit()
        }
    }

    void logRequestCounts() {
        logger.info('YNAB request attempts by endpoint: {}', new TreeMap(requestCounts))
    }

    void checkRateLimit() {
        if (rateLimited) throw new IllegalStateException('YNAB rate limit reached; the workflow did not complete')
    }
    
    /**
     * Fetch all transactions for the configured account
     */
    List<YNABTransaction> getTransactions() { getTransactions(config.lookBackDays) }

    List<YNABTransaction> getTransactions(int lookBackDays) {
        try {
            def lookBackDate = LocalDate.now().minusDays(lookBackDays)
            String sinceDate = lookBackDate.format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE)
            logger.info("Looking back ${lookBackDays} days for YNAB transactions (since ${sinceDate})")
            def data = guardedRequest('GET', "/transactions?since_date=${sinceDate}", null, 'budgets').data?.transactions
            if (!(data instanceof List)) throw new IllegalStateException('Invalid YNAB transaction collection')
            def transactionsData = objectMapper.valueToTree(data)
            
            List<YNABTransaction> transactions = []
            transactionsData.each { transactionJson ->
                YNABTransaction transaction = new YNABTransaction()
                transaction.id = transactionJson.get("id")?.asText()
                transaction.date = transactionJson.get("date")?.asText()
                transaction.amount = transactionJson.get("amount")?.asLong()
                transaction.memo = transactionJson.get('memo')?.isNull() ? null : transactionJson.get('memo')?.asText()
                transaction.payee_name = transactionJson.get("payee_name")?.asText()
                transaction.payee_id = transactionJson.get('payee_id')?.isNull() ? null : transactionJson.get('payee_id')?.asText()
                transaction.flag_color = transactionJson.get('flag_color')?.isNull() ? null : transactionJson.get('flag_color')?.asText()
                transaction.category_name = transactionJson.get("category_name")?.asText()
                transaction.category_id = transactionJson.get('category_id')?.isNull() ? null : transactionJson.get('category_id')?.asText()
                transaction.subtransactions = transactionJson.get('subtransactions') ? objectMapper.convertValue(transactionJson.get('subtransactions'), List) : []
                transaction.account_id = transactionJson.get("account_id")?.asText()
                transaction.cleared = transactionJson.get("cleared")?.asText()
                transaction.approved = transactionJson.get("approved")?.asText()
                transaction.import_id = transactionJson.get("import_id")?.asText()
                transaction.transfer_account_id = transactionJson.get('transfer_account_id')?.isNull() ? null : transactionJson.get('transfer_account_id')?.asText()
                transaction.transfer_transaction_id = transactionJson.get("transfer_transaction_id")?.asText()
                transaction.matched_transaction_id = transactionJson.get("matched_transaction_id")?.asText()
                transaction.deleted = transactionJson.get("deleted")?.asText()
                
                transactions.add(transaction)
            }
            
            logger.info("Successfully fetched ${transactions.size()} transactions from YNAB")
            return transactions
            
        } catch (Exception e) {
            throw new IllegalStateException("Unable to fetch YNAB transactions (${e.class.simpleName})")
        }
    }
    
    /**
     * Update a transaction's memo field
     */
    boolean updateTransactionMemo(String transactionId, String newMemo) {
        try {
            learningCache = null
            guardedRequest('PATCH', "/transactions/${pathId(transactionId)}", [transaction:[memo:newMemo]], 'budgets')
            return true
        } catch (Exception e) {
            logger.warn('Legacy memo request failed ({})', e.class.simpleName)
            return false
        }
    }
    
    /**
     * Close HTTP client resources
     */
    Map getWalmartTransaction(String id) {
        getTransaction(id)
    }

    Map getTransaction(String id) {
        guardedRequest('GET', "/transactions/${pathId(id)}").data.transaction as Map
    }

    /** Full-plan snapshot for historical learning; write-boundary checks remain individual. */
    Map<String, Map> getLearningTransactions() {
        if (workflowCacheEnabled && learningCache != null) return learningCache
        def transactions = guardedRequest('GET', '/transactions').data?.transactions
        if (!(transactions instanceof List)) throw new IllegalStateException('Invalid YNAB transaction collection')
        if (transactions.any { !(it instanceof Map) || !(it.id instanceof String) || !it.id } ||
            transactions*.id.toSet().size() != transactions.size()) throw new IllegalStateException('Invalid YNAB transaction collection')
        Map<String, Map> snapshot = transactions.collectEntries { Map transaction -> [(transaction.id): transaction] }
        if (workflowCacheEnabled) learningCache = snapshot
        snapshot
    }

    String getWalmartPlanCurrency() {
        fetchPlanCurrency()
    }

    String getPlanCurrency() {
        if (workflowCacheEnabled && currencyCache != null) return currencyCache
        fetchPlanCurrency()
    }

    private String fetchPlanCurrency() {
        currencyCache = null
        try {
            def iso = guardedRequest('GET', '/settings').data?.settings?.currency_format?.iso_code
            if (!(iso instanceof String) || !(iso ==~ /[A-Z]{3}/)) return null
            if (workflowCacheEnabled) currencyCache = iso
            iso
        } catch (Exception ignored) {
            logger.warn('YNAB plan currency unavailable; financial matching and updates are disabled')
            null
        }
    }

    List<Map> getWalmartCategories() {
        getCategoryCatalog()
    }

    List<Map> getCategoryCatalog() {
        if (workflowCacheEnabled && categoryCache != null) return categoryCache
        def groups = guardedRequest('GET', '/categories').data.category_groups
        List<Map> result = groups.collectMany { group ->
            group.categories.collect { category ->
                category + [group_name: group.name, group_hidden: group.hidden, group_deleted: group.deleted,
                            group_internal: group.internal]
            }
        }
        if (workflowCacheEnabled) categoryCache = result
        result
    }

    Set<String> getWalmartBudgetAccounts() {
        getBudgetAccounts()
    }

    Set<String> getBudgetAccounts() {
        if (workflowCacheEnabled && accountCache != null) return accountCache
        Set<String> result = guardedRequest('GET', '/accounts').data.accounts.findAll { it.on_budget == true && !it.deleted && !it.closed }*.id as Set
        if (workflowCacheEnabled) accountCache = result
        result
    }

    void putWalmartTransaction(String id, Map changes) {
        putTransaction(id, changes)
    }

    void putTransaction(String id, Map changes) {
        requireRequestBudget(2) // PUT plus its individual read-back, including after a lost response.
        learningCache = null // A failed or lost response may still have changed the server.
        guardedRequest('PUT', "/transactions/${pathId(id)}", [transaction: changes])
    }

    /** One already guarded, journaled chunk. No response, including IDs alone, authorizes replay. */
    Map<String, Map> patchTransactions(List<Map> operations) {
        if (!operations || operations.size() > WRITE_CHUNK_SIZE || operations*.baseline*.id.toSet().size() != operations.size() ||
            !operations.every { batchable(it.changes as Map, it.baseline as Map) }) throw new IllegalArgumentException('Invalid YNAB write chunk')
        requireRequestBudget(1 + operations.size())
        learningCache = null
        Map data
        try {
            data = guardedRequest('PATCH', '/transactions', [transactions: operations.collect {
                [id:pathId(it.baseline.id as String)] + it.changes.findAll { field, value ->
                    (field == 'category_id' && value == null) || value != it.baseline[field]
                }
            }]).data as Map
        } catch (Exception failure) {
            checkRateLimit()
            logger.warn('YNAB batch response uncertain; reconciling individual transactions ({})', failure.class.simpleName)
        }
        Map<String, Map> confirmed = [:]
        operations.each { op ->
            String id = op.baseline.id
            List details = data?.transactions instanceof List ? data.transactions.findAll { it instanceof Map && it.id == id } : []
            Map after = details.size() == 1 && data.transaction_ids instanceof List && data.transaction_ids.count(id) == 1 ? details[0] : null
            if (!confirmsBatchWrite(after, op)) {
                try { after = getTransaction(id) }
                catch (Exception failure) {
                    // Keep earlier confirmations even if a later fallback read hits the quota.
                    logger.warn('YNAB batch confirmation incomplete ({})', failure.class.simpleName)
                    after = null
                }
            }
            if (confirmsBatchWrite(after, op)) confirmed[id] = after
        }
        confirmed
    }

    static boolean confirmsBatchWrite(Map after, Map op) {
        if (!after?.keySet()?.containsAll(op.intent.keySet()) || !GuardedTransactions.same(after, op.intent as Map)) return false
        if (!op.changes.containsKey('subtransactions')) return true
        def rows = after.subtransactions
        rows.every { it.id && it.transaction_id == after.id && it.deleted == false } && rows*.id.toSet().size() == rows.size()
    }

    static boolean batchable(Map changes, Map baseline) {
        if (!changes || !changes.keySet().every { it in ['memo', 'category_id', 'approved', 'subtransactions'] }) return false
        if (changes.containsKey('category_id') && baseline.subtransactions) return false
        if (!changes.containsKey('subtransactions')) return true
        // Only creation on a previously unsplit parent was qualified. Never batch edits to existing splits.
        def lines = changes.subtransactions
        !baseline.subtransactions && changes.containsKey('category_id') && changes.category_id == null &&
            lines instanceof List && lines.size() >= 2 && lines.every { it.category_id } &&
            lines.sum { it.amount } == baseline.amount
    }

    private Map guardedRequest(String method, String suffix, Map body = null, String namespace = 'plans') {
        String url = "${config.ynabBaseUrl}/${namespace}/${pathId(config.ynabBudgetId)}${suffix}"
        def request = method == 'GET' ? new HttpGet(url) : method == 'PATCH' ? new HttpPatch(url) : new HttpPut(url)
        request.setHeader('Authorization', "Bearer ${config.ynabApiKey}")
        request.setHeader('Content-Type', 'application/json')
        if (body != null) request.entity = new StringEntity(objectMapper.writeValueAsString(body), org.apache.hc.core5.http.ContentType.APPLICATION_JSON)
        request.config = org.apache.hc.client5.http.config.RequestConfig.custom()
            .setResponseTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(30)).setRedirectsEnabled(false).build()
        String endpoint = suffix.startsWith('/transactions/') ? '/transactions/{id}' :
            suffix.startsWith('/transactions?') ? '/transactions?since_date' : suffix
        countRequest("${method} ${endpoint}".toString())
        httpClient.execute(request).withCloseable { response ->
            int status = response.code
            if (status == 429) {
                rateLimited = true
                logger.warn('YNAB returned 429; stopping YNAB requests for this run. Unfinished work is deferred.')
            }
            def quota = (response.getFirstHeader('X-Rate-Limit')?.value ?: '') =~ /^(\d{1,9})\/(\d{1,9})$/
            if (quota.matches() && quota.group(2).toInteger() > 0) {
                remaining = Math.max(0, quota.group(2).toInteger() - quota.group(1).toInteger())
            }
            if (status != 200 && !(method == 'PATCH' && suffix == '/transactions' && status == 209)) {
                throw new IllegalStateException("YNAB request failed with HTTP ${status}")
            }
            try {
                if (method == 'GET' && suffix.startsWith('/transactions?')) {
                    return response.entity.content.withCloseable { objectMapper.readValue(it, Map) }
                }
                String text = EntityUtils.toString(response.entity, 'UTF-8', 8388608)
                objectMapper.readValue(text, Map)
            } catch (Exception failure) {
                // Jackson and transport exceptions may include source data or resource URLs.
                throw new IllegalStateException("Invalid or unreadable YNAB response (${failure.class.simpleName})")
            }
        }
    }

    private static String pathId(String id) {
        if (!(id ==~ /[A-Za-z0-9_-]{1,100}/)) throw new IllegalArgumentException('Invalid YNAB resource ID')
        id
    }

    void close() {
        try {
            httpClient.close()
        } catch (Exception e) {
            logger.warn("Error closing HTTP client", e)
        }
    }
}
