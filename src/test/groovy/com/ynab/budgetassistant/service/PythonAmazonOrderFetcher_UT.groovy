package com.ynab.budgetassistant.service

import ch.qos.logback.classic.Logger
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.databind.ObjectMapper
import com.ynab.budgetassistant.config.Configuration
import org.slf4j.LoggerFactory
import spock.lang.Specification

class PythonAmazonOrderFetcher_UT extends Specification {
    private final Configuration config = new Configuration(
        amazonPythonExecutable:'python', amazonPythonBridgeScript:'bridge.py', amazonPythonConfigPath:'upstream.yml',
        amazonPythonTimeoutSeconds:5, amazonPythonMaxOutputBytes:16384, lookBackDays:7)

    def 'raw payment cache flags require evidence caching and a non dry run'() {
        given:
        config.amazonTransactionEvidenceEnabled = evidence
        config.amazonCacheEnabled = cached
        config.dryRun = dry
        config.amazonJournalFile = 'private directory/journal.json'
        config.amazonCacheRetentionDays = 17
        def runner = Mock(ProcessRunner)

        when:
        new PythonAmazonOrderFetcher(config, runner).fetchOutcomes()

        then:
        1 * runner.run({ List<String> command ->
            assert command.contains('--transaction-evidence') == evidence
            assert command.contains('--raw-payment-cache') == expected
            assert command.contains('--cache-retention-days') == expected
            if (expected) {
                assert command[command.indexOf('--raw-payment-cache') + 1] == 'private directory/journal.json.payments-raw-cache.json'
                assert command[command.indexOf('--cache-retention-days') + 1] == '17'
            }
            true
        }, _, _) >> new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT, 1, '', '')

        where:
        evidence | cached | dry   | expected
        true     | true   | false | true
        true     | true   | true  | false
        true     | false  | false | false
        true     | false  | true  | false
        false    | true   | false | false
        false    | true   | true  | false
        false    | false  | false | false
        false    | false  | true  | false
    }

    def 'maps v3 orders with expense sign, default quantity and conflict-safe duplicate handling'() {
        expect:
        def orders = new PythonAmazonOrderFetcher(config).mapEnvelope(resource('complete-envelope'))
        orders.size() == 1
        with(orders[0]) {
            orderId == '123-4567890-1234567'
            orderDate == '2026-08-01'
            totalAmount == -42.17G
            paymentMethod == 'Visa (1234)'
            !isReturn
            items[0].quantity == 1
            items[0].asin == 'B000000000'
        }
        def duplicates = new PythonAmazonOrderFetcher(config).mapEnvelope(resource('invalid-and-duplicate-envelope'))
        duplicates*.orderId == ['one']
        duplicates[0].financialEvidence.conflicting_source
    }

    def 'invalid records do not suppress independent valid orders'() {
        given:
        def row = [order_number:'valid', order_placed_date:'2026-01-01', grand_total:2.50,
            items:[null, [title:' '], [title:'Useful item'], [:]]]
        def rows = [row + [order_number:null], row + [order_placed_date:null], row + [grand_total:null],
            row + [grand_total:-1], row + [order_placed_date:'bad'], row + [cancelled:true], row]

        expect:
        def orders = new PythonAmazonOrderFetcher(config).mapEnvelope(BridgeFixture.json(orders:rows))
        orders*.orderId == ['valid']
        orders[0].items*.title == ['Useful item']
        orders[0].items[0].quantity == 1
    }

    def 'fatal process outcomes never salvage valid stdout and login classification resets'() {
        given:
        def runner = Stub(ProcessRunner) {
            run(_, _, _) >>> [new ProcessResult(status, exit, resource('complete-envelope'), 'secret'),
                new ProcessResult(ProcessResult.Status.SUCCESS, 0, resource('complete-envelope'), '')]
        }
        def fetcher = new PythonAmazonOrderFetcher(config, runner)

        when:
        def failed = fetcher.fetchOutcomes()
        boolean login = fetcher.loginRequired
        def recovered = fetcher.fetchOutcomes()

        then:
        failed.records.empty
        failed.observations.empty
        login == (status == ProcessResult.Status.NON_ZERO_EXIT && exit == 3)
        recovered.records.size() == 1
        !fetcher.loginRequired

        where:
        status | exit
        ProcessResult.Status.START_FAILED | 1
        ProcessResult.Status.NON_ZERO_EXIT | 1
        ProcessResult.Status.NON_ZERO_EXIT | 3
        ProcessResult.Status.TIMED_OUT | 4
        ProcessResult.Status.INTERRUPTED | 4
        ProcessResult.Status.OUTPUT_LIMIT_EXCEEDED | 4
        ProcessResult.Status.OUTPUT_READ_FAILED | 4
    }

    def 'first page and named later failure retain observations without authoritative events'() {
        given:
        config.amazonTransactionEvidenceEnabled = true
        config.amazonPaymentCaptureMode = mode
        config.amazonLedgerFailureLimit = 30
        Map row = BridgeFixture.observation(stop_reason:reason, order_ids:[orderId])
        Map capture = BridgeFixture.envelope().payment_capture + [mode:mode, page_count:1, validated_rows:1,
            observed_start:row.date, observed_end:row.date, coverage:'partial', terminal_stage:stage, health:health, stop_reason:reason]
        String payload = BridgeFixture.json(outcomes:[orders:'success',payments:'partial'],
            payment_capture:capture, payment_observations:[row])
        def runner = Mock(ProcessRunner)

        when:
        def result = new PythonAmazonOrderFetcher(config, runner).fetchOutcomes()

        then:
        1 * runner.run({ it.contains('--capture-mode') && it.contains(mode) && it.contains('--timeout-seconds') &&
            it[it.indexOf('--ledger-failure-limit') + 1] == '30' && !it.contains('--outcomes-v2') }, _, _) >>
            new ProcessResult(exit == 0 ? ProcessResult.Status.SUCCESS : ProcessResult.Status.NON_ZERO_EXIT, exit, payload, '')
        result.paymentsStatus == 'partial'
        result.observations == [row]
        result.records.empty
        !result.capture.order_ledgers_complete

        where:
        mode | stage | health | reason | exit | orderId
        'first_page' | 'global_bootstrap' | 'loaded' | 'intentional_first_page' | 0 | 'D22-2222222-2222222'
        'history' | 'global_continuation' | 'load_failed' | 'load_failure' | 4 | '111-1111111-1111111'
        'history' | 'order_ledger_bootstrap' | 'unavailable' | 'schema_failure' | 0 | '111-1111111-1111111'
    }

    def 'rejects contradictory captures malformed observations legacy versions and trailing output'() {
        given:
        config.amazonTransactionEvidenceEnabled = true
        Map root = BridgeFixture.envelope(outcomes:[orders:'success',payments:'success'])
        mutate(root)
        String payload = new ObjectMapper().writeValueAsString(root) + suffix
        def runner = Stub(ProcessRunner) { run(_, _, _) >> new ProcessResult(exit == 0 ? ProcessResult.Status.SUCCESS : ProcessResult.Status.NON_ZERO_EXIT, exit, payload, '') }

        expect:
        def result = new PythonAmazonOrderFetcher(config, runner).fetchOutcomes()
        result.ordersStatus == 'failed'
        result.records.empty
        result.observations.empty

        where:
        mutate | suffix | exit
        ({ it.schema_version = 1 }) | '' | 0
        ({ it.schema_version = 2 }) | '' | 0
        ({ it.schema_version = 3 }) | '' | 0
        ({ it.remove('acquisition') }) | '' | 0
        ({ it.acquisition.payments.stage = 'private-unknown' }) | '' | 0
        ({ it.acquisition.payments.failure = 'authentication' }) | '' | 0
        ({ it.acquisition.payments.stage = 'not_requested' }) | '' | 0
        ({ it.remove('payment_capture') }) | '' | 0
        ({ it.payment_capture.health = 'load_failed' }) | '' | 0
        ({ it.payment_capture.page_count = 0 }) | '' | 0
        ({ it.payment_capture.coverage = 'partial' }) | '' | 0
        ({ it.payment_capture.rejected_rows = 1 }) | '' | 0
        ({ it.payment_observations = [[signed_cents:1]] }) | '' | 0
        ({ it.payment_observations = [BridgeFixture.observation(signed_cents:1.2)] }) | '' | 0
        ({ it.payment_observations = [BridgeFixture.observation(order_ids:['bad'])] }) | '' | 0
        ({ it.cancellations = [[order_number:'id',order_placed_date:'invalid']] }) | '' | 0
        ({ it.outcomes.orders = 'failed'; it.cancellations = [[order_number:'id',order_placed_date:'2026-01-01']] }) | '' | 0
        ({ }) | ' {}' | 0
        ({ }) | '' | 4
    }

    def 'partial envelope cannot smuggle payment events through order-backed allocation'() {
        given:
        config.amazonTransactionEvidenceEnabled = true
        config.amazonPaymentCaptureMode = 'first_page'
        Map root = BridgeFixture.envelope(outcomes:[orders:'success',payments:'partial'])
        root.payment_capture += [mode:'first_page',health:'loaded',coverage:'partial',page_count:1,stop_reason:'intentional_first_page']
        root.orders = [[order_number:'113-1234567-1234567',order_placed_date:'2026-01-01',grand_total:10,
            payment_events:[[signed_cents:-1000]],financial_evidence:[:]]]

        expect:
        new PythonAmazonOrderFetcher(config).mapEnvelope(new ObjectMapper().writeValueAsString(root)).empty
    }

    def 'only partial ledger retrieval may retain an individually completed ledger'() {
        given:
        config.amazonTransactionEvidenceEnabled = true
        config.amazonPaymentCaptureMode = mode
        Map row = BridgeFixture.observation(stop_reason:reason)
        Map capture = BridgeFixture.envelope().payment_capture + [mode:mode,health:health,coverage:'partial',
            terminal_stage:stage,page_count:1,validated_rows:1,stop_reason:reason,observed_start:row.date,observed_end:row.date]
        String payload = BridgeFixture.json(outcomes:[orders:'success',payments:'partial'],payment_capture:capture,
            payment_observations:[row],orders:[[order_number:row.order_ids[0],order_placed_date:row.date,grand_total:10,
                financial_evidence:[payments_complete:true]]])

        expect:
        new PythonAmazonOrderFetcher(config).mapEnvelope(payload).size() == (accepted ? 1 : 0)

        where:
        mode | stage | health | reason | accepted
        'first_page' | 'global_bootstrap' | 'loaded' | 'intentional_first_page' | false
        'history' | 'global_continuation' | 'unavailable' | 'schema_failure' | false
        'history' | 'order_ledger_bootstrap' | 'unavailable' | 'schema_failure' | true
    }

    def 'failure logs omit upstream credential diagnostics'() {
        given:
        Logger logger = (Logger) LoggerFactory.getLogger(PythonAmazonOrderFetcher)
        def appender = new ListAppender()
        appender.start()
        logger.addAppender(appender)
        def runner = Stub(ProcessRunner) { run(_, _, _) >> new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT,1,'','dummy-secret') }

        when:
        new PythonAmazonOrderFetcher(config,runner).fetchOrders()

        then:
        appender.list*.formattedMessage.join('\n').contains('NON_ZERO_EXIT')
        !appender.list*.formattedMessage.join('\n').contains('dummy-secret')

        cleanup:
        logger.detachAppender(appender)
    }

    def 'payment diagnostics log only bounded structure and recognized error codes'() {
        given:
        Logger logger = (Logger) LoggerFactory.getLogger(PythonAmazonOrderFetcher)
        def appender = new ListAppender()
        appender.start()
        logger.addAppender(appender)
        Map diagnostic = [transport:'requests',stage:'global_bootstrap',method:'POST',status:200,layout:'html',
            page_count:0,validated_rows:0,rejected_rows:0,observations:0,health:'unavailable',stop_reason:'schema_failure',
            operation:'parse_page',error_kind:'AmazonAuthError',location:'payments',
            structure:[form:0,data:0,container:1,rows:0,signin:0,password:0,captcha:0,alerts:2]]
        def candidates = [diagnostic, diagnostic + [error_kind:'private-error'], diagnostic + [operation:'private-operation'],
            diagnostic + [location:'https://private-url'], diagnostic + [structure:diagnostic.structure + [secret:'private-body']],
            diagnostic + [structure:diagnostic.structure + [data:'private-body']], diagnostic + [structure:diagnostic.structure + [data:10001]]]
        String stderr = candidates.collect { new ObjectMapper().writeValueAsString(it) }.join('\n')
        String cacheWarning = 'Amazon raw payment cache unavailable; continuing retrieval without raw recording.'
        stderr += '\n' + cacheWarning + '\n' + cacheWarning + ' private-path'
        def runner = Stub(ProcessRunner) { run(_, _, _) >> new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT,1,'',stderr) }

        when:
        new PythonAmazonOrderFetcher(config,runner).fetchOutcomes()

        then:
        def messages = appender.list*.formattedMessage
        messages.count { it.startsWith('Amazon payment request:') } == 1
        messages.count { it == cacheWarning } == 1
        messages.any { it.contains('operation=parse_page error=AmazonAuthError location=payments') && it.contains('alerts=2') }
        !messages.join('\n').contains('private-')

        cleanup:
        logger.detachAppender(appender)
    }

    def 'ledger decisions log bounded policy without forwarding private fields'() {
        given:
        Logger logger = (Logger) LoggerFactory.getLogger(PythonAmazonOrderFetcher)
        def appender = new ListAppender()
        appender.start()
        logger.addAppender(appender)
        Map diagnostic = [operation:'ledger_policy',action:'continue_bounded',reason:'load_failure',
                          attempts:1,load_failures:1,limit:5,qualified_global:true,cooldown:'unchanged']
        def candidates = [diagnostic, diagnostic + [action:'stop',reason:'failure_budget',attempts:7,load_failures:5],
            diagnostic + [action:'stop',reason:'failure_budget',attempts:42,load_failures:30,limit:30],
            diagnostic + [reason:'private-reason'], diagnostic + [secret:'private-body'],
            diagnostic + [load_failures:6], diagnostic + [load_failures:2], diagnostic + [attempts:0], diagnostic + [attempts:1.5],
            diagnostic + [qualified_global:'private-value'], diagnostic + [limit:0],
            diagnostic + [cooldown:'private-state']]
        String stderr = candidates.collect { new ObjectMapper().writeValueAsString(it) }.join('\n')
        def runner = Stub(ProcessRunner) { run(_, _, _) >> new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT,1,'',stderr) }

        when:
        new PythonAmazonOrderFetcher(config,runner).fetchOutcomes()

        then:
        def messages = appender.list*.formattedMessage
        messages.count { it.startsWith('Amazon ledger policy:') } == 3
        messages.any { it.contains('action=continue_bounded reason=load_failure attempts=1 load_failures=1 limit=5') }
        messages.any { it.contains('action=stop reason=failure_budget attempts=7 load_failures=5 limit=5') }
        messages.any { it.contains('attempts=42 load_failures=30 limit=30') }
        !messages.join('\n').contains('private-')

        cleanup:
        logger.detachAppender(appender)
    }

    def 'payment field diagnostics accept only exact keys and bounded integer counts'() {
        given:
        Logger logger = (Logger) LoggerFactory.getLogger(PythonAmazonOrderFetcher)
        def appender = new ListAppender()
        appender.start()
        logger.addAppender(appender)
        Map fields = ['date_missing','date_invalid','date_future','amount_missing','amount_invalid',
            'currency_unknown','currency_unsupported','status_missing','status_unrecognized','method_missing',
            'method_invalid','digits_missing','digits_invalid','order_missing','order_multiple'].collectEntries { [(it):0] }
        Map diagnostic = [transport:'requests',operation:'payment_fields',rows:1000,fields:fields + [date_missing:1000]]
        def candidates = [diagnostic, diagnostic + [rows:0,fields:fields],
            diagnostic + [secret:'private-extra'], diagnostic + [transport:'private-transport'],
            diagnostic + [fields:fields + [secret:1]], diagnostic + [fields:fields.findAll { it.key != 'date_missing' }],
            diagnostic + [fields:'private-fields']]
        [-1,1001,1.5,'private-count',true,null,2147483648L].each { invalid ->
            candidates << diagnostic + [rows:invalid]
            candidates << diagnostic + [fields:fields + [date_missing:invalid]]
        }
        String stderr = candidates.collect { new ObjectMapper().writeValueAsString(it) }.join('\n')
        def runner = Stub(ProcessRunner) { run(_, _, _) >> new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT,1,'',stderr) }

        when:
        new PythonAmazonOrderFetcher(config,runner).fetchOutcomes()

        then:
        def messages = appender.list*.formattedMessage
        messages.count { it.startsWith('Amazon payment fields:') } == 2
        messages.any { it.contains('rows=1000') && it.contains('date_missing=1000') }
        messages.any { it.contains('rows=0') && it.contains('date_missing=0') }
        !messages.join('\n').contains('private-')
        !messages.any { it.startsWith('Amazon payment request:') }

        cleanup:
        logger.detachAppender(appender)
    }

    def 'authentication diagnostics accept only fixed stages triggers and keys'() {
        given:
        Logger logger = (Logger) LoggerFactory.getLogger(PythonAmazonOrderFetcher)
        def appender = new ListAppender()
        appender.start()
        logger.addAppender(appender)
        Map diagnostic = [operation:'authentication_required',stage:'payment_history',trigger:'payment_signin_redirect']
        String stderr = [diagnostic, diagnostic + [stage:'private-stage'],
            diagnostic + [trigger:'private-trigger'], diagnostic + [url:'private-url']].collect {
            new ObjectMapper().writeValueAsString(it)
        }.join('\n')
        def runner = Stub(ProcessRunner) { run(_, _, _) >> new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT,3,'',stderr) }
        def fetcher = new PythonAmazonOrderFetcher(config,runner)

        when:
        fetcher.fetchOutcomes()

        then:
        fetcher.loginRequired
        appender.list*.formattedMessage.count { it == 'Amazon authentication required: stage=payment_history trigger=payment_signin_redirect' } == 1
        !appender.list*.formattedMessage.join('\n').contains('private-')

        cleanup:
        logger.detachAppender(appender)
    }

    def 'order failure diagnostics expose status and prior progress without arbitrary content'() {
        given:
        Logger logger = (Logger) LoggerFactory.getLogger(PythonAmazonOrderFetcher)
        def appender = new ListAppender()
        appender.start()
        logger.addAppender(appender)
        Map diagnostic = [operation:'order_failure',stage:'order_detail',reason:'rate_limited',
            error_kind:'HTTPError',status:429,prior_success:true]
        String stderr = [diagnostic, diagnostic + [stage:'private-stage'], diagnostic + [reason:'private-reason'],
            diagnostic + [error_kind:'private-error'], diagnostic + [status:'private-status'],
            diagnostic + [prior_success:'private-progress'], diagnostic + [body:'private-body']].collect {
            new ObjectMapper().writeValueAsString(it)
        }.join('\n')
        def runner = Stub(ProcessRunner) { run(_, _, _) >> new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT,1,'',stderr) }

        when:
        new PythonAmazonOrderFetcher(config,runner).fetchOutcomes()

        then:
        appender.list*.formattedMessage.count {
            it == 'Amazon order acquisition failed: stage=order_detail reason=rate_limited error=HTTPError status=429 prior_success=true'
        } == 1
        !appender.list*.formattedMessage.join('\n').contains('private-')

        cleanup:
        logger.detachAppender(appender)
    }

    def 'v4 retains independent order and payment authority after later scoped failures'() {
        given:
        config.amazonTransactionEvidenceEnabled = true
        Map observation = BridgeFixture.observation(stop_reason:reason)
        Map event = [key:'retained', order_id:observation.order_ids[0], signed_cents:observation.signed_cents,
            currency:'USD', payment_identity:observation.payment_identity, date:observation.date, complete:true, source:'python']
        Map capture = BridgeFixture.envelope().payment_capture + [health:health, page_count:1, validated_rows:1,
            coverage:'partial', terminal_stage:stage == 'ledger' ? 'order_ledger_bootstrap' : 'global_continuation',
            stop_reason:reason, observed_start:observation.date, observed_end:observation.date]
        Map root = BridgeFixture.envelope(outcomes:[orders:'partial',payments:'partial'], payment_capture:capture,
            payment_observations:[observation],
            acquisition:[orders:[successful:true,failure:'source_failure',stage:'order_detail'],
                payments:[successful:true,failure:failure,stage:stage]],
            orders:[[order_number:event.order_id,order_placed_date:'2026-12-01',grand_total:10,
                financial_evidence:[purchase_eligible:true,payments_complete:false],payment_events:[event]]])
        def runner = Stub(ProcessRunner) { run(_, _, _) >> new ProcessResult(exit ? ProcessResult.Status.NON_ZERO_EXIT : ProcessResult.Status.SUCCESS,
            exit, new ObjectMapper().writeValueAsString(root), '') }
        def fetcher = new PythonAmazonOrderFetcher(config, runner)

        when:
        def result = fetcher.fetchOutcomes()

        then:
        result.ordersStatus == 'partial'
        result.paymentsUsable
        result.records[0].financialEvidence.purchase_eligible
        result.records[0].paymentEvents == [event]
        !result.capture.order_ledgers_complete
        fetcher.loginRequired == (failure == 'authentication')
        result.acquisition.payments.successful

        where:
        stage | failure | health | reason | exit
        'global' | 'load_failure' | 'load_failed' | 'load_failure' | 4
        'ledger' | 'load_failure' | 'load_failed' | 'load_failure' | 0
        'global' | 'authentication' | 'auth_required' | 'authentication' | 0
        'ledger' | 'authentication' | 'auth_required' | 'authentication' | 0
        'global' | 'rate_limited' | 'unavailable' | 'transport_failure' | 0
    }

    private static String resource(String name) { PythonAmazonOrderFetcher_UT.getResource('/python/' + name + '.json').text }
}
