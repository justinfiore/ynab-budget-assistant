package com.ynab.budgetassistant.config

import spock.lang.Specification
import spock.lang.TempDir

/**
 * Test class for the Configuration class
 */
class Configuration_UT extends Specification {
    @TempDir File tempDir

    def 'payment capture accepts only history or first_page and defaults to history'() {
        given:
        Map input = [schema_version:2, budget:[ynab:[api_key:'fixture',budget_id:'budget']], runtime:[:],
            retailers:[amazon:[transaction_evidence:settings],walmart:[:],sheetz:[:]]]
        File file = new File(tempDir,'capture.yml')
        file.text = new org.yaml.snakeyaml.Yaml().dump(input)

        when:
        def config = new Configuration()
        config.loadConfiguration(file)

        then:
        config.amazonPaymentCaptureMode == expected

        where:
        settings | expected
        [:] | 'history'
        [capture_mode:'history'] | 'history'
        [capture_mode:'first_page'] | 'first_page'
    }

    def 'unknown or null payment capture mode fails validation'() {
        when:
        ConfigSchema.validate([schema_version:2,budget:[ynab:[:]],runtime:[:],retailers:[amazon:[transaction_evidence:[capture_mode:mode]]]],'fixture')

        then:
        thrown(IllegalArgumentException)

        where:
        mode << ['browser','',null,42]
    }

    def 'ledger failure limit defaults to five and accepts positive integers'() {
        given:
        File file = new File(tempDir, 'ledger.yml')
        file.text = new org.yaml.snakeyaml.Yaml().dump([schema_version:2,
            budget:[ynab:[api_key:'fixture-secret',budget_id:'budget']],runtime:[:],
            retailers:[amazon:[transaction_evidence:settings],walmart:[:],sheetz:[:]]])

        when:
        def config = new Configuration()
        config.loadConfiguration(file)

        then:
        config.amazonLedgerFailureLimit == expected

        where:
        settings | expected
        [:] | 5
        [ledger_failure_limit:1] | 1
        [ledger_failure_limit:30] | 30
    }

    def 'invalid ledger failure limits fail schema validation'() {
        when:
        ConfigSchema.validate([schema_version:2,budget:[ynab:[:]],runtime:[:],
            retailers:[amazon:[transaction_evidence:[ledger_failure_limit:limit]]]], 'fixture')

        then:
        thrown(IllegalArgumentException)

        where:
        limit << [0,-1,1.5,'30',true,null,2147483648L]
    }

    def 'Amazon cache settings use defaults and accept explicit values'() {
        given:
        File file = new File(tempDir, 'cache.yml')
        file.text = new org.yaml.snakeyaml.Yaml().dump([schema_version:2,
            budget:[ynab:[api_key:'fixture-secret', budget_id:'budget']], runtime:[:],
            retailers:[amazon:settings, walmart:[:], sheetz:[:]]])

        when:
        def config = new Configuration()
        config.loadConfiguration(file)

        then:
        config.amazonCacheEnabled == enabled
        config.amazonCacheRetentionDays == days

        where:
        settings                            | enabled | days
        [:]                                 | true    | 10
        [cache:[enabled:false, retention_days:3]] | false | 3
    }

    def 'Amazon cache rejects invalid explicit settings without disclosing values'() {
        given:
        Map input = [schema_version:2, budget:[ynab:[api_key:'fixture-secret',budget_id:'budget']], runtime:[:],
            retailers:[amazon:[cache:[(key):value]],walmart:[:],sheetz:[:]]]

        when:
        ConfigSchema.validate(input, 'fixture.yml')

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains('retailers.amazon.cache.' + key)
        !error.message.contains('fixture-secret')

        where:
        [key, value] << ([null, 0, -1, 1.5G, true, '3'].collect { ['retention_days', it] } +
                         [null, 'true', 1].collect { ['enabled', it] })
    }

    def 'transaction load cap defaults to 48 without changing schema version two'() {
        given:
        File file = new File(tempDir, 'backoff.yml')
        file.text = new org.yaml.snakeyaml.Yaml().dump([schema_version:2,
            budget:[ynab:[api_key:'fixture-secret',budget_id:'budget']],runtime:[:],
            retailers:[amazon:settings,walmart:[:],sheetz:[:]]])
        def config = new Configuration()

        when:
        config.loadConfiguration(file)

        then:
        config.amazonTransactionLoadBackoffMaxHours == expected
        ConfigSchema.load(file).schema_version == 2

        where:
        settings                                      | expected
        [:]                                           | 48
        [transaction_load_backoff:[max_hours:3]]       | 3
    }

    def 'transaction load cap rejects invalid hours with a secret-safe key name'() {
        given:
        Map input = [schema_version:2, budget:[ynab:[api_key:'fixture-secret',budget_id:'budget']],runtime:[:],
            retailers:[amazon:[transaction_load_backoff:[max_hours:value]],walmart:[:],sheetz:[:]]]

        when:
        ConfigSchema.validate(input, 'fixture.yml')

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains('retailers.amazon.transaction_load_backoff.max_hours')
        !error.message.contains('fixture-secret')

        where:
        value << [0, -1, 1.5G, '3', true]
    }

    def 'Amazon can be disabled without disabling validation of other retailers'() {
        given:
        File file = new File(tempDir, 'disabled.yml')
        file.text = new org.yaml.snakeyaml.Yaml().dump([schema_version:2,
            budget:[ynab:[api_key:'fixture-token',budget_id:'budget']],runtime:[:],
            retailers:[amazon:[enabled:false],walmart:[:],sheetz:[:]]])
        def config = new Configuration()

        when:
        config.loadConfiguration(file)

        then:
        new Configuration().amazonEnabled
        !config.amazonEnabled
        config.isValid()

        when:
        config.walmartEnabled = true
        then:
        !config.isValid()

        when:
        config.walmartEnabled = false
        config.amazonEnabled = true
        then:
        !config.isValid()
    }

    def "YNAB key file loads only when protected and exclusive"() {
        given:
        File key = new File(tempDir, 'key')
        key.text = 'fixture-token\n'
        java.nio.file.Files.setPosixFilePermissions(key.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString('rw-------'))
        File config = new File(tempDir, 'config.yml')
        def yaml = new org.yaml.snakeyaml.Yaml()
        def data = [schema_version:2, budget:[ynab:[api_key_file:key.path, budget_id:'budget']],
                    runtime:[:], retailers:[amazon:[:], walmart:[:], sheetz:[:]]]
        config.text = yaml.dump(data)

        expect:
        def loaded = new Configuration()
        loaded.loadConfiguration(config)
        loaded.ynabApiKey == 'fixture-token'

        when:
        data.budget.ynab.api_key = 'another'
        config.text = yaml.dump(data)
        new Configuration().loadConfiguration(config)
        then:
        thrown(Exception)

        when:
        data.budget.ynab.remove('api_key')
        config.text = yaml.dump(data)
        java.nio.file.Files.setPosixFilePermissions(key.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString('rw-r--r--'))
        new Configuration().loadConfiguration(config)
        then:
        thrown(Exception)
    }

    private static void asVersionTwo(File file) {
        Map old = new org.yaml.snakeyaml.Yaml().load(file.text)
        file.text = new org.yaml.snakeyaml.Yaml().dump([schema_version:2, budget:[ynab:old.ynab], runtime:old.app ?: [:],
            retailers:[amazon:old.amazon ?: [:], walmart:old.walmart ?: [:], sheetz:old.sheetz ?: [:]]])
    }
    

    def "should load valid configuration"() {
        given: "a valid configuration file"
        def configuration = new Configuration()
        
        and: "configuration has valid values"
        configuration.ynabApiKey = "test-api-key"
        configuration.ynabBudgetId = "test-budget-id"
        configuration.ynabBaseUrl = "https://api.test.com/v1"
        configuration.amazonEmail = "test@example.com"
        configuration.amazonEmailPassword = "test-password"
        configuration.processedTransactionsFile = "processed.json"
        configuration.logLevel = "DEBUG"
        configuration.dryRun = false
        configuration.lookBackDays = 14
        
        when: "configuration validation is checked"
        def result = configuration.isValid()
        
        then: "all values should be properly set"
        configuration.ynabApiKey == "test-api-key"
        configuration.ynabBudgetId == "test-budget-id"
        configuration.ynabBaseUrl == "https://api.test.com/v1"
        configuration.amazonEmail == "test@example.com"
        configuration.amazonEmailPassword == "test-password"
        configuration.processedTransactionsFile == "processed.json"
        configuration.logLevel == "DEBUG"
        configuration.dryRun == false
        configuration.lookBackDays == 14
        result
    }
    
    def "should use default values when optional fields are missing"() {
        given: "a configuration with only required fields"
        def configuration = new Configuration()
        
        and: "configuration has minimal values with defaults"
        configuration.ynabApiKey = "test-api-key"
        configuration.ynabBudgetId = "test-budget-id"
        configuration.amazonCsvFilePath = "/path/to/file.csv"
        
        expect: "default values should be used for optional fields"
        configuration.ynabBaseUrl == "https://api.ynab.com/v1"
        configuration.logLevel == "INFO"
        configuration.dryRun == false
        configuration.lookBackDays == 30
        configuration.isValid()
    }
    
    def "should fail validation if required YNAB fields are missing"() {
        given: "a configuration without required YNAB fields"
        def configuration = new Configuration()
        
        and: "configuration has missing YNAB fields"
        configuration.amazonEmail = "test@example.com"
        configuration.amazonEmailPassword = "test-password"
        configuration.processedTransactionsFile = "processed.json"
        // Missing ynabApiKey and ynabBudgetId
        
        when: "isValid is called"
        def result = configuration.isValid()
        
        then: "validation should fail"
        !result
    }
    
    def "should fail validation if both Amazon authentication methods are missing"() {
        given: "a configuration without Amazon credentials or CSV path"
        def configuration = new Configuration()
        
        and: "configuration has missing Amazon fields"
        configuration.ynabApiKey = "test-api-key"
        configuration.ynabBudgetId = "test-budget-id"
        configuration.processedTransactionsFile = "processed.json"
        // Missing Amazon fields: amazonEmail, amazonEmailPassword, amazonCsvFilePath
        
        when: "isValid is called"
        def result = configuration.isValid()
        
        then: "validation should fail"
        !result
    }
    
    def "should pass validation with just CSV path"() {
        given: "a configuration with YNAB credentials and Amazon CSV path"
        def configuration = new Configuration()
        
        and: "configuration has CSV path but no email credentials"
        configuration.ynabApiKey = "test-api-key"
        configuration.ynabBudgetId = "test-budget-id"
        configuration.amazonCsvFilePath = "/path/to/orders.csv"
        configuration.processedTransactionsFile = "processed.json"
        
        when: "isValid is called"
        def result = configuration.isValid()
        
        then: "validation should pass"
        result
    }
    
    def "should pass validation with just email credentials"() {
        given: "a configuration with YNAB credentials and Amazon email credentials"
        def configuration = new Configuration()
        
        and: "configuration has email credentials but no CSV path"
        configuration.ynabApiKey = "test-api-key"
        configuration.ynabBudgetId = "test-budget-id"
        configuration.amazonEmail = "test@example.com"
        configuration.amazonEmailPassword = "test-password"
        configuration.processedTransactionsFile = "processed.json"
        
        when: "isValid is called"
        def result = configuration.isValid()
        
        then: "validation should pass"
        result
    }

    def "should validate supported Amazon fetcher modes and Python process bounds"() {
        given:
        def configuration = new Configuration(ynabApiKey: 'test-api-key', ynabBudgetId: 'test-budget-id')
        configuration.amazonOrderFetcher = mode
        configuration.amazonPythonExecutable = executable
        configuration.amazonPythonBridgeScript = bridge
        configuration.amazonPythonConfigPath = configPath
        configuration.amazonPythonTimeoutSeconds = timeout
        configuration.amazonPythonMaxOutputBytes = outputLimit

        expect:
        configuration.isValid() == valid

        where:
        mode                           | executable | bridge      | configPath     | timeout | outputLimit || valid
        Configuration.AMAZON_FETCHER_PYTHON | 'python'   | 'bridge.py' | 'upstream.yml' | 1       | 1           || true
        Configuration.AMAZON_FETCHER_PYTHON | null       | 'bridge.py' | 'upstream.yml' | 1       | 1           || false
        Configuration.AMAZON_FETCHER_PYTHON | 'python'   | null        | 'upstream.yml' | 1       | 1           || false
        Configuration.AMAZON_FETCHER_PYTHON | 'python'   | 'bridge.py' | null           | 1       | 1           || false
        Configuration.AMAZON_FETCHER_PYTHON | 'python'   | 'bridge.py' | 'upstream.yml' | 0       | 1           || false
        Configuration.AMAZON_FETCHER_PYTHON | 'python'   | 'bridge.py' | 'upstream.yml' | 1       | 0           || false
        'unsupported'                  | 'python'   | 'bridge.py' | 'upstream.yml' | 1       | 1           || false
    }

    def "should keep email as the backward-compatible automatic source default"() {
        expect:
        new Configuration().amazonOrderFetcher == Configuration.AMAZON_FETCHER_EMAIL
    }

    def "loads nested Python settings with household orders enabled by default"() {
        given:
        File yaml = new File(tempDir, 'config.yml')
        yaml.text = '''ynab:
  api_key: test-key
  budget_id: test-budget
amazon:
  order_fetcher: python
  python:
    executable: ./bin/python
    bridge_script: ./scripts/bridge.py
    config_path: ~/amazonorders/config.yml
    timeout_seconds: 12
    max_output_bytes: 1234
app: {}
walmart: {}
'''
        def configuration = new Configuration()

        when:
        if (householdSetting != null) {
            yaml.text = yaml.text.replace('    timeout_seconds:', "    include_household_orders: ${householdSetting}\n    timeout_seconds:")
        }
        asVersionTwo(yaml)
        configuration.loadConfiguration(yaml)

        then:
        configuration.amazonPythonIncludeHouseholdOrders == expectedHousehold
        configuration.amazonOrderFetcher == Configuration.AMAZON_FETCHER_PYTHON
        configuration.amazonPythonExecutable.endsWith('/bin/python')
        configuration.amazonPythonBridgeScript.endsWith('/scripts/bridge.py')
        configuration.amazonPythonConfigPath == System.getProperty('user.home') + '/amazonorders/config.yml'
        configuration.amazonPythonTimeoutSeconds == 12
        configuration.amazonPythonMaxOutputBytes == 1234

        where:
        householdSetting | expectedHousehold
        null             | true
        true             | true
        false            | false
    }

    def "malformed Python numeric settings abort YAML loading instead of running with partial defaults"() {
        given:
        File yaml = new File(tempDir, 'invalid-python.yml')
        yaml.text = """ynab:
  api_key: test-key
  budget_id: test-budget
amazon:
  order_fetcher: python
  python:
    executable: ./bin/python
    bridge_script: ./scripts/bridge.py
    config_path: ./upstream.yml
    ${setting}: not-a-number
app:
  dry_run: true
  processed_transactions_file: ./processed.json
"""
        def configuration = new Configuration()

        when:
        asVersionTwo(yaml)
        configuration.loadConfiguration(yaml)

        then:
        thrown(IllegalStateException)

        where:
        setting << ['timeout_seconds', 'max_output_bytes']
    }

    def "valid Python YAML retains dry-run protection and application settings"() {
        given:
        File yaml = new File(tempDir, 'dry-run.yml')
        yaml.text = '''ynab:
  api_key: test-key
  budget_id: test-budget
amazon:
  order_fetcher: python
  python:
    executable: ./bin/python
    bridge_script: ./scripts/bridge.py
    config_path: ./upstream.yml
    timeout_seconds: 12
    max_output_bytes: 1234
app:
  dry_run: true
  processed_transactions_file: ./processed.json
'''
        def configuration = new Configuration()

        when:
        asVersionTwo(yaml)
        configuration.loadConfiguration(yaml)

        then:
        configuration.isValid()
        configuration.isDryRun()
        configuration.processedTransactionsFile == './processed.json'
        configuration.amazonPythonTimeoutSeconds == 12
        configuration.amazonPythonMaxOutputBytes == 1234
    }

    def "reports the exact invalid Amazon configuration key"() {
        given:
        def configuration = new Configuration(ynabApiKey: 'key', ynabBudgetId: 'budget', amazonOrderFetcher: mode,
            amazonPythonExecutable: executable, amazonPythonBridgeScript: bridge, amazonPythonConfigPath: configPath,
            amazonPythonTimeoutSeconds: timeout, amazonPythonMaxOutputBytes: outputLimit)

        expect:
        !configuration.isValid()
        configuration.lastValidationError.contains(expectedKey)

        where:
        mode                                  | executable | bridge      | configPath     | timeout | outputLimit || expectedKey
        'unknown'                             | 'python'   | 'bridge.py' | 'session.yml'  | 1       | 1           || 'amazon.order_fetcher'
        Configuration.AMAZON_FETCHER_PYTHON   | null       | 'bridge.py' | 'session.yml'  | 1       | 1           || 'amazon.python.executable'
        Configuration.AMAZON_FETCHER_PYTHON   | 'python'   | null        | 'session.yml'  | 1       | 1           || 'amazon.python.bridge_script'
        Configuration.AMAZON_FETCHER_PYTHON   | 'python'   | 'bridge.py' | null           | 1       | 1           || 'amazon.python.config_path'
        Configuration.AMAZON_FETCHER_PYTHON   | 'python'   | 'bridge.py' | 'session.yml'  | 0       | 1           || 'amazon.python.timeout_seconds'
        Configuration.AMAZON_FETCHER_PYTHON   | 'python'   | 'bridge.py' | 'session.yml'  | 1       | 0           || 'amazon.python.max_output_bytes'
        Configuration.AMAZON_FETCHER_EMAIL    | null       | null        | null           | 300     | 10485760     || 'Neither Amazon email credentials'
    }

    def "accepts email default Python without email CSV-only and automatic plus CSV"() {
        expect:
        configuration.isValid()

        where:
        configuration << [
            new Configuration(ynabApiKey: 'key', ynabBudgetId: 'budget', amazonEmail: 'email', amazonEmailPassword: 'password'),
            new Configuration(ynabApiKey: 'key', ynabBudgetId: 'budget', amazonOrderFetcher: Configuration.AMAZON_FETCHER_PYTHON,
                amazonPythonExecutable: 'python', amazonPythonBridgeScript: 'bridge.py', amazonPythonConfigPath: 'session.yml'),
            new Configuration(ynabApiKey: 'key', ynabBudgetId: 'budget', amazonCsvFilePath: 'orders.csv'),
            new Configuration(ynabApiKey: 'key', ynabBudgetId: 'budget', amazonEmail: 'email', amazonEmailPassword: 'password', amazonCsvFilePath: 'orders.csv')
        ]
    }
    
    def "should use default Walmart values when not configured"() {
        given: "a configuration without Walmart settings"
        def configuration = new Configuration()
        
        expect: "default Walmart values should be used"
        configuration.walmartEnabled == false
        configuration.walmartCurrency == 'USD'
        !configuration.walmartAllowApprovedUncategorized
    }

    def 'approved uncategorized Walmart opt-in loads only explicit YAML booleans'() {
        given:
        File yaml=new File(tempDir,'approved-uncategorized.yml')
        yaml.text='ynab: {api_key: fixture, budget_id: fixture}\namazon: {}\napp: {}\nwalmart: {}\n'
        if (setting!=null) yaml.text=yaml.text.replace('walmart: {}',"walmart: {allow_approved_uncategorized: ${setting}}")
        def configuration=new Configuration()

        when:
        asVersionTwo(yaml)
        configuration.loadConfiguration(yaml)

        then:
        configuration.walmartAllowApprovedUncategorized==enabled

        where:
        setting | enabled
        null    | false
        'false' | false
        'true'  | true
    }

    def 'quoted Walmart approval opt-in is rejected instead of coercing false to true'() {
        given:
        File yaml=new File(tempDir,'invalid-approved-uncategorized.yml')
        yaml.text="ynab: {api_key: fixture, budget_id: fixture}\namazon: {}\napp: {}\nwalmart: {allow_approved_uncategorized: 'false'}\n"

        when:
        asVersionTwo(yaml)
        new Configuration().loadConfiguration(yaml)

        then:
        thrown(IllegalStateException)
    }

    def 'loads the default or configured Walmart currency and validates its ISO code'() {
        given:
        File helper=new File(tempDir,'helper')
        helper.text='#!/bin/sh\nexit 0\n'
        helper.setExecutable(true)
        File yaml=new File(tempDir,'currency.yml')
        yaml.text="""ynab: {api_key: fixture, budget_id: fixture}
amazon: {csv_file_path: orders.csv}
app: {}
walmart:
  enabled: true
  helper_executable: '${helper.absolutePath}'
  session_file: '${new File(tempDir,'session.json').absolutePath}'
"""+(currency==null ? '' : "  currency: '${currency}'\n")
        def configuration=new Configuration()

        when:
        asVersionTwo(yaml)
        configuration.loadConfiguration(yaml)

        then:
        configuration.walmartCurrency==(currency==null ? 'USD' : currency)
        configuration.isValid()==valid

        where:
        currency | valid
        null     | true
        'CAD'    | true
        'usd'    | false
        'XYZ'    | false
    }
    
    def "should pass validation when Walmart is disabled"() {
        given: "a configuration with Walmart disabled"
        def configuration = new Configuration()
        
        and: "configuration has required YNAB and Amazon fields"
        configuration.ynabApiKey = "test-api-key"
        configuration.ynabBudgetId = "test-budget-id"
        configuration.amazonEmail = "test@example.com"
        configuration.amazonEmailPassword = "test-password"
        configuration.walmartEnabled = false
        
        when: "isValid is called"
        def result = configuration.isValid()
        
        then: "validation should pass even without Walmart credentials"
        result
    }
    
    def "enabled Walmart requires the native helper not browser credentials"() {
        given:
        def configuration = new Configuration(ynabApiKey: 'key', ynabBudgetId: 'budget',
            amazonCsvFilePath: 'orders.csv', walmartEnabled: true)

        expect:
        !configuration.isValid()
        configuration.lastValidationError.contains('Walmart helper unavailable')
        configuration.lastValidationError.contains('-Pwalmart distribution')
    }
}
