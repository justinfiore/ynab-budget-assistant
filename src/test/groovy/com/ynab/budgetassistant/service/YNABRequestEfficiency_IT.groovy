package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import com.ynab.budgetassistant.BudgetAssistant
import com.ynab.budgetassistant.config.Configuration
import java.time.LocalDate
import org.yaml.snakeyaml.Yaml
import spock.lang.Specification
import spock.lang.TempDir

class YNABRequestEfficiency_IT extends Specification {
    @TempDir File directory
    def json = new ObjectMapper()
    HttpServer server
    YNABService service
    Configuration config
    List<String> requests = []
    Map<String, Map> remote = [old:[id:'old', date:'2020-01-01', approved:true, category_id:'a']]
    boolean limit = false
    Map batch
    List<String> applied = []
    String outcome = 'full'
    String quota
    int patchStatus = 200
    String approveOnSecondRead
    String changedCurrency

    def setup() {
        server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        server.createContext('/v1') { ex ->
            String path = ex.requestURI.path.replaceFirst('^/v1/(plans|budgets)/plan', '')
            String since = ex.requestURI.query?.replaceFirst('^since_date=', '')
            requests << "${ex.requestMethod} ${path}${since ? '?since_date' : ''}".toString()
            if (quota) ex.responseHeaders.set('X-Rate-Limit', quota)
            if (limit) { ex.sendResponseHeaders(429, -1); ex.close(); return }
            Map body
            if (path == '/accounts') body = [data:[accounts:[[id:'account', on_budget:true]]]]
            else if (path == '/settings') body = [data:[settings:[currency_format:[
                iso_code:requests.count('GET /settings') > 1 && changedCurrency ? changedCurrency : 'USD']]]]
            else if (path == '/categories') body = [data:[category_groups:[[name:'Group', categories:[[id:'cat', name:'Fixture category']]]]]]
            else if (path == '/transactions' && ex.requestMethod == 'GET') body = [data:[transactions:remote.values().findAll { !since || it.date >= since }]]
            else if (path == '/transactions' && ex.requestMethod == 'PATCH') {
                batch = json.readValue(ex.requestBody, Map)
                def accepted = outcome == 'reject-a2' ? batch.transactions.findAll { it.id != 'a2' } :
                    outcome == 'partial' ? batch.transactions.take(1) : batch.transactions
                accepted.each { remote[it.id] += it }
                applied.addAll(accepted*.id)
                if (outcome in ['lost', 'drop-first']) { ex.close(); return }
                if (outcome == 'limited') limit = true
                def details = outcome in ['ids-only','limited'] ? [] : accepted.collect { remote[it.id] }
                body = [data:[transaction_ids:batch.transactions*.id, transactions:details]]
            } else {
                String id = path.tokenize('/').last()
                if (ex.requestMethod == 'GET' && id == approveOnSecondRead && requests.count("GET /transactions/${id}".toString()) == 2) {
                    remote[id].approved = true
                }
                if (ex.requestMethod == 'PUT') {
                    if (outcome == 'reject-a2' && id == 'a2') { ex.sendResponseHeaders(503, -1); ex.close(); return }
                    remote[id] += json.readValue(ex.requestBody, Map).transaction
                    applied << id
                    if (outcome == 'drop-first' && applied.size() == 1) { ex.close(); return }
                    if (outcome == 'limited') limit = true
                }
                body = [data:[transaction:remote[id]]]
            }
            byte[] bytes = json.writeValueAsBytes(body)
            ex.sendResponseHeaders(ex.requestMethod == 'PATCH' ? patchStatus : 200, bytes.length)
            ex.responseBody.withCloseable { it.write(bytes) }
        }
        server.start()
        config = new Configuration(ynabApiKey:'fixture', ynabBudgetId:'plan',
            ynabBaseUrl:"http://127.0.0.1:${server.address.port}/v1")
        service = new YNABService(config)
    }

    def cleanup() { service?.close(); server?.stop(0) }

    def 'dated discovery parses the entire large response'() {
        given:
        String memo = 'a' * 500
        String date = LocalDate.now().toString()
        remote = (1..17000).collectEntries { i ->
            String id = "tx-${i}"
            [(id):[id:id, date:date, memo:memo]]
        }

        when:
        def transactions = service.getTransactions(20)

        then:
        requests == ['GET /transactions?since_date']
        transactions.size() == 17000
        transactions.last().id == 'tx-17000'
        transactions.last().memo == memo
    }

    def 'offline onboarding revalidates before saving: #flow'() {
        given:
        File file = new File(directory, 'config.yml')
        file.text = new Yaml().dump([schema_version:2, budget:[ynab:[api_key:'fixture',budget_id:'plan']],
            runtime:[:], retailers:[amazon:[:],walmart:[:],sheetz:[:]]])
        def input = new BufferedReader(new StringReader(answers))
        def output = new PrintWriter(new StringWriter(), true)

        when:
        boolean saved = flow == 'payment' ? CategoryOnboarding.selectAmazonPaymentAccount(file.toPath(), service, input, output) :
            CategoryOnboarding.selectCategories(file.toPath(), service, input, output, [:], flow)
        Map retailers = new Yaml().load(file.text).retailers
        println "HTTP FIXTURE onboarding-${flow}: ${requests.size()} ${requests.countBy { it }}"

        then:
        saved
        requests == [endpoint, endpoint]
        (flow == 'payment' ? retailers.amazon.payment_accounts['python:visa:1234'] == 'account' :
            retailers[flow].categorization.categories*.id == ['cat'])

        where:
        flow      | answers                          | endpoint
        'payment' | 'python:visa:1234\n1\nyes\n'      | 'GET /accounts'
        'amazon'  | '1\nyes\n'                       | 'GET /categories'
        'walmart' | '1\n1\nyes\n'                    | 'GET /categories'
    }

    def 'offline workflow preserves state: #scenario'() {
        given:
        def date = LocalDate.now().minusDays(1).toString()
        def orders = (1..(scenario in ['single', 'noop'] ? 1 : 12)).collect { i ->
            def order = AmazonFixture.order()
            order.orderId = String.format('113-8849250-%07d', i)
            order.orderDate = date
            order.paymentEvents = [AmazonFixture.event(-6500L - i, "charge-${i}") + [order_id:order.orderId, date:date]]
            if (scenario != 'noop') {
                def tx = AmazonFixture.transaction("a${i}", -65000L - 10L * i)
                tx.date = date
                remote[tx.id] = AmazonEnrichment.snapshot(tx)
            }
            order
        }
        config.amazonJournalFile = new File(directory, 'amazon.json').path
        config.amazonPaymentAccounts = ['python:visa:1234':'account']
        config.lookBackDays = 14
        config.dryRun = scenario == 'dry'
        if (scenario == 'approval-race') approveOnSecondRead = 'a2'
        if (scenario == 'currency-race') changedCurrency = 'CAD'
        def walmartOrder = WalmartFixture.order()
        if (scenario in ['burst', 'dry', 'edge', 'incomplete', 'currency-race']) {
            config.walmartEnabled = config.sheetzEnabled = config.sheetzMemoWrites = config.sheetzCategoryWrites = true
            config.walmartJournalFile = new File(directory, 'walmart.json').path
            config.walmartPaymentAccounts = ['CREDITCARD:VISA:1234':'account']
            walmartOrder.orderDate = date
            walmartOrder.charges.each { it.date = date }
            WalmartFixture.transactions().each { tx ->
                tx.date = date
                remote[tx.id] = WalmartFixture.remote(tx)
            }
            LocalDate targetDate = LocalDate.now().minusDays(14)
            def tx = SheetzEnrichment_UT.tx('sheetz', targetDate.toString())
            tx.category_id = 'cat'
            remote.sheetz = SheetzEnrichment_UT.snapshot(tx)
            def bridge = new File(directory, 'bridge.sh')
            def records = []
            if (scenario == 'edge') {
                def competitor = SheetzEnrichment_UT.tx('competitor', targetDate.minusDays(6).toString())
                remote.competitor = SheetzEnrichment_UT.snapshot(competitor)
                records << SheetzEnrichment_UT.record('RETAIL_FUEL', targetDate.minusDays(3).toString() + 'T12:00:00-05:00')
            }
            if (scenario in ['incomplete', 'currency-race']) records << [orderType:'UNKNOWN']
            bridge.text = "cat >/dev/null\ncat <<'FIXTURE'\n${json.writeValueAsString([orders:records])}\nFIXTURE\n"
            config.sheetzAccounts = ['account']
            config.sheetzPythonExecutable = 'sh'
            config.sheetzBridgeScript = bridge.path
            config.sheetzCredentialsFile = 'fixture-credentials'
            config.sheetzTokenFile = 'fixture-token'
        }
        def amazon = Stub(AmazonService) { getOrders() >> orders }
        def walmart = Stub(WalmartService) { getOrders() >> [walmartOrder] }
        def method = BudgetAssistant.getDeclaredMethod('executeWorkflow', YNABService, AmazonService, WalmartService,
            AmazonTransactionMatcher, TransactionProcessor, Configuration)
        method.accessible = true

        when:
        service.beginWorkflow()
        method.invoke(null, service, amazon, walmart, new AmazonTransactionMatcher(), new TransactionProcessor(config), config)
        println "HTTP FIXTURE ${scenario}: ${requests.size()} ${requests.collect { it.replaceFirst('/transactions/[^?]+', '/transactions/{id}') }.countBy { it }}"

        then:
        requests.size() <= ceiling
        remote.values().count { it.id.startsWith('a') && it.memo?.startsWith('🤖') } ==
            (scenario in ['dry','noop'] ? 0 : orders.size() - (scenario == 'approval-race' ? 1 : 0))
        if (scenario == 'approval-race') {
            assert remote.a2.approved && remote.a2.memo == 'Keep me'
        }
        remote.values().count { it.id in ['large','small'] && it.memo?.contains('www.walmart.com/orders/123') } == (scenario in ['burst','edge','incomplete'] ? 2 : 0)
        remote.sheetz?.category_id == (scenario in ['edge','incomplete','dry','currency-race'] ? 'cat' : null)
        if (scenario == 'currency-race') assert requests.count('GET /settings') == 2
        remote.sheetz?.memo?.contains(SheetzEnrichment.NOTICE) == (scenario == 'burst' ? true : null)
        remote.competitor?.memo == null
        new ProtectedJournal(config.amazonJournalFile).locked(true) { state, save ->
            state.plans.size() == (scenario in ['dry','noop'] ? 0 : orders.size() - (scenario == 'approval-race' ? 1 : 0)) &&
                !state.plans.values().any { it.pending }
        }

        where:
        scenario         | ceiling
        'noop'           | 1
        'single'         | 6
        'burst'          | 43
        'dry'            | 18
        'edge'           | 40
        'incomplete'     | 40
        'approval-race'  | 28
        'currency-race'  | 43
    }

    def 'workflow shares metadata and historical snapshot but refreshes after writes'() {
        when:
        service.beginWorkflow()
        service.getBudgetAccounts(); service.getWalmartBudgetAccounts()
        service.getCategoryCatalog(); service.getWalmartCategories()
        def old = service.getLearningTransactions()
        service.getLearningTransactions()
        service.putTransaction('old', [memo:'changed'])
        service.getLearningTransactions()

        then:
        old.old.date == '2020-01-01'
        requests.count('GET /accounts') == 1
        requests.count('GET /categories') == 1
        requests.count('GET /transactions') == 2
        requests.count('PUT /transactions/old') == 1
    }

    def 'offline recovery reconciles accepted writes after #fault'() {
        given:
        outcome = fault
        config.amazonJournalFile = new File(directory, 'amazon.json').path
        config.amazonPaymentAccounts = ['python:visa:1234':'account']
        String date = LocalDate.now().minusDays(1).toString()
        def orders = (1..2).collect { i ->
            def tx = AmazonFixture.transaction("a${i}", -65000L - 10L * i)
            tx.date = date
            remote[tx.id] = AmazonEnrichment.snapshot(tx)
            def order = AmazonFixture.order()
            order.orderId = String.format('113-8849250-%07d', i)
            order.orderDate = date
            order.paymentEvents = [AmazonFixture.event(-6500L - i, "charge-${i}") + [order_id:order.orderId, date:date]]
            order
        }
        def enricher = new AmazonEnrichment(config)

        when:
        String stopped = null
        try { enricher.process(service.getTransactions(), orders, service, false) }
        catch (IllegalStateException failure) { stopped = failure.message }
        List<String> initial = requests.toList()
        Set alreadyApplied = applied as Set

        then:
        if (fault == 'limited') assert stopped?.contains('HTTP 429') || stopped?.contains('rate limit')
        if (fault == 'reject-a2') assert stopped == null || stopped == 'Amazon batch has unconfirmed durable intents'
        if (fault == 'drop-first') assert stopped == null
        alreadyApplied == (fault == 'reject-a2' ? ['a1'] : fault == 'drop-first' || initial.contains('PATCH /transactions') ? ['a1','a2'] : ['a1']) as Set
        new ProtectedJournal(config.amazonJournalFile).locked(true) { state, save ->
            state.plans.keySet() == (fault == 'limited' && !initial.contains('PATCH /transactions') ? ['plan/a1'] : ['plan/a1','plan/a2']) as Set &&
            state.plans.values().every { entry ->
                entry.pending == (fault == 'limited' || fault == 'reject-a2' && entry.baseline.id == 'a2')
            }
        }
        requests.last().startsWith('GET /transactions/')

        when:
        outcome = 'full'
        limit = false
        requests.clear()
        service.close()
        service = new YNABService(config)
        enricher.process(service.getTransactions(), orders, service, false)
        println "HTTP FIXTURE ${fault}-initial: ${initial.size()} ${initial.collect { it.replaceFirst('/transactions/[^?]+', '/transactions/{id}') }.countBy { it }}"
        println "HTTP FIXTURE ${fault}-restart: ${requests.size()} ${requests.collect { it.replaceFirst('/transactions/[^?]+', '/transactions/{id}') }.countBy { it }}"

        then:
        !requests.any { req -> alreadyApplied.any { req == "PUT /transactions/${it}" } }
        !requests.contains('PATCH /transactions')
        applied == ['a1','a2']
        [remote.a1,remote.a2].every { it.memo.startsWith('🤖 Keep me |') && !it.approved }
        new ProtectedJournal(config.amazonJournalFile).locked(true) { state, save ->
            state.plans.size() == 2 && state.plans.values().every { !it.pending }
        }

        where:
        fault << ['limited', 'drop-first', 'reject-a2']
    }

    def 'batch confirms each intent using complete detail or read-back: #mode'() {
        given:
        outcome = mode
        patchStatus = 209
        remote.old.subtransactions = []
        remote.other = remote.old + [id:'other', memo:'keep']
        def ops = remote.values().collect { row ->
            def changes = row.id == 'other' ? [memo:'notice', category_id:'cat', approved:true] : [memo:'notice']
            [baseline:row, intent:row + changes, changes:changes]
        }

        when:
        def result = service.patchTransactions(ops)

        then:
        requests == ['PATCH /transactions'] + followups
        batch.transactions == [[id:'old', memo:'notice'], [id:'other', memo:'notice', category_id:'cat']]
        result.keySet() == confirmed as Set
        remote.old.approved
        remote.other.memo == (mode == 'partial' ? 'keep' : 'notice')
        remote.other.category_id == (mode == 'partial' ? 'a' : 'cat')

        where:
        mode       | followups                                                 | confirmed
        'full'     | []                                                        | ['old','other']
        'partial'  | ['GET /transactions/other']                                | ['old']
        'ids-only' | ['GET /transactions/old', 'GET /transactions/other']        | ['old','other']
        'lost'     | ['GET /transactions/old', 'GET /transactions/other']        | ['old','other']
        'limited'  | ['GET /transactions/old']                                  | []
    }

    def 'known quota defers a write if no confirmation request fits'() {
        given:
        quota = '199/200'
        service.getTransaction('old')

        when:
        service.putTransaction('old', [memo:'notice'])

        then:
        thrown(IllegalStateException)
        requests == ['GET /transactions/old']
        remote.old.memo == null
    }

    def '429 stops subsequent requests without retry'() {
        given:
        limit = true

        when:
        service.getBudgetAccounts()

        then:
        thrown(IllegalStateException)

        when:
        service.getTransaction('old')

        then:
        thrown(IllegalStateException)
        requests == ['GET /accounts']
    }
}
