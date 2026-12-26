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
    boolean ordersRequested = true
    boolean paymentsRequested = true

    boolean isLoginRequired() { loginRequired }

    PythonAmazonOrderFetcher(Configuration config, ProcessRunner processRunner = new BoundedProcessRunner()) {
        this.config = config
        this.processRunner = processRunner
    }

    @Override
    List<AmazonOrder> fetchOrders() {
        AmazonRetrievalResult result = fetchOutcomes()
        List<AmazonOrder> records = new ArrayList<>(result.records)
        if (result.observations) records << new AmazonOrder(paymentObservations:result.observations)
        records
    }

    private ProcessResult runBridge() {
        List<String> command = [config.amazonPythonExecutable, '-I', config.amazonPythonBridgeScript,
                                '--config-path', config.amazonPythonConfigPath,
                                '--look-back-days', String.valueOf(config.lookBackDays),
                                '--capture-mode', config.amazonPaymentCaptureMode,
                                '--ledger-failure-limit', String.valueOf(config.amazonLedgerFailureLimit),
                                '--timeout-seconds', String.valueOf(config.amazonPythonTimeoutSeconds)]
        if (!config.amazonPythonIncludeHouseholdOrders) command.add('--account-only')
        if (!ordersRequested) command.add('--skip-orders')
        if (paymentsRequested && config.isAmazonTransactionEvidenceEnabled()) command.add('--transaction-evidence')
        if (paymentsRequested && config.isAmazonTransactionEvidenceEnabled() && config.amazonCacheEnabled && !config.isDryRun()) {
            command.addAll(['--raw-payment-cache', config.amazonJournalFile + '.payments-raw-cache.json',
                            '--cache-retention-days', String.valueOf(config.amazonCacheRetentionDays)])
        }
        processRunner.run(command, Duration.ofSeconds(config.amazonPythonTimeoutSeconds), config.amazonPythonMaxOutputBytes)
    }

    /** Only the negotiated schema and the named exit may carry partial evidence. */
    AmazonRetrievalResult fetchOutcomes() {
        loginRequired = false
        successfulEnvelope = false
        ProcessResult result = runBridge()
        transactionLoadFailure = result.status == ProcessResult.Status.NON_ZERO_EXIT && result.exitCode == 4
        loginRequired = result.status == ProcessResult.Status.NON_ZERO_EXIT && result.exitCode == 3
        boolean requested = paymentsRequested && config.isAmazonTransactionEvidenceEnabled()
        def failed = new AmazonRetrievalResult('failed', requested ? 'failed' : 'not_requested', [])
        logDiagnostics(result.stderr)
        if (!result.success && !transactionLoadFailure) {
            logger.warn('Python Amazon fetch failed ({}, exit {}); no new stdout accepted', result.status, result.exitCode)
            return failed
        }
        decodeEnvelope(result.stdout, transactionLoadFailure)
    }

    private static void logDiagnostics(String stderr) {
        stderr.readLines().take(5000).each { line ->
            if (line.length() > 1024) return
            if (line == 'Amazon raw payment cache unavailable; continuing retrieval without raw recording.') {
                logger.warn(line)
                return
            }
            try {
                Map d = objectMapper.readerFor(Map).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(line)
                if (d.operation == 'ledger_policy') {
                    if (d.keySet() != (['operation','action','reason','attempts','load_failures','limit','qualified_global','cooldown'] as Set) ||
                        !(d.action in ['stop','continue_bounded']) ||
                        !(d.reason in ['failure_budget','load_failure','authentication','rate_limited','source_failure',
                                       'transport_failure','schema_failure','time_budget','page_budget','repeated_cursor',
                                       'missing_cursor','unordered_history']) ||
                        !(d.attempts instanceof Integer) || d.attempts < 1 || d.attempts > 4000 ||
                        !(d.limit instanceof Integer) || d.limit <= 0 ||
                        !(d.load_failures instanceof Integer) || d.load_failures < 0 || d.load_failures > d.limit || d.load_failures > d.attempts ||
                        !(d.qualified_global instanceof Boolean) ||
                        d.cooldown != 'unchanged') return
                    logger.warn('Amazon ledger policy: action={} reason={} attempts={} load_failures={} limit={} qualified_global={} cooldown={}',
                        d.action, d.reason, d.attempts, d.load_failures, d.limit, d.qualified_global, d.cooldown)
                    return
                }
                if (d.operation == 'order_failure') {
                    if (d.keySet() != (['operation','stage','reason','error_kind','status','prior_success'] as Set) ||
                        !(d.stage in ['order_list','order_detail']) || !(d.prior_success instanceof Boolean) ||
                        !(d.reason in ['authentication','rate_limited','source_failure','time_budget','page_budget','repeated_cursor']) ||
                        !(d.error_kind in ['KeyError','TypeError','ValueError','AttributeError','JSONDecodeError','AmazonAuthError',
                            'AmazonAuthRedirectError','LoginRequired','CaptureStopped','ConnectionError','Timeout','HTTPError','RetrievalLimitExceeded','other']) ||
                        (d.status != null && (!(d.status instanceof Integer) || d.status < 100 || d.status > 599))) return
                    logger.warn('Amazon order acquisition failed: stage={} reason={} error={} status={} prior_success={}',
                        d.stage, d.reason, d.error_kind, d.status, d.prior_success)
                    return
                }
                if (d.operation == 'authentication_required') {
                    if (d.keySet() != (['operation','stage','trigger'] as Set) ||
                        !(d.stage in ['unknown','session_login','order_list','order_detail','payment_history','order_payment_ledger']) ||
                        !(d.trigger in ['unknown','interactive_input','browser_challenge','captcha','payment_signin_redirect','signin_redirect','signin_rejected'])) return
                    logger.warn('Amazon authentication required: stage={} trigger={}', d.stage, d.trigger)
                    return
                }
                if (d.operation == 'payment_fields') {
                    if (d.keySet() != (['transport','operation','rows','fields'] as Set) || d.transport != 'requests' ||
                        !(d.rows instanceof Integer) || d.rows < 0 || d.rows > 1000 ||
                        !(d.fields instanceof Map) || d.fields.keySet() != (['date_missing','date_invalid','date_future',
                            'amount_missing','amount_invalid','currency_unknown','currency_unsupported','status_missing',
                            'status_unrecognized','method_missing','method_invalid','digits_missing','digits_invalid',
                            'order_missing','order_multiple'] as Set) ||
                        d.fields.values().any { !(it instanceof Integer) || it < 0 || it > 1000 }) return
                    logger.info('Amazon payment fields: rows={} fields={}', d.rows, d.fields)
                    return
                }
                if (d.keySet() != (['transport','stage','method','status','layout','page_count','validated_rows','rejected_rows','observations','health','stop_reason',
                                   'operation','error_kind','location','structure'] as Set) ||
                    d.transport != 'requests' || d.method != 'POST' || !(d.stage in AmazonPaymentObservations.STAGES) ||
                    !(d.layout in ['unknown','html','json']) || !(d.health in ['loaded','load_failed','auth_required','unavailable']) ||
                    !(d.stop_reason in AmazonPaymentObservations.REASONS + ['continuing']) ||
                    !(d.operation in ['request','response_structure','check_response','load_check','parse_page','embedded_decode',
                                      'embedded_state','embedded_fields','continuation_decode','rows','form_fields']) ||
                    !(d.error_kind in ['none','KeyError','TypeError','ValueError','AttributeError','JSONDecodeError','AmazonAuthError',
                                       'AmazonAuthRedirectError','LoginRequired','TransactionLoadFailure','CaptureStopped','ConnectionError','Timeout','HTTPError','other']) ||
                    !(d.location in ['unknown','signin','signin_redirect','challenge','payments','other']) ||
                    !(d.structure instanceof Map) || d.structure.keySet() != (['form','data','container','rows','signin','password','captcha','alerts'] as Set) ||
                    d.structure.values().any { !(it instanceof Integer) || it < 0 || it > 10000 } ||
                    (d.status != null && (!(d.status instanceof Integer) || d.status < 100 || d.status > 599)) ||
                    ['page_count','validated_rows','rejected_rows','observations'].any { !(d[it] instanceof Integer) || d[it] < 0 || d[it] > 4000000 }) return
                logger.info('Amazon payment request: transport=requests stage={} method=POST status={} layout={} pages={} validated={} rejected={} observations={} health={} reason={} operation={} error={} location={} structure={}',
                    d.stage,d.status,d.layout,d.page_count,d.validated_rows,d.rejected_rows,d.observations,d.health,d.stop_reason,
                    d.operation,d.error_kind,d.location,d.structure)
            } catch (Exception ignored) { /* Never forward arbitrary upstream stderr. */ }
        }
    }

    private AmazonRetrievalResult decodeEnvelope(String output, boolean loadFailure = false) {
        boolean requested = paymentsRequested && config.isAmazonTransactionEvidenceEnabled()
        def failed = new AmazonRetrievalResult('failed', requested ? 'failed' : 'not_requested', [])
        try {
            def root = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(output)
            if (!root?.isObject() || !root.path('schema_version').isIntegralNumber() || root.path('schema_version').intValue() != 4) {
                logger.warn('Amazon bridge version mismatch; deploy the schema-v4 bridge and caller together')
                return failed
            }
            if (root.size() != 7 || !root.path('acquisition').isObject() || !root.path('orders').isArray() || !root.path('outcomes').isObject() || !root.path('cancellations').isArray() ||
                !root.path('payment_capture').isObject() || !root.path('payment_observations').isArray() || root.path('payment_observations').size() > 4000) return failed
            def statuses = root.path('outcomes')
            String ordersStatus = statuses.path('orders').asText('')
            String paymentsStatus = statuses.path('payments').asText('')
            if (!(ordersStatus in (ordersRequested ? ['success', 'partial', 'failed'] : ['skipped'])) ||
                !(paymentsStatus in (requested ? ['success', 'partial', 'failed'] : ['not_requested']))) return failed
            Map acquisition = objectMapper.convertValue(root.path('acquisition'), Map)
            if (acquisition.keySet() != (['orders','payments'] as Set)) return failed
            for (String source : ['orders','payments']) {
                def a = acquisition[source]
                if (!(a instanceof Map) || a.keySet() != (['successful','failure','stage'] as Set) ||
                    !(a.successful instanceof Boolean) ||
                    !(a.failure in ['none','authentication','rate_limited','load_failure','source_failure','transport_failure',
                        'schema_failure','time_budget','page_budget','repeated_cursor','missing_cursor','unordered_history']) ||
                    !(a.stage in (source == 'orders' ? ['not_requested','order_list','order_detail'] : ['not_requested','global','ledger'])) ||
                    (a.stage == 'not_requested' && (a.successful || a.failure != 'none'))) return failed
            }
            if ((!ordersRequested && acquisition.orders.stage != 'not_requested') ||
                (!requested && acquisition.payments.stage != 'not_requested') ||
                (ordersStatus == 'success' && (!acquisition.orders.successful || acquisition.orders.failure != 'none')) ||
                (paymentsStatus == 'success' && acquisition.payments.failure != 'none') ||
                loadFailure != (acquisition.payments.failure == 'load_failure' && acquisition.payments.stage == 'global')) return failed
            Map capture = objectMapper.convertValue(root.path('payment_capture'), Map)
            List<Map> observations = root.path('payment_observations').collect { node ->
                if (!node.isObject()) throw new IllegalArgumentException('Invalid observation')
                AmazonPaymentObservations.validate(objectMapper.convertValue(node, Map))
            }
            validateCapture(capture, observations, paymentsStatus, loadFailure)
            if ((acquisition.payments.successful && capture.page_count == 0) ||
                (capture.page_count > 0 && acquisition.payments.stage == 'not_requested') ||
                (capture.health == 'load_failed') != (acquisition.payments.failure == 'load_failure') ||
                (capture.health == 'auth_required' && acquisition.payments.failure != 'authentication' &&
                    !(acquisition.orders.failure == 'authentication' && acquisition.payments.stage == 'not_requested')) ||
                (acquisition.payments.failure == 'authentication' && capture.health != 'auth_required') ||
                (acquisition.payments.stage == 'ledger' && !capture.terminal_stage.startsWith('order_ledger')) ||
                (acquisition.payments.stage == 'global' && !capture.terminal_stage.startsWith('global')) ||
                (acquisition.payments.failure == 'rate_limited' && capture.health != 'unavailable')) return failed
            observations = AmazonPaymentObservations.merge([], observations)
            boolean partialEvents = paymentsStatus == 'partial'
            Map<String, String> cancellations = [:]
            for (def node : root.path('cancellations')) {
                if (!node.isObject() || node.size() != 2 || !node.path('order_number').isTextual() ||
                    !node.path('order_placed_date').isTextual()) return failed
                String id = node.path('order_number').textValue()
                String date = node.path('order_placed_date').textValue()
                if (!id?.trim() || cancellations.containsKey(id) || !(ordersStatus in ['success','partial'])) return failed
                LocalDate.parse(date)
                cancellations[id] = date
            }
            Map<String, AmazonOrder> orders = [:]
            for (def node : root.path('orders')) {
                if (!node.isObject()) return failed
                PythonBridgeOrder record = objectMapper.treeToValue(node, PythonBridgeOrder)
                AmazonOrder order = record == null ? null : mapOrder(record, orders.size())
                if ((paymentsStatus != 'success' && !partialEvents && record.paymentEvents) ||
                    (paymentsStatus != 'success' && record.financialEvidence?.payments_complete == true &&
                        (!partialEvents || capture.mode != 'history' || acquisition.payments.stage != 'ledger')) ||
                    (record.paymentEvents?.any { !(it instanceof Map) })) return failed
                if (partialEvents && record.paymentEvents?.any { event ->
                    event.order_id != order?.orderId || (event.complete == true && !observations.any { row ->
                        AmazonPaymentObservations.corroborates(row, event)
                    })
                }) return failed
                if (!order) continue
                if (
                    ((ordersStatus in ['failed','skipped'] || cancellations.containsKey(order.orderId)) && order.financialEvidence.purchase_eligible == true)) return failed
                if (orders.containsKey(order.orderId)) {
                    orders[order.orderId].financialEvidence.conflicting_source = true
                    logger.warn('Duplicate Python Amazon order; first record retained without financial authority')
                    continue
                }
                orders[order.orderId] = order
            }
            successfulEnvelope = true
            logger.info('Amazon payment capture: mode={} health={} coverage={} stage={} reason={} pages={} observations={} rejected={}',
                capture.mode,capture.health,capture.coverage,capture.terminal_stage,capture.stop_reason,capture.page_count,observations.size(),capture.rejected_rows)
            loginRequired = acquisition.values().any { it.failure == 'authentication' }
            return new AmazonRetrievalResult(ordersStatus, paymentsStatus, new ArrayList<>(orders.values()), cancellations, observations, capture, acquisition)
        } catch (Exception ignored) {
            logger.warn('Python Amazon bridge returned an invalid outcome envelope')
            return failed
        }
    }

    List<AmazonOrder> mapEnvelope(String output) {
        decodeEnvelope(output).records
    }

    private void validateCapture(Map c, List<Map> observations, String outcome, boolean loadFailure) {
        if (c.keySet() != (['mode','requested_start','requested_end','observed_start','observed_end','page_count',
            'validated_rows','rejected_rows','coverage','order_ledgers_complete','terminal_stage','stop_reason','health'] as Set) ||
            c.mode != config.amazonPaymentCaptureMode || !(c.mode in ['history','first_page']) ||
            !(c.coverage in ['unknown','partial','requested_range','exhausted']) ||
            !(c.health in ['loaded','load_failed','auth_required','unavailable','not_requested']) ||
            !(c.terminal_stage in AmazonPaymentObservations.STAGES + ['not_requested']) || !(c.stop_reason in AmazonPaymentObservations.REASONS) ||
            !(c.order_ledgers_complete instanceof Boolean) ||
            ['page_count','validated_rows','rejected_rows'].any { !(c[it] instanceof Integer) || c[it] < 0 || c[it] > 4000000 } ||
            c.page_count > 4020 || LocalDate.parse(c.requested_start as String).isAfter(LocalDate.parse(c.requested_end as String))) {
            throw new IllegalArgumentException('Invalid capture')
        }
        List dates = observations*.date.findAll { it }
        if (c.observed_start != (dates ? dates.min() : null) || c.observed_end != (dates ? dates.max() : null) ||
            observations.any { it.stop_reason != c.stop_reason } ||
            (observations && c.page_count == 0) ||
            (loadFailure && (c.health != 'load_failed' || c.stop_reason != 'load_failure')) ||
            (outcome != 'not_requested' && (c.health == 'not_requested' || c.terminal_stage == 'not_requested' || c.stop_reason == 'not_requested')) ||
            (outcome != 'success' && c.order_ledgers_complete) ||
            (outcome == 'success' && (c.mode != 'history' || c.health != 'loaded' || c.rejected_rows != 0 ||
                !(c.coverage in ['requested_range','exhausted']) || !(c.stop_reason in ['source_terminal','date_boundary']))) ||
            (outcome == 'not_requested' && (observations || c.health != 'not_requested' || c.page_count != 0 || c.coverage != 'unknown' || c.stop_reason != 'not_requested')) ||
            (outcome == 'failed' && (observations || c.health == 'loaded')) ||
            (outcome == 'partial' && !observations && c.page_count == 0) ||
            (c.mode == 'first_page' && (c.order_ledgers_complete || c.page_count > 1 ||
                !(c.terminal_stage in ['global_bootstrap','not_requested']) || observations.any { it.stages != ['global_bootstrap'] })) ||
            (c.health == 'loaded' && (c.page_count == 0 || c.rejected_rows != 0 || c.coverage == 'unknown' ||
                (outcome == 'partial' && c.mode != 'first_page') || !(c.stop_reason in ['source_terminal','date_boundary','intentional_first_page']))) ||
            (c.health in ['unavailable','load_failed','auth_required'] && (c.order_ledgers_complete || !(c.coverage in ['unknown','partial'])))) {
            throw new IllegalArgumentException('Contradictory capture')
        }
    }

    private AmazonOrder mapOrder(PythonBridgeOrder record, int index) {
        String orderNumber = text(record.orderNumber)
        String orderDate = text(record.orderPlacedDate)
        boolean eventOnly = record.paymentEvents && (!orderDate || record.grandTotal == null)
        if ((record.cancelled && !record.paymentEvents?.any { it.signed_cents > 0 }) || !orderNumber || (!eventOnly && (!orderDate || record.grandTotal == null))) {
            logger.warn('Skipping invalid or cancelled Python Amazon order at index {}', index)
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
            logger.warn('Skipping invalid Python Amazon order at index {}', index)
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
    final List<Map> observations
    final Map capture
    final Map acquisition

    boolean isPaymentsUsable() {
        paymentsStatus in ['success','partial']
    }

    AmazonRetrievalResult(String ordersStatus, String paymentsStatus, List<AmazonOrder> records, Map<String, String> cancellations = [:], List<Map> observations = [], Map capture = [:], Map acquisition = [:]) {
        this.ordersStatus = ordersStatus
        this.paymentsStatus = paymentsStatus
        this.records = records
        this.cancellations = Collections.unmodifiableMap(new LinkedHashMap<>(cancellations))
        this.observations = observations
        this.capture = capture
        this.acquisition = acquisition
    }
}
