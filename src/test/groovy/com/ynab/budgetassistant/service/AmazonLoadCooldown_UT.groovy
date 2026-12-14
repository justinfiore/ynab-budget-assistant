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

    def 'only exit four starts backoff and discards CSV and partial output'() {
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
        service.enrichmentBlocked == blocked
        Files.exists(cooldown().path) == blocked
        orders.size() == (blocked ? 0 : 1)

        where:
        code | login | blocked
        4    | false | true
        3    | true  | false
        1    | false | false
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
        true     | '{"schema_version":1,"orders":[]}'                                                                                                    | 0    | true
        true     | '{"schema_version":1,"orders":[{"order_number":"fixture","order_placed_date":"2026-12-01","grand_total":10,"items":[]}]}'             | 1    | true
        false    | '{"schema_version":1,"orders":[]}'                                                                                                    | 0    | false
        true     | '{"schema_version":2,"orders":[]}'                                                                                                    | 0    | false
        true     | 'invalid'                                                                                                                             | 0    | false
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
        service.enrichmentBlocked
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
        service.enrichmentBlocked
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
        String payload = '{"schema_version":1,"orders":[{"order_number":"fixture","order_placed_date":"2026-12-01","grand_total":10,"items":[]}]}'

        when:
        def orders = service.getOrders()

        then:
        1 * runner.run({ it.contains('--transaction-evidence') }, _, _) >> new ProcessResult(
            failed ? ProcessResult.Status.NON_ZERO_EXIT : ProcessResult.Status.SUCCESS, failed ? 4 : 0, payload, '')
        orders*.orderId == (failed ? [] : ['fixture'])
        service.enrichmentBlocked == failed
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
        first.enrichmentBlocked
        stale.enrichmentBlocked
        readRecord().consecutive_count == 2
        Arrays.equals(afterFailure, Files.readAllBytes(cooldown().path))
    }
}
