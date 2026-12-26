package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.ynab.budgetassistant.config.Configuration
import spock.lang.Specification
import spock.lang.TempDir
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.time.*

class AmazonLoadCooldown_UT extends Specification {
    @TempDir File directory
    final Instant start = Instant.parse('2026-12-14T12:00:00Z')
    Configuration config

    def setup() {
        config = new Configuration(amazonJournalFile:new File(directory, 'journal.json').path,
            amazonOrderFetcher:'python', amazonPythonExecutable:'fixture-python',
            amazonPythonBridgeScript:'fixture-bridge', amazonPythonConfigPath:'fixture-config')
    }

    private AmazonLoadCooldown cooldown(Instant now = start) {
        new AmazonLoadCooldown(config, Clock.fixed(now, ZoneOffset.UTC))
    }

    private Map readRecord() {
        new ObjectMapper().readValue(Files.readAllBytes(cooldown().path), Map)
    }

    def 'timed cooldown and unsafe state remain distinguishable'() {
        expect:
        cooldown().state == AmazonLoadCooldown.State.READY

        when:
        cooldown().failed()

        then:
        cooldown().state == AmazonLoadCooldown.State.ACTIVE
        cooldown(start.plusSeconds(3600)).state == AmazonLoadCooldown.State.READY

        when:
        Files.writeString(cooldown().path, '{"version":2}')

        then:
        cooldown().state == AmazonLoadCooldown.State.UNSAFE
    }

    def 'persists progressive UTC expiry across restarts, capped at configured hours'() {
        given:
        config.amazonTransactionLoadBackoffMaxHours = cap
        Instant now = start

        expect:
        !cooldown(now).shouldSkip()

        when:
        def durations = expected.collect { hours ->
            def state = cooldown(now)
            assert !state.shouldSkip()
            state.failed()
            Map record = readRecord()
            assert Files.getPosixFilePermissions(state.path) == PosixFilePermissions.fromString('rw-------')
            assert record.failure_class == 'transaction_load_failure'
            assert cooldown(now.plusSeconds(hours * 3600 - 1)).shouldSkip()
            Instant expiry = Instant.parse(record.expires_at)
            long actual = Duration.between(now, expiry).toHours()
            now = expiry
            actual
        }

        then:
        durations == expected
        readRecord().consecutive_count == expected.size()
        !new File(config.amazonJournalFile).exists()

        where:
        cap | expected
        48  | [1, 2, 4, 8, 16, 32, 48, 48]
        3   | [1, 2, 3, 3]
    }

    def 'unsafe cooldown fails closed without modifying either document'() {
        given:
        def state = cooldown()
        Files.writeString(Paths.get(config.amazonJournalFile), 'unchanged enrichment intent')
        state.failed()
        switch (kind) {
            case 'symlink':
                Files.delete(state.path)
                Files.createSymbolicLink(state.path, Paths.get(config.amazonJournalFile))
                break
            case 'oversized':
                new RandomAccessFile(state.path.toFile(), 'rw').withCloseable { it.setLength(32L * 1024 * 1024 + 1) }
                break
            case 'permissions':
                Files.setPosixFilePermissions(state.path, PosixFilePermissions.fromString('rw-r--r--'))
                break
            default:
                Files.writeString(state.path, '{"version":2}')
        }
        byte[] before = Files.readAllBytes(state.path)
        def fetcher = Mock(AmazonOrderFetcher)
        def service = new AmazonService(config, fetcher, cooldown(start.plusSeconds(7200)))

        expect:
        service.getOrders().empty
        service.enrichmentBlocked
        Arrays.equals(before, Files.readAllBytes(state.path))
        Files.readString(Paths.get(config.amazonJournalFile)) == 'unchanged enrichment intent'

        where:
        kind << ['symlink', 'oversized', 'permissions', 'version']
    }

    def 'an inaccessible cooldown directory is unsafe rather than a missing sidecar'() {
        given:
        cooldown().failed()
        def path = cooldown().path
        byte[] before = Files.readAllBytes(path)
        def permissions = Files.getPosixFilePermissions(path.parent)
        AmazonLoadCooldown inaccessible

        when:
        try {
            Files.setPosixFilePermissions(path.parent, PosixFilePermissions.fromString('---------'))
            inaccessible = cooldown(start.plusSeconds(7200))
        } finally {
            Files.setPosixFilePermissions(path.parent, permissions)
        }

        then:
        inaccessible.shouldSkip()
        Arrays.equals(before, Files.readAllBytes(path))
    }

    def 'only exit four starts backoff and stops subsequent CSV retrieval'() {
        given:
        def runner = Mock(ProcessRunner)
        def fetcher = new PythonAmazonOrderFetcher(config, runner)
        config.amazonCsvFilePath = new File(directory, 'orders.csv').path
        new File(config.amazonCsvFilePath).text = 'Order ID,Order Date,Title,Price,Quantity\norder,2026-12-01,fixture,10,1'
        def service = new AmazonService(config, fetcher, cooldown())

        when:
        def orders = service.getOrders()

        then:
        1 * runner.run(_, _, _) >> new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT, code, '{"schema_version":1,"orders":[]}', '')
        fetcher.loginRequired == login
        !service.enrichmentBlocked
        Files.exists(cooldown().path) == blocked
        orders.size() == (blocked ? 0 : 1)

        where:
        code | login | blocked
        4    | false | true
        3    | true  | false
        1    | false | false
    }

    def 'positive cancellation suppresses competing purchase facts without discarding payment occurrences'() {
        given:
        config.amazonCsvFilePath = new File(directory, 'orders.csv').path
        new File(config.amazonCsvFilePath).text = 'Order ID,Order Date,Title,Price,Quantity\norder,2026-12-01,fixture,10,1'
        def payload = BridgeFixture.json([
            outcomes:[orders:'success',payments:'success'], cancellations:[[order_number:'order',order_placed_date:'2026-12-01']],
            orders:[[order_number:'order',order_placed_date:'2026-12-01',grand_total:10,financial_evidence:[purchase_eligible:false],
                     payment_events:[[key:'charge',order_id:'order',signed_cents:-1000],[key:'refund',order_id:'order',signed_cents:1000]]]]])
        def runner = Stub(ProcessRunner) { run(_, _, _) >> new ProcessResult(ProcessResult.Status.SUCCESS, 0, payload, '') }

        when:
        def orders = new AmazonService(config, new PythonAmazonOrderFetcher(config, runner), cooldown()).getOrders()

        then:
        orders.size() == 1
        orders[0].orderDate == null
        orders[0].paymentEvents*.key == ['charge', 'refund']
        orders[0].paymentEvents[0].competition_only
        orders[0].paymentEvents[0].competition_reason == 'cancelled_order'
        !orders[0].paymentEvents[1].competition_only
    }

    def 'expired cooldown resumes one normal fetch and clears only transaction-enabled valid envelopes'() {
        given:
        cooldown().failed()
        byte[] before = Files.readAllBytes(cooldown().path)
        config.amazonTransactionEvidenceEnabled = evidence
        def runner = Mock(ProcessRunner)
        def fetcher = new PythonAmazonOrderFetcher(config, runner)
        def service = new AmazonService(config, fetcher, cooldown(start.plusSeconds(3600)))

        when:
        def orders = service.getOrders()

        then:
        1 * runner.run({ it.contains('--transaction-evidence') == evidence }, _, _) >>
            new ProcessResult(ProcessResult.Status.SUCCESS, 0, payload, '')
        orders.size() == size
        !service.enrichmentBlocked
        Files.exists(cooldown().path) != cleared
        cleared || Arrays.equals(before, Files.readAllBytes(cooldown().path))

        where:
        evidence | payload                                                                                                                               | size | cleared
        true     | BridgeFixture.json(outcomes:[orders:'success',payments:'success']) | 0 | true
        true     | BridgeFixture.json(outcomes:[orders:'success',payments:'success'],orders:[[order_number:'fixture',order_placed_date:'2026-12-01',grand_total:10]]) | 1 | true
        true     | BridgeFixture.json(outcomes:[orders:'success',payments:'failed'],orders:[[order_number:'fixture',order_placed_date:'2026-12-01',grand_total:10]]) | 1 | false
        false    | BridgeFixture.json() | 0 | false
        true     | '{"schema_version":2,"orders":[]}'                                                                                                    | 0    | false
        true     | 'invalid'                                                                                                                             | 0    | false
    }

    def 'healthy live first-page recovery resets failures without bypassing cooldown or dry run'() {
        given:
        cooldown().failed()
        byte[] before = Files.readAllBytes(cooldown().path)
        config.amazonTransactionEvidenceEnabled = true
        config.amazonPaymentCaptureMode = mode
        config.dryRun = dryRun
        Map row = BridgeFixture.observation(stop_reason:reason)
        Map root = BridgeFixture.envelope(outcomes:[orders:'success', payments:'partial'], payment_observations:empty ? [] : [row])
        root.payment_capture += [mode:mode, page_count:1, validated_rows:empty ? 0 : 1, coverage:'partial',
            observed_start:empty ? null : row.date, observed_end:empty ? null : row.date, terminal_stage:stage, stop_reason:reason, health:health]
        def runner = Mock(ProcessRunner)
        def service = new AmazonService(config, new PythonAmazonOrderFetcher(config, runner), cooldown(start.plusSeconds(offset)))

        when:
        def records = service.getOrders()

        then:
        (offset == 0 ? 0 : 1) * runner.run(_, _, _) >> new ProcessResult(
            exit == 0 ? ProcessResult.Status.SUCCESS : ProcessResult.Status.NON_ZERO_EXIT, exit,
            new ObjectMapper().writeValueAsString(root), '')
        records.collectMany { it.paymentObservations }.size() == (offset == 0 || exit == 3 || empty ? 0 : 1)
        if (exit == 4) {
            assert readRecord().consecutive_count == 2
        } else if (cleared) {
            assert !Files.exists(cooldown().path)
            cooldown(start.plusSeconds(offset + 60)).failed()
            assert readRecord().consecutive_count == 1
            assert readRecord().expires_at == start.plusSeconds(offset + 3660).toString()
        } else {
            assert Arrays.equals(before, Files.readAllBytes(cooldown().path))
        }

        where:
        mode | offset | stage | health | reason | exit | dryRun | empty | cleared
        'first_page' | 0 | 'global_bootstrap' | 'loaded' | 'intentional_first_page' | 0 | false | false | false
        'first_page' | 3600 | 'global_bootstrap' | 'loaded' | 'intentional_first_page' | 0 | false | false | true
        'first_page' | 3600 | 'global_bootstrap' | 'loaded' | 'intentional_first_page' | 0 | false | true | true
        'first_page' | 3600 | 'global_bootstrap' | 'loaded' | 'intentional_first_page' | 0 | true | false | false
        'first_page' | 3600 | 'global_bootstrap' | 'unavailable' | 'schema_failure' | 0 | false | false | false
        'first_page' | 3600 | 'global_bootstrap' | 'unavailable' | 'transport_failure' | 0 | false | false | false
        'first_page' | 3600 | 'global_bootstrap' | 'auth_required' | 'authentication' | 3 | false | false | false
        'history' | 3600 | 'global_continuation' | 'load_failed' | 'load_failure' | 4 | false | false | false
    }

    def 'resumed failure extends from fetch start and the next recovery resets the schedule'() {
        given:
        cooldown().failed()
        def clock = Stub(Clock) {
            instant() >>> [start.plusSeconds(3600), start.plusSeconds(5400)]
        }
        def runner = Stub(ProcessRunner) {
            run(_, _, _) >> new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT, 4, '', '')
        }
        def service = new AmazonService(config, new PythonAmazonOrderFetcher(config, runner), new AmazonLoadCooldown(config, clock))

        when:
        def orders = service.getOrders()

        then:
        orders.empty
        !service.enrichmentBlocked
        readRecord().consecutive_count == 2
        readRecord().expires_at == start.plusSeconds(12600).toString()

        when:
        cooldown(start.plusSeconds(12600)).recovered()
        cooldown(start.plusSeconds(13000)).failed()

        then:
        readRecord().consecutive_count == 1
        readRecord().expires_at == start.plusSeconds(16600).toString()
    }

    def 'active cooldown and manual pause skip every source and preserve sidecar bytes, including dry runs'() {
        given:
        if (existing) cooldown().failed()
        byte[] before = existing ? Files.readAllBytes(cooldown().path) : null
        config.amazonEnabled = enabled
        config.dryRun = dry
        config.amazonRefundEmailEvidenceEnabled = true
        config.amazonCsvFilePath = new File(directory, 'must-not-read.csv').path
        def fetcher = Mock(AmazonOrderFetcher)
        def service = new AmazonService(config, fetcher, cooldown(start.plusSeconds(offset)))

        when:
        def orders = service.getOrders()

        then:
        0 * fetcher._
        orders.empty
        service.enrichmentBlocked == !enabled
        config.amazonEnabled == enabled
        existing ? Arrays.equals(before, Files.readAllBytes(cooldown().path)) : !Files.exists(cooldown().path)

        where:
        existing | enabled | dry   | offset
        true     | true    | false | 3599
        true     | false   | false | 7200
        true     | true    | true  | 0
    }

    def 'dry runs without active cooldown fetch normally but never create extend or clear state'() {
        given:
        if (existing) cooldown().failed()
        def path = cooldown().path
        byte[] before = existing ? Files.readAllBytes(path) : null
        config.dryRun = true
        def runner = Mock(ProcessRunner)
        def service = new AmazonService(config, new PythonAmazonOrderFetcher(config, runner),
            cooldown(start.plusSeconds(3600)))
        String payload = BridgeFixture.json(outcomes:[orders:'success',payments:'success'],orders:[[order_number:'fixture',order_placed_date:'2026-12-01',grand_total:10]])

        when:
        def orders = service.getOrders()

        then:
        1 * runner.run({ it.contains('--transaction-evidence') }, _, _) >> new ProcessResult(
            failed ? ProcessResult.Status.NON_ZERO_EXIT : ProcessResult.Status.SUCCESS, failed ? 4 : 0, payload, '')
        orders*.orderId == (failed ? [] : ['fixture'])
        !service.enrichmentBlocked
        existing ? Arrays.equals(before, Files.readAllBytes(path)) : !Files.exists(path)

        where:
        existing | failed
        false    | false
        false    | true
        true     | false
        true     | true
    }

    def 'overlapping retrieval skips Amazon and stale recovery cannot delete a newer cooldown'() {
        given:
        cooldown().failed()
        def firstRunner = Mock(ProcessRunner)
        def otherRunner = Mock(ProcessRunner)
        def first = new AmazonService(config, new PythonAmazonOrderFetcher(config, firstRunner),
            cooldown(start.plusSeconds(3600)))
        def stale = new AmazonService(config, new PythonAmazonOrderFetcher(config, otherRunner),
            cooldown(start.plusSeconds(3600)))

        when:
        def orders = first.getOrders()
        byte[] afterFailure = Files.readAllBytes(cooldown().path)
        def staleOrders = stale.getOrders()

        then:
        1 * firstRunner.run(_, _, _) >> {
            assert stale.getOrders().empty
            assert stale.enrichmentBlocked
            new ProcessResult(ProcessResult.Status.NON_ZERO_EXIT, 4, '', '')
        }
        0 * otherRunner.run(_, _, _)
        orders.empty
        staleOrders.empty
        !first.enrichmentBlocked
        !stale.enrichmentBlocked
        readRecord().consecutive_count == 2
        Arrays.equals(afterFailure, Files.readAllBytes(cooldown().path))
    }

    def 'independent outcomes publish successful parts and replay failed parts'() {
        given:
        def fixed = Clock.fixed(start, ZoneOffset.UTC)
        def id = '113-1234567-1234567'
        def cachedOrder = new com.ynab.budgetassistant.model.AmazonOrder(orderId:id, orderDate:'2026-12-13', totalAmount:-10G,
            items:[new com.ynab.budgetassistant.model.AmazonOrderItem(title:'cached', quantity:1)])
        def oldEvent = [key:'old-charge',order_id:id,date:'2026-12-13',signed_cents:-1000,complete:true,currency:'USD',payment_identity:'fixture']
        new AmazonRetrievalCache(config, fixed).assemble([python:[cachedOrder]], [oldEvent], true, [:], ['python'] as Set, true)
        def event = oldEvent + [key:'new-charge', date:'2026-12-14']
        def row = [order_number:id, order_placed_date:ordersSuccess ? '2026-12-13' : null,
            grand_total:ordersSuccess ? 10 : null, items:ordersSuccess ? [[title:'live',quantity:1]] : [],
            financial_evidence:[:], payment_events:paymentsSuccess ? [event] : []]
        Map envelope = BridgeFixture.envelope([
            outcomes:[orders:ordersSuccess ? 'success' : 'failed', payments:paymentsSuccess ? 'success' : 'failed'],
            cancellations:[], orders:ordersSuccess || paymentsSuccess ? [row] : []])
        if (namedFailure) envelope.payment_capture += [health:'load_failed',stop_reason:'load_failure']
        String payload = new ObjectMapper().writeValueAsString(envelope)
        def runner = Mock(ProcessRunner)
        def later = Clock.fixed(start.plusSeconds(60), ZoneOffset.UTC)
        def service = new AmazonService(config, new PythonAmazonOrderFetcher(config, runner), new AmazonLoadCooldown(config, later), later)

        when:
        def result = service.getOrders()

        then:
        1 * runner.run(_, _, _) >> new ProcessResult(namedFailure ? ProcessResult.Status.NON_ZERO_EXIT : ProcessResult.Status.SUCCESS,
            namedFailure ? 4 : 0, payload, '')
        !service.enrichmentBlocked
        result.find { it.orderDate }.items*.title == [ordersSuccess ? 'live' : 'cached']
        result.collectMany { it.paymentEvents }*.key.toSet() == (paymentsSuccess ? ['old-charge','new-charge'] as Set : ['old-charge'] as Set)
        Files.exists(cooldown().path) == namedFailure

        when:
        def persisted = new AmazonRetrievalCache(config, later).assemble([:], [], false, [:], ['python'] as Set, false)

        then:
        persisted.find { it.orderDate }.items*.title == [ordersSuccess ? 'live' : 'cached']
        persisted.collectMany { it.paymentEvents }*.key.toSet() == (paymentsSuccess ? ['old-charge','new-charge'] as Set : ['old-charge'] as Set)

        where:
        ordersSuccess | paymentsSuccess | namedFailure
        true          | true            | false
        true          | false           | false
        false         | true            | false
        false         | false           | false
        true          | false           | true
    }
}
