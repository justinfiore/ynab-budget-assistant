package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.ynab.budgetassistant.config.Configuration
import com.ynab.budgetassistant.model.AmazonOrder
import com.ynab.budgetassistant.model.AmazonOrderItem
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.time.Duration
import java.time.LocalDate

class PythonAmazonOrderFetcher implements AmazonOrderFetcher {
    private static final Logger logger = LoggerFactory.getLogger(PythonAmazonOrderFetcher.class)
    private static final ObjectMapper objectMapper = new ObjectMapper()

    private final Configuration config
    private final ProcessRunner processRunner
    private boolean loginRequired
    boolean transactionLoadFailure
    boolean successfulEnvelope

    boolean isLoginRequired() { loginRequired }

    PythonAmazonOrderFetcher(Configuration config, ProcessRunner processRunner = new BoundedProcessRunner()) {
        this.config = config
        this.processRunner = processRunner
    }

    @Override
    List<AmazonOrder> fetchOrders() {
        loginRequired = false
        transactionLoadFailure = false
        successfulEnvelope = false
        ProcessResult result = runBridge(false)
        if (!result.success) {
            transactionLoadFailure = result.status == ProcessResult.Status.NON_ZERO_EXIT && result.exitCode == 4
            loginRequired = result.status == ProcessResult.Status.NON_ZERO_EXIT && result.exitCode == 3
            if (loginRequired) logger.warn('Amazon login required; run the configured bridge with --login and --config-path')
            else logger.warn("Python Amazon fetch failed (${result.status}, exit ${result.exitCode}); check runtime configuration and Amazon availability")
            return []
        }
        return mapEnvelope(result.stdout)
    }

    private ProcessResult runBridge(boolean outcomes) {
        List<String> command = [config.amazonPythonExecutable, '-I', config.amazonPythonBridgeScript,
                                '--config-path', config.amazonPythonConfigPath,
                                '--look-back-days', String.valueOf(config.lookBackDays)]
        if (!config.amazonPythonIncludeHouseholdOrders) command.add('--account-only')
        if (config.isAmazonTransactionEvidenceEnabled()) command.add('--transaction-evidence')
        if (outcomes) command.add('--outcomes-v2')
        processRunner.run(command, Duration.ofSeconds(config.amazonPythonTimeoutSeconds), config.amazonPythonMaxOutputBytes)
    }

    /** Only the negotiated schema and the named exit may carry partial evidence. */
    AmazonRetrievalResult fetchOutcomes() {
        loginRequired = false
        successfulEnvelope = false
        ProcessResult result = runBridge(true)
        transactionLoadFailure = result.status == ProcessResult.Status.NON_ZERO_EXIT && result.exitCode == 4
        loginRequired = result.status == ProcessResult.Status.NON_ZERO_EXIT && result.exitCode == 3
        boolean requested = config.isAmazonTransactionEvidenceEnabled()
        def failed = new AmazonRetrievalResult('failed', requested ? 'failed' : 'not_requested', [])
        if (!result.success && !transactionLoadFailure) return failed
        try {
            def root = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(result.stdout)
            if (!root?.isObject() || !root.path('schema_version').isIntegralNumber() || root.path('schema_version').intValue() != 2 ||
                !root.path('orders').isArray() || !root.path('outcomes').isObject() || !root.path('cancellations').isArray()) return failed
            def statuses = root.path('outcomes')
            String ordersStatus = statuses.path('orders').asText('')
            String paymentsStatus = statuses.path('payments').asText('')
            if (!(ordersStatus in ['success', 'failed']) ||
                !(paymentsStatus in (requested ? ['success', 'failed'] : ['not_requested'])) ||
                (transactionLoadFailure && paymentsStatus != 'failed')) return failed
            Map<String, String> cancellations = [:]
            for (def node : root.path('cancellations')) {
                if (!node.isObject() || node.size() != 2 || !node.path('order_number').isTextual() ||
                    !node.path('order_placed_date').isTextual()) return failed
                String id = node.path('order_number').textValue()
                String date = node.path('order_placed_date').textValue()
                if (!id?.trim() || cancellations.containsKey(id) || ordersStatus != 'success') return failed
                LocalDate.parse(date)
                cancellations[id] = date
            }
            Map<String, AmazonOrder> orders = [:]
            for (def node : root.path('orders')) {
                if (!node.isObject() || !node.path('financial_evidence').isObject() || !node.path('payment_events').isArray()) return failed
                PythonBridgeOrder record = objectMapper.treeToValue(node, PythonBridgeOrder)
                AmazonOrder order = record == null ? null : mapOrder(record, orders.size())
                if (!order || orders.containsKey(order.orderId) ||
                    (paymentsStatus != 'success' && (order.paymentEvents || order.financialEvidence.payments_complete == true)) ||
                    ((ordersStatus == 'failed' || cancellations.containsKey(order.orderId)) && order.financialEvidence.purchase_eligible == true)) return failed
                orders[order.orderId] = order
            }
            successfulEnvelope = true
            return new AmazonRetrievalResult(ordersStatus, paymentsStatus, new ArrayList<>(orders.values()), cancellations)
        } catch (Exception ignored) {
            logger.warn('Python Amazon bridge returned an invalid outcome envelope')
            return failed
        }
    }

    List<AmazonOrder> mapEnvelope(String output) {
        try {
            PythonBridgeEnvelope envelope = objectMapper.readValue(output, PythonBridgeEnvelope)
            if (envelope == null || envelope.schemaVersion != 1 || envelope.orders == null) {
                logger.error('Python Amazon bridge returned an unsupported or malformed schema-v1 envelope')
                return []
            }
            Map<String, AmazonOrder> orders = new LinkedHashMap<>()
            envelope.orders.eachWithIndex { PythonBridgeOrder record, int index ->
                AmazonOrder order = mapOrder(record, index)
                if (order != null) {
                    if (orders.containsKey(order.orderId)) logger.warn("Skipping duplicate Python Amazon order ${order.orderId}")
                    else orders[order.orderId] = order
                }
            }
            successfulEnvelope = true
            return new ArrayList<>(orders.values())
        } catch (Exception e) {
            logger.error('Unable to parse Python Amazon bridge output; expected a schema-v1 orders envelope')
            return []
        }
    }

    private AmazonOrder mapOrder(PythonBridgeOrder record, int index) {
        String orderNumber = text(record.orderNumber)
        String orderDate = text(record.orderPlacedDate)
        boolean eventOnly = record.paymentEvents && (!orderDate || record.grandTotal == null)
        if ((record.cancelled && !record.paymentEvents?.any { it.signed_cents > 0 }) || !orderNumber || (!eventOnly && (!orderDate || record.grandTotal == null))) {
            logger.warn("Skipping invalid or cancelled Python Amazon order at index ${index}${orderNumber ? " (${orderNumber})" : ''}")
            return null
        }
        try {
            if (orderDate) LocalDate.parse(orderDate)
            BigDecimal total = record.grandTotal
            if (total != null && (total < 0 || (total == 0 && !record.financialEvidence && !record.paymentEvents))) throw new IllegalArgumentException('grand_total must be positive without evidence')
            AmazonOrder order = new AmazonOrder(orderId: orderNumber, orderDate: orderDate, totalAmount: total?.negate(), isReturn: false)
            order.financialEvidence = record.financialEvidence ?: [:]
            order.paymentEvents = record.paymentEvents ?: []
            String payment = text(record.paymentMethod)
            String lastFour = text(record.paymentMethodLast4)
            order.paymentMethod = payment && lastFour ? "${payment} (${lastFour})" : payment
            // Matching requires a product title; retain the order and use its
            // empty-items fallback if upstream supplied no usable item names.
            record.items?.findAll { it != null && text(it.title) }?.each { PythonBridgeItem item -> order.addItem(mapItem(item)) }
            return order
        } catch (Exception e) {
            logger.warn("Skipping invalid Python Amazon order at index ${index}${orderNumber ? " (${orderNumber})" : ''}")
            return null
        }
    }

    private static AmazonOrderItem mapItem(PythonBridgeItem item) {
        new AmazonOrderItem(title: text(item.title), asin: text(item.asin), price: item.price,
            quantity: item.quantity != null && item.quantity > 0 ? item.quantity : 1)
    }

    private static String text(String value) {
        value?.trim() ?: null
    }

}

/** Records carry only the evidence qualified by each corresponding outcome. */
class AmazonRetrievalResult {
    final String ordersStatus
    final String paymentsStatus
    final List<AmazonOrder> records
    final Map<String, String> cancellations

    AmazonRetrievalResult(String ordersStatus, String paymentsStatus, List<AmazonOrder> records, Map<String, String> cancellations = [:]) {
        this.ordersStatus = ordersStatus
        this.paymentsStatus = paymentsStatus
        this.records = records
        this.cancellations = Collections.unmodifiableMap(new LinkedHashMap<>(cancellations))
    }
}
