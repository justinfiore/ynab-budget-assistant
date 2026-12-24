package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.ynab.budgetassistant.config.Configuration
import com.ynab.budgetassistant.model.AmazonOrder
import org.slf4j.LoggerFactory

import java.nio.file.Paths
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Joins independently retained source facts without treating mixed observations as a complete ledger. */
class AmazonRetrievalCache {
    private static final LOG = LoggerFactory.getLogger(AmazonRetrievalCache)
    private static final ObjectMapper JSON = new ObjectMapper()
    private final Configuration config
    private final Clock clock
    private final AmazonCacheFile ordersFile
    private final AmazonCacheFile paymentsFile

    AmazonRetrievalCache(Configuration config, Clock clock = Clock.systemUTC()) {
        this.config = config
        this.clock = clock
        String scope = ItemClassificationService.fingerprint(['amazon', config.amazonOrderFetcher,
            System.getenv('AMAZON_DOMAIN'), System.getenv('AMAZON_ACCOUNT'), System.getenv('AMAZON_COOKIE_JAR_PATH'),
            config.amazonPythonConfigPath ? new File(config.amazonPythonConfigPath).absolutePath : null,
            config.amazonPythonIncludeHouseholdOrders, config.amazonCsvFilePath ? new File(config.amazonCsvFilePath).absolutePath : null,
            config.amazonEmail, config.imapHost, config.imapPort, config.amazonForwardFromAddress,
            config.isAmazonTransactionEvidenceEnabled(), config.amazonRefundEmailEvidenceEnabled, config.lookBackDays])
        ordersFile = new AmazonCacheFile(Paths.get(config.amazonJournalFile + '.orders-cache.json'), scope, config.amazonCacheRetentionDays, clock,
            { key, record -> AmazonCacheRecords.validateOrderRecord(key, record) })
        paymentsFile = new AmazonCacheFile(Paths.get(config.amazonJournalFile + '.payments-cache.json'), scope, config.amazonCacheRetentionDays, clock,
            { key, record -> AmazonCacheRecords.validatePaymentRecord(key, record) }, 2)
    }

    /** Sources in liveOrders have qualified success; missing sources did not succeed. */
    List<AmazonOrder> assemble(Map<String, List<AmazonOrder>> liveOrders, List<Map> liveEvents,
                               boolean paymentsSucceeded, Map<String, String> cancellations,
                               Set<String> enabledSources, boolean bothPythonPartsSucceeded,
                               List<AmazonOrder> unqualifiedOrders = [], List<Map> liveObservations = []) {
        Instant now = clock.instant()
        String observed = now.toString()
        Map incomingOrders = [:]
        liveOrders.each { source, orders ->
            try { incomingOrders.putAll(AmazonCacheRecords.orders(source, orders, now)) }
            catch (Exception ignored) { LOG.warn('Amazon order facts could not be cached; retaining live records') }
        }
        Map invalidated = [:]
        cancellations.each { id, date ->
            incomingOrders[cancellationKey(id)] = [source_date:date, observed_at:observed,
                payload:[source:'python', kind:'cancellation', order_id:id]]
            enabledSources.each { source -> invalidated[AmazonCacheRecords.purchaseKey(source, id)] = observed }
        }
        (liveOrders.python ?: []).findAll { !it.isReturn && it.financialEvidence.purchase_eligible == true && !cancellations.containsKey(it.orderId) }.each {
            invalidated[cancellationKey(it.orderId)] = observed
        }
        Map retainedOrders = ordersFile.assemble(incomingOrders, config.isDryRun(), invalidated)

        Map incomingPayments = null
        boolean paymentsProjected = false
        if (paymentsSucceeded) {
            try {
                incomingPayments = AmazonCacheRecords.payments('python', liveEvents, now)
                paymentsProjected = true
            } catch (Exception ignored) { LOG.warn('Amazon payment facts could not be cached; retaining live records') }
        }
        if (bothPythonPartsSucceeded && paymentsProjected) {
            (liveOrders.python ?: []).findAll { it.financialEvidence.payments_complete == true }.each { order ->
                Map members = incomingPayments.findAll { key, value -> value.payload.kind == 'payment' && value.payload.observations.any { it.order_id == order.orderId } }
                List orderEvents = liveEvents.findAll { it.order_id == order.orderId }
                if (members && members.values().every { record -> record.payload.observations.every { it.order_id == order.orderId } } &&
                    members.values().sum { it.payload.observations.size() } == orderEvents.size()) {
                    incomingPayments[ledgerKey(order.orderId)] = [source_date:members.values()*.source_date.min(), observed_at:observed,
                        payload:[source:'python', kind:'ledger', order_id:order.orderId,
                            order_fingerprint:ItemClassificationService.fingerprint(AmazonCacheCodec.order(order)),
                            members:members.collectEntries { key, value -> [(key):ItemClassificationService.fingerprint(value.payload.observations)] }]]
                }
            }
        }
        if (liveObservations) {
            incomingPayments = (incomingPayments ?: [:]) + AmazonCacheRecords.observations(liveObservations, now)
        }
        Map retainedPayments = config.isAmazonTransactionEvidenceEnabled() ?
            paymentsFile.assemble(incomingPayments, config.isDryRun()) : [:]
        if (!config.isAmazonTransactionEvidenceEnabled()) paymentsFile.assemble(null, config.isDryRun())
        List<Map> observations = AmazonPaymentObservations.merge(
            AmazonCacheRecords.decodeObservations(retainedPayments.findAll { key, record -> record.payload.kind == 'observation' }), liveObservations)

        Set cancelled = new HashSet(cancellations.keySet())
        retainedOrders.each { key, record ->
            Map p = record.payload instanceof Map ? record.payload as Map : [:]
            if (p?.kind == 'cancellation' && p.source == 'python' && p.order_id instanceof String && key == cancellationKey(p.order_id)) cancelled << p.order_id
        }

        List<AmazonOrder> assembled = []
        Set liveKeys = incomingOrders.keySet()
        assembled.addAll(unqualifiedOrders)
        liveOrders.each { source, values ->
            Set decodedRefunds = [] as Set
            values.each { order ->
                String identity = AmazonCacheRecords.orderKey(source, order)
                def stored = retainedOrders[identity]
                if (order.isReturn && stored?.observed_at == observed) {
                    if (decodedRefunds.add(identity)) assembled.addAll(AmazonCacheRecords.decodeOrders([(identity):stored], source))
                    return
                }
                if (!order.isReturn && stored?.payload?.observations?.any { it.financial?.conflicting_source == true }) {
                    order.financialEvidence.conflicting_source = true
                }
                assembled << order
            }
        }
        enabledSources.each { source ->
            Map records = retainedOrders.findAll { key, value -> value.payload instanceof Map && value.payload.source == source && value.payload.kind in ['purchase', 'refund'] && !liveKeys.contains(key) }
            try {
                List<AmazonOrder> cached = AmazonCacheRecords.decodeOrders(records, source)
                cached.each { if (!it.isReturn && config.isAmazonTransactionEvidenceEnabled()) it.cachePaymentCoverage = false }
                assembled.addAll(cached)
            } catch (Exception ignored) { LOG.warn('Amazon order cache contains invalid records; source unavailable') }
        }
        assembled = assembled.findAll { it.isReturn || !cancelled.contains(it.orderId) }

        Map eventRecords = retainedPayments.findAll { key, value -> value.payload instanceof Map && value.payload.kind == 'payment' && value.payload.source == 'python' && value.payload.observations instanceof List }
        List<Map> events = []
        if (paymentsSucceeded) events.addAll(liveEvents.collect { new LinkedHashMap(it) })
        Map conflictingLive = eventRecords.findAll { key, record -> incomingPayments?.containsKey(key) &&
            record.payload.observations.any { it.competition_reason == 'conflicting_observation' } }
        Set conflictingKeys = conflictingLive.values().collectMany { it.payload.observations }*.key as Set
        events = events.findAll { !conflictingKeys.contains(it.key) }
        events.addAll(AmazonCacheRecords.decodePayments(conflictingLive, 'python'))
        try {
            Map unseen = eventRecords.findAll { key, value -> !incomingPayments?.containsKey(key) }
            events.addAll(AmazonCacheRecords.decodePayments(unseen, 'python'))
        } catch (Exception ignored) { LOG.warn('Amazon payment cache contains invalid records; retained events unavailable') }

        assembled.findAll { !it.isReturn }.each { order ->
            Map ledger = retainedPayments[ledgerKey(order.orderId)]
            Map sourceRecord = retainedOrders[AmazonCacheRecords.purchaseKey('python', order.orderId)]
            Map members = eventRecords.findAll { key, value -> value.payload.observations.any { it.order_id == order.orderId } }
            boolean covered = ledger?.payload?.source == 'python' && ledger.payload.kind == 'ledger' &&
                ledger.payload.order_id == order.orderId && ledger.payload.members instanceof Map && members &&
                ledger.payload.members.keySet() == members.keySet() && sourceRecord?.observed_at == ledger.observed_at &&
                ledger.payload.order_fingerprint == ItemClassificationService.fingerprint(AmazonCacheCodec.order(order)) &&
                members.every { key, value -> value.observed_at == ledger.observed_at &&
                    ledger.payload.members[key] == ItemClassificationService.fingerprint(value.payload.observations) }
            boolean contradicted = events.findAll { it.order_id == order.orderId }.any { event ->
                observations.any { row -> AmazonPaymentObservations.conflicts(row, event) &&
                    !events.any { it.order_id == order.orderId && it.complete == true && it.competition_only != true &&
                        AmazonPaymentObservations.corroborates(row, it) } }
            }
            if (contradicted) covered = false
            boolean usedCache = order.cachePaymentCoverage == false ||
                contradicted ||
                (config.isAmazonTransactionEvidenceEnabled() && !bothPythonPartsSucceeded) ||
                members.any { key, value -> !incomingPayments?.containsKey(key) }
            if (usedCache) order.cachePaymentCoverage = covered
            if (covered) order.financialEvidence.payments_complete = true
            else if (usedCache) order.financialEvidence.remove('payments_complete')
        }

        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC)
        LocalDate cutoff = today.minusDays(config.lookBackDays)
        Set historicalPurchases = [] as Set
        assembled.findAll { !it.isReturn && it.orderDate }.each { order ->
            boolean inWindow
            try {
                LocalDate placed = LocalDate.parse(order.orderDate)
                inWindow = !placed.isBefore(cutoff) && !placed.isAfter(today)
            } catch (Exception ignored) { inWindow = false }
            if (!inWindow) {
                historicalPurchases << order.orderId
                order.financialEvidence.purchase_eligible = false
            }
        }
        Set currentPurchaseIds = assembled.findAll { !it.isReturn && it.orderDate &&
            it.financialEvidence.purchase_eligible == true && it.financialEvidence.conflicting_source != true }*.orderId as Set
        Set livePaymentKeys = (paymentsSucceeded ? liveEvents*.key : []) as Set
        events.each { event ->
            if (event.signed_cents instanceof Number && event.signed_cents < 0 && cancelled.contains(event.order_id)) {
                event.competition_only = true
                event.competition_reason = 'cancelled_order'
            } else if (event.signed_cents instanceof Number && event.signed_cents < 0 && historicalPurchases.contains(event.order_id)) {
                event.competition_only = true
                event.competition_reason = 'outside_purchase_scope'
            } else if (event.signed_cents instanceof Number && event.signed_cents < 0 &&
                !livePaymentKeys.contains(event.key) && !currentPurchaseIds.contains(event.order_id)) {
                event.competition_only = true
                event.competition_reason = 'missing_purchase_scope'
            } else if (event.signed_cents instanceof Number && event.signed_cents > 0) {
                try {
                    LocalDate completed = LocalDate.parse(event.date as String)
                    if (completed.isBefore(cutoff) || completed.isAfter(today)) {
                        event.competition_only = true
                        event.competition_reason = 'historical_refund'
                    }
                } catch (Exception ignored) { /* Invalid dates cannot match a bank transaction. */ }
            } else if (event.competition_only == true && event.competition_reason == 'order_traversal_failed') {
                if (currentPurchaseIds.contains(event.order_id)) { event.competition_only = false; event.remove('competition_reason') }
            }
        }
        events.groupBy { it.order_id }.each { id, copies ->
            AmazonOrder existing = assembled.find { !it.isReturn && it.orderId == id }
            if (existing) existing.paymentEvents = (existing.paymentEvents ?: []) + copies
            else assembled << new AmazonOrder(orderId:id, paymentEvents:copies)
        }
        if (observations) assembled << new AmazonOrder(paymentObservations:observations)
        LOG.info('Amazon cache assembly: live_orders={} retained_order_records={} live_payments={} retained_payment_records={} payments_status={}',
            liveOrders.values().sum { it.size() } ?: 0, retainedOrders.size(), liveEvents.size(), eventRecords.size(), paymentsSucceeded ? 'success' : 'unavailable')
        assembled
    }

    private static String cancellationKey(String id) { JSON.writeValueAsString(['python', 'cancellation', id]) }
    private static String ledgerKey(String id) { JSON.writeValueAsString(['python', 'ledger', id]) }
}
