package com.ynab.budgetassistant.service

import com.ynab.budgetassistant.config.Configuration
import com.ynab.budgetassistant.model.AmazonOrder
import com.ynab.budgetassistant.model.AmazonOrderItem
import spock.lang.Specification
import spock.lang.Unroll
import spock.lang.TempDir

/**
 * Test class for the AmazonService service
 */
class AmazonService_UT extends Specification {

    @TempDir
    File tempFolder
    
    Configuration mockConfig
    File csvFile
    
    def setup() {
        mockConfig = Mock(Configuration)
        
        // Create a temporary CSV file for testing
        csvFile = new File(tempFolder, "amazon_orders.csv")
        csvFile.createNewFile()
    }
    
    def "getOrders should throw exception when neither email nor CSV is configured"() {
        given: "no email or CSV configuration"
        def amazonService = new AmazonService(new Configuration(amazonJournalFile:new File(tempFolder, 'journal.json').path))
        
        when: "getOrders is called"
        amazonService.getOrders()
        
        then: "an IllegalStateException should be thrown"
        thrown(IllegalStateException)
    }
    
    def "parseCsvLine should handle quoted fields correctly"() {
        given: "a CSV line with quoted fields"
        def amazonService = new AmazonService(mockConfig)
        def line = '123-456,"Item with, comma",29.99,1'
        
        when: "parseCsvLine is called directly with reflection"
        def method = AmazonService.getDeclaredMethod("parseCsvLine", String.class)
        method.setAccessible(true)
        def result = method.invoke(amazonService, line)
        
        then: "correct parsing should occur"
        result == ['123-456', 'Item with, comma', '29.99', '1']
    }
    
    @Unroll
    def "parsePrice should handle various price formats"() {
        given: "a test AmazonService"
        def amazonService = new AmazonService(mockConfig)
        
        when: "parsePrice is called with reflection"
        def method = AmazonService.getDeclaredMethod("parsePrice", String.class)
        method.setAccessible(true)
        def result = method.invoke(amazonService, [input] as Object[])
        
        then: "parsePrice returns correct value"
        result == expected
        
        where:
        input       | expected
        '29.99'     | 29.99
        '$29.99'    | 29.99
        '29.99 USD' | 29.99
        '1,299.99'  | 1299.99
        ''          | 0
        null        | 0
    }
    
    @Unroll
    def "parseQuantity should handle various quantity formats"() {
        given: "a test AmazonService"
        def amazonService = new AmazonService(mockConfig)
        
        when: "parseQuantity is called with reflection"
        def method = AmazonService.getDeclaredMethod("parseQuantity", String.class)
        method.setAccessible(true)
        def result = method.invoke(amazonService, [input] as Object[])
        
        then: "parseQuantity returns correct value"
        result == expected
        
        where:
        input  | expected
        '1'    | 1
        '10'   | 10
        ' 5 '  | 5
        ''     | 1
        null   | 1
        'abc'  | 1  // Should default to 1 for invalid input
    }
    
    def "createSampleCsvFile should create a valid CSV file"() {
        given: "a test AmazonService"
        def amazonService = new AmazonService(mockConfig)
        mockConfig.getAmazonCsvFilePath() >> csvFile.absolutePath
        
        when: "createSampleCsvFile is called"
        amazonService.createSampleCsvFile()
        
        then: "a valid CSV file should be created"
        csvFile.exists()
        csvFile.text.contains("Order ID,Order Date,Title,Price,Quantity")
        csvFile.text.contains("123-4567890-1234567")
    }
    
    def 'dormant supplemental runtime launches nothing and explicit opt-in supplies events without replacing purchase evidence'() {
        given:
        GroovyMock(PythonAmazonOrderFetcher,global:true)
        def original = new AmazonOrder(orderId:'113-8849250-2919462',totalAmount:20G)
        def purchaseSource = Stub(AmazonOrderFetcher) { fetchOrders() >> [original] }
        def event = [key:'event',order_id:original.orderId,date:'2026-12-09',signed_cents:-2000]
        def supplemental = Stub(PythonAmazonOrderFetcher) {
            fetchOutcomes() >> new AmazonRetrievalResult('success', 'success', [new AmazonOrder(orderId:original.orderId,totalAmount:999G,
                financialEvidence:[complete:true],paymentEvents:[event])])
        }
        def config = new Configuration(amazonPythonExecutable:'dormant-python',amazonPythonConfigPath:'dormant-session',
            amazonTransactionEvidenceEnabled:enabled,amazonJournalFile:new File(tempFolder, 'journal.json').path)

        when:
        def result = new AmazonService(config,purchaseSource).getOrders()

        then:
        (enabled ? 1 : 0) * new PythonAmazonOrderFetcher(config) >> supplemental
        result.size() == 1
        result[0].totalAmount == 20G
        !result[0].financialEvidence
        result[0].paymentEvents == (enabled ? [event] : [])

        where:
        enabled << [false,true]
    }

    def 'CSV replay requires qualified source dates prices quantities and header'() {
        given:
        csvFile.text = header + '\n' + row
        def clock = java.time.Clock.fixed(java.time.Instant.parse('2026-12-14T12:00:00Z'), java.time.ZoneOffset.UTC)
        def config = new Configuration(amazonCsvFilePath:csvFile.path,
            amazonJournalFile:new File(tempFolder, 'journal.json').path)
        def first = new AmazonService(config, null, new AmazonLoadCooldown(config, clock), clock)

        when:
        def live = first.getOrders()
        new AmazonLoadCooldown(config, clock).failed()
        csvFile.delete()
        def replay = new AmazonService(config, null, new AmazonLoadCooldown(config, clock), clock).getOrders()

        then:
        live.size() == 1
        replay*.orderId == (qualified ? ['order'] : [])
        if (qualified) assert replay[0].totalAmount == 24.68G

        where:
        header                                      | row                                  | qualified
        'Order ID,Order Date,Title,Price,Quantity'    | 'order,2026-12-12,Widget,12.34,2'      | true
        'Order ID,Order Date,Title,Price,Quantity'    | 'order,not-a-date,Widget,12.34,2'      | false
        'Order ID,Order Date,Title,Price,Quantity'    | 'order,2026-12-12,Widget,unknown,2'    | false
        'Order ID,Order Date,Title,Price,Quantity'    | 'order,2026-12-12,Widget,12.34,'       | false
        'Order ID,Order Date,Title,Price,Quantity'    | 'order,2026-12-12,Widget,12.34,0'      | false
        'unrecognized header'                       | 'order,2026-12-12,Widget,12.34,2'      | false
    }

    // Helper method to create a test CSV file
    private void createTestCsvFile(File file) {
        file.text = """Order ID,Order Date,Title,Price,Quantity
123-4567890-1234567,2024-01-15,Wireless Headphones,29.99,1
123-4567890-1234567,2024-01-15,USB Cable,12.99,2
123-4567890-2345678,2024-01-20,Kindle Paperwhite,139.99,1"""
    }
}
