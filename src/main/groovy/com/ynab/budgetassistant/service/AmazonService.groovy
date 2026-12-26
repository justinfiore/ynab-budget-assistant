package com.ynab.budgetassistant.service

import com.ynab.budgetassistant.config.Configuration
import com.ynab.budgetassistant.model.AmazonOrder
import com.ynab.budgetassistant.model.AmazonOrderItem
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Clock

/**
 * Service class for handling Amazon order data
 * Supports multiple data sources: email fetching (via AmazonOrderFetcher) and CSV file
 */
class AmazonService {
    private static final Logger logger = LoggerFactory.getLogger(AmazonService.class)
    
    private final Configuration config
    private final AmazonOrderFetcher orderFetcher
    private final AmazonLoadCooldown cooldown
    private final AmazonLoadCooldown ordersCooldown
    private final Clock clock
    boolean enrichmentBlocked
    private boolean cacheOnly
    private boolean csvQualified
    
    AmazonService(Configuration config) {
        this(config, selectOrderFetcher(config))
    }

    AmazonService(Configuration config, AmazonOrderFetcher orderFetcher, AmazonLoadCooldown cooldown = new AmazonLoadCooldown(config), Clock clock = Clock.systemUTC()) {
        this.config = config
        this.orderFetcher = orderFetcher
        this.cooldown = cooldown
        this.clock = clock
        this.ordersCooldown = new AmazonLoadCooldown(config, clock, 'orders')
    }

    boolean shouldSkipAmazon() {
        if (cooldown.state != AmazonLoadCooldown.State.READY) cooldown.shouldSkip()
        if (ordersCooldown.state != AmazonLoadCooldown.State.READY) ordersCooldown.shouldSkip()
        enrichmentBlocked = !config.amazonEnabled || cooldown.state == AmazonLoadCooldown.State.UNSAFE ||
            ordersCooldown.state == AmazonLoadCooldown.State.UNSAFE
        enrichmentBlocked
    }

    private void recordLoadResult(AmazonRetrievalResult result) {
        if (!result.acquisition) {
            logger.warn('Amazon acquisition stage=process reason=invalid_or_fatal_result orders={} payments={}; no qualified live success, source cooldowns unchanged', result.ordersStatus, result.paymentsStatus)
        }
        result.acquisition.each { String source, Map health ->
            AmazonLoadCooldown state = source == 'payments' ? cooldown : ordersCooldown
            logger.info('Amazon acquisition source={} stage={} reason={} successful={}', source, health.stage, health.failure, health.successful)
            if (health.successful) state.recovered()
            if (source == 'payments' && health.stage == 'ledger' && health.failure != 'none') {
                logger.info('Amazon cooldown source=payments stage=ledger reason={}; ledger failure does not increment or extend cooldown', health.failure)
            }
            if ((source == 'payments' && health.stage == 'global' && health.failure == 'load_failure') ||
                (source == 'orders' && !(health.failure in ['none','authentication','rate_limited']))) state.failed()
            else if (!health.successful) logger.info('Amazon cooldown source={} stage={} reason={}; no qualifying reset or failure, cooldown unchanged', source, health.stage, health.failure)
        }
    }
    
    /**
     * Get Amazon orders from the configured data source
     * Priority: Email fetching (if configured) -> CSV file (if configured)
     * Note: Email fetching now includes Subscribe & Save emails automatically
     */
    List<AmazonOrder> getOrders() {
        if (shouldSkipAmazon()) return []
        enrichmentBlocked = true
        List<AmazonOrder> orders = []
        cooldown.locked({
            ordersCooldown.locked({
                enrichmentBlocked = false
                cacheOnly = ordersCooldown.state == AmazonLoadCooldown.State.ACTIVE &&
                    (cooldown.state == AmazonLoadCooldown.State.ACTIVE || !config.isAmazonTransactionEvidenceEnabled())
                orders = fetchOrders(cacheOnly)
            }, true)
        }, true)
        orders
    }

    private List<AmazonOrder> fetchOrders(boolean replayOnly) {
        List<AmazonOrder> allOrders = []
        Map<String, List<AmazonOrder>> qualifiedOrders = [:]
        List<Map> liveEvents = []
        List<Map> observations = []
        Map<String, String> cancelledOrders = [:]
        boolean paymentsSucceeded = false
        boolean ordersSucceeded = false
        boolean fullCoverage = false
        boolean stopFetching = false
        Set<String> enabledSources = [] as Set
        boolean hasCsvConfig = config.amazonCsvFilePath
        if (orderFetcher instanceof PythonAmazonOrderFetcher) enabledSources << 'python'
        else if (orderFetcher) enabledSources << 'email'
        if (hasCsvConfig) enabledSources << 'csv'
        if (config.amazonRefundEmailEvidenceEnabled) enabledSources << 'email'
        boolean ordersReady = ordersCooldown.state == AmazonLoadCooldown.State.READY
        if (!ordersReady) logger.info('Amazon acquisition source=orders skipped reason=cooldown; order fetchers, CSV, refund email and detail backfill skipped; cache replay continues')
        if (cooldown.state != AmazonLoadCooldown.State.READY) logger.info('Amazon acquisition source=payments skipped reason=cooldown; cache replay continues')

        if (!replayOnly && ordersReady && !orderFetcher && !hasCsvConfig) {
            throw new IllegalStateException(
                "Neither a configured Amazon order fetcher nor CSV file path is available."
            )
        }

        if (!replayOnly && orderFetcher && (ordersReady || orderFetcher instanceof PythonAmazonOrderFetcher)) {
            logger.info("Attempting to fetch Amazon orders using ${orderFetcher.class.simpleName}...")
            if (orderFetcher instanceof PythonAmazonOrderFetcher) {
                orderFetcher.ordersRequested = ordersCooldown.state == AmazonLoadCooldown.State.READY
                orderFetcher.paymentsRequested = cooldown.state == AmazonLoadCooldown.State.READY
                AmazonRetrievalResult result = orderFetcher.fetchOutcomes()
                logger.info('Amazon source outcomes: source=python orders={} payments={}', result.ordersStatus, result.paymentsStatus)
                cancelledOrders.putAll(result.cancellations)
                recordLoadResult(result)
                stopFetching = orderFetcher.loginRequired
                ordersSucceeded = result.ordersStatus in ['success','partial']
                paymentsSucceeded = result.paymentsUsable
                fullCoverage = result.ordersStatus == 'success' && result.paymentsStatus == 'success'
                observations.addAll(result.observations)
                if (paymentsSucceeded) liveEvents.addAll(result.records.collectMany { it.paymentEvents ?: [] })
                if (ordersSucceeded) {
                    List<AmazonOrder> fetched = result.records.findAll { it.orderDate && it.knownTotalAmount != null }
                    fetched.each { it.paymentEvents = [] }
                    qualifiedOrders.python = fetched
                }
            } else {
                List<AmazonOrder> fetched = orderFetcher.fetchOrders()
                logger.info('Amazon source outcome: source=email orders={}', orderFetcher instanceof EmailAmazonOrderFetcher && orderFetcher.retrievalQualified ? 'success' : 'unqualified')
                if (orderFetcher instanceof EmailAmazonOrderFetcher && orderFetcher.retrievalQualified) qualifiedOrders.email = fetched
                else allOrders.addAll(fetched)
            }
        }

        if (!replayOnly && ordersCooldown.state == AmazonLoadCooldown.State.READY && hasCsvConfig) {
            logger.info("Loading orders from CSV file: ${config.amazonCsvFilePath}")
            List<AmazonOrder> csvOrders = getOrdersFromCsv()
            logger.info('Amazon source outcome: source=csv orders={}', csvQualified ? 'success' : 'unqualified')
            if (csvQualified) qualifiedOrders.csv = csvOrders
            else allOrders.addAll(csvOrders)
        }

        if (!replayOnly && !stopFetching && cooldown.state == AmazonLoadCooldown.State.READY && config.isAmazonTransactionEvidenceEnabled() && !(orderFetcher instanceof PythonAmazonOrderFetcher)) {
            try {
                def evidenceFetcher = new PythonAmazonOrderFetcher(config)
                evidenceFetcher.ordersRequested = ordersCooldown.state == AmazonLoadCooldown.State.READY
                AmazonRetrievalResult result = evidenceFetcher.fetchOutcomes()
                cancelledOrders.putAll(result.cancellations)
                recordLoadResult(result)
                stopFetching = evidenceFetcher.loginRequired
                paymentsSucceeded = result.paymentsUsable
                observations.addAll(result.observations)
                if (paymentsSucceeded) liveEvents.addAll(result.records.collectMany { it.paymentEvents ?: [] })
            } catch (Exception ignored) { logger.warn('Supplemental Amazon payment evidence unavailable; category writes require independent association') }
        }
        if (!replayOnly && !stopFetching && ordersCooldown.state == AmazonLoadCooldown.State.READY && config.amazonRefundEmailEvidenceEnabled && !(orderFetcher instanceof EmailAmazonOrderFetcher)) {
            try {
                def email = new EmailAmazonOrderFetcher(config)
                def refunds = email.fetchOrders().findAll { it.isReturn }
                if (email.retrievalQualified) qualifiedOrders.email = refunds
                else allOrders.addAll(refunds)
            }
            catch (Exception ignored) { logger.warn('Supplemental refund email unavailable; no inferred refund item amounts') }
        }

        if (config.amazonCacheEnabled) {
            allOrders = new AmazonRetrievalCache(config, clock).assemble(qualifiedOrders, liveEvents, paymentsSucceeded,
                cancelledOrders, enabledSources, fullCoverage, allOrders, observations)
        } else {
            allOrders.addAll(qualifiedOrders.values().flatten() as List<AmazonOrder>)
            liveEvents.groupBy { it.order_id }.each { id, events -> allOrders << new AmazonOrder(orderId:id, paymentEvents:events) }
            if (observations) allOrders << new AmazonOrder(paymentObservations:observations)
        }
        allOrders = allOrders.collectMany { order ->
            if (order.isReturn || !cancelledOrders.containsKey(order.orderId)) return [order]
            if (!order.paymentEvents) return []
            List<Map> events = order.paymentEvents.collect { event ->
                Map copy = new LinkedHashMap(event)
                if (copy.signed_cents instanceof Number && copy.signed_cents < 0) {
                    copy.competition_only = true
                    copy.competition_reason = 'cancelled_order'
                }
                copy
            }
            [new AmazonOrder(orderId:order.orderId, paymentEvents:events)]
        }
        
        logger.info("Total orders loaded: ${allOrders.size()}")
        return allOrders
    }

    boolean isLoginRequired() {
        !cacheOnly && orderFetcher instanceof PythonAmazonOrderFetcher && orderFetcher.isLoginRequired()
    }

    private static AmazonOrderFetcher selectOrderFetcher(Configuration config) {
        String mode = config.amazonOrderFetcher ?: Configuration.AMAZON_FETCHER_EMAIL
        if (mode == Configuration.AMAZON_FETCHER_PYTHON) return new PythonAmazonOrderFetcher(config)
        if (config.amazonEmail && config.amazonEmailPassword) return new EmailAmazonOrderFetcher(config)
        return null
    }
    
    /**
     * Get Amazon orders from CSV file
     * You can export your Amazon order history as CSV from:
     * Amazon.com -> Your Account -> Your Orders -> Download order reports
     */
    private List<AmazonOrder> getOrdersFromCsv() {
        csvQualified = false
        try {
            File csvFile = new File(config.amazonCsvFilePath)
            if (!csvFile.exists()) {
                logger.warn("Amazon CSV file not found: ${config.amazonCsvFilePath}")
                logger.info("Please export your Amazon order history as CSV and update the config file")
                return []
            }
            
            List<AmazonOrder> orders = []
            Map<String, AmazonOrder> orderMap = [:]
            csvQualified = true
            boolean headerSeen = false
            
            // Read CSV file
            csvFile.eachLine { line, lineNumber ->
                if (lineNumber == 1) {
                    headerSeen = parseCsvLine(line)*.trim() == ['Order ID','Order Date','Title','Price','Quantity']
                    if (!headerSeen) csvQualified = false
                    return
                }
                
                def fields = parseCsvLine(line)
                if (fields.size() < 5) {
                    csvQualified = false
                    logger.warn("Skipping invalid CSV line ${lineNumber}")
                    return
                }
                
                try {
                    String orderId = fields[0]?.trim()
                    String orderDate = fields[1]?.trim()
                    String title = fields[2]?.trim()
                    String priceStr = fields[3]?.trim()
                    String quantityStr = fields[4]?.trim()
                    
                    if (!orderId || !orderDate) {
                        csvQualified = false
                        return
                    }
                    try {
                        java.time.LocalDate.parse(orderDate)
                        if (!(priceStr ==~ /-?\$?\d+(?:,\d{3})*(?:\.\d{1,2})?(?: USD)?/)) throw new IllegalArgumentException('price')
                        if (!quantityStr || Integer.parseInt(quantityStr) <= 0) throw new IllegalArgumentException('quantity')
                        if (orderMap[orderId] && orderMap[orderId].orderDate != orderDate) throw new IllegalArgumentException('date')
                    } catch (Exception ignored) { csvQualified = false }
                    
                    // Parse price and quantity
                    BigDecimal price = parsePrice(priceStr)
                    int quantity = parseQuantity(quantityStr)
                    
                    // Create or get existing order
                    AmazonOrder order = orderMap.get(orderId)
                    if (!order) {
                        order = new AmazonOrder()
                        order.orderId = orderId
                        order.orderDate = orderDate
                        order.totalAmount = 0
                        orderMap[orderId] = order
                        orders.add(order)
                    }
                    
                    // Create order item
                    AmazonOrderItem item = new AmazonOrderItem()
                    item.title = title
                    item.price = price
                    item.quantity = quantity
                    
                    order.addItem(item)
                    order.totalAmount += item.getTotalPrice()
                    
                } catch (Exception e) {
                    csvQualified = false
                    logger.warn("Error parsing CSV line ${lineNumber}")
                }
            }
            csvQualified = csvQualified && headerSeen
            
            logger.info("Successfully loaded ${orders.size()} Amazon orders from CSV")
            return orders
            
        } catch (Exception e) {
            csvQualified = false
            logger.error("Error loading Amazon orders from CSV", e)
            return []
        }
    }
    
    /**
     * Parse a CSV line, handling quoted fields
     */
    private List<String> parseCsvLine(String line) {
        List<String> fields = []
        StringBuilder currentField = new StringBuilder()
        boolean inQuotes = false
        
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i)
            
            if (c == '"') {
                inQuotes = !inQuotes
            } else if (c == ',' && !inQuotes) {
                fields.add(currentField.toString())
                currentField = new StringBuilder()
            } else {
                currentField.append(c)
            }
        }
        
        // Add the last field
        fields.add(currentField.toString())
        
        return fields
    }
    
    /**
     * Parse price string to BigDecimal
     */
    private BigDecimal parsePrice(String priceStr) {
        if (!priceStr) return 0
        
        // Remove currency symbols and commas
        String cleanPrice = priceStr.replaceAll(/[^\d.-]/, '')
        
        try {
            return new BigDecimal(cleanPrice)
        } catch (NumberFormatException e) {
            logger.warn("Could not parse price: ${priceStr}")
            return 0
        }
    }
    
    /**
     * Parse quantity string to int
     */
    private int parseQuantity(String quantityStr) {
        if (!quantityStr) return 1
        
        try {
            return Integer.parseInt(quantityStr.trim())
        } catch (NumberFormatException e) {
            logger.warn("Could not parse quantity: ${quantityStr}")
            return 1
        }
    }
    
    /**
     * Create a sample CSV file for testing
     */
    void createSampleCsvFile() {
        try {
            File csvFile = new File(config.amazonCsvFilePath)
            csvFile.parentFile?.mkdirs()
            
            csvFile.text = """Order ID,Order Date,Title,Price,Quantity
123-4567890-1234567,2024-01-15,Wireless Bluetooth Headphones,29.99,1
123-4567890-1234567,2024-01-15,USB-C Charging Cable,12.99,2
123-4567890-2345678,2024-01-20,Kindle Paperwhite,139.99,1
123-4567890-3456789,2024-01-25,Amazon Echo Dot,49.99,1
123-4567890-3456789,2024-01-25,Smart Light Bulb Pack,24.99,1"""
            
            logger.info("Created sample CSV file: ${config.amazonCsvFilePath}")
            
        } catch (Exception e) {
            logger.error("Error creating sample CSV file", e)
        }
    }
}
