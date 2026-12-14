package com.ynab.budgetassistant.service

import com.ynab.budgetassistant.config.Configuration
import com.ynab.budgetassistant.model.AmazonOrder
import spock.lang.Specification
import spock.lang.TempDir

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class AmazonRetrievalCache_UT extends Specification {
    @TempDir File directory
    Instant day = Instant.parse('2026-12-10T12:00:00Z')
    Configuration config

    def setup() {
        config = new Configuration(amazonJournalFile:new File(directory, 'journal.json').path,
            amazonOrderFetcher:'python', amazonPythonConfigPath:'fixture', amazonTransactionEvidenceEnabled:true)
    }

    private AmazonRetrievalCache cache(Instant at = day) {
        new AmazonRetrievalCache(config, Clock.fixed(at, ZoneOffset.UTC))
    }

    private AmazonOrder purchase() {
        new AmazonOrder(orderId:'113-1234567-1234567', orderDate:'2026-12-09', totalAmount:-10G,
            financialEvidence:[version:1,source:'python',purchase_eligible:true,payments_complete:true,complete:true])
    }

    private Map payment() {
        [key:'charge',order_id:'113-1234567-1234567',date:'2026-12-09',signed_cents:-1000,
         currency:'USD',payment_identity:'fixture',complete:true,source:'python']
    }

    def 'restart replays matching observations without duplicating occurrences'() {
        given:
        def first = cache().assemble([python:[purchase()]], [payment()], true, [:], ['python'] as Set, true)

        when:
        def replay = cache(day.plusSeconds(3 * 86400)).assemble([:], [], false, [:], ['python'] as Set, false)

        then:
        first.size() == 1
        replay.size() == 1
        replay[0].paymentEvents*.key == ['charge']
        replay[0].cachePaymentCoverage == true
        replay[0].financialEvidence.payments_complete == true
    }

    def 'independent refreshes never certify a mixed-age ledger'() {
        given:
        cache().assemble([python:[purchase()]], [payment()], true, [:], ['python'] as Set, true)
        cache(day.plusSeconds(86400)).assemble([:], [payment()], true, [:], ['python'] as Set, false)

        when:
        def replay = cache(day.plusSeconds(2 * 86400)).assemble([:], [], false, [:], ['python'] as Set, false)

        then:
        replay[0].cachePaymentCoverage == false
        !replay[0].financialEvidence.containsKey('payments_complete')
    }

    def 'cancellation survives restart and keeps charges as competitors'() {
        given:
        cache().assemble([python:[purchase()]], [payment()], true, [:], ['python'] as Set, true)
        cache(day.plusSeconds(86400)).assemble([python:[]], [], false,
            ['113-1234567-1234567':'2026-12-09'], ['python'] as Set, false)

        when:
        def replay = cache(day.plusSeconds(2 * 86400)).assemble([:], [], false, [:], ['python'] as Set, false)

        then:
        replay.size() == 1
        replay[0].knownTotalAmount == null
        replay[0].paymentEvents[0].competition_only == true
        replay[0].paymentEvents[0].competition_reason == 'cancelled_order'
    }

    def 'empty success retains history while an old live order never gains payment-based retention'() {
        given:
        def old = purchase()
        old.orderDate = '2026-11-10'
        def current = cache().assemble([python:[old]], [payment()], true, [:], ['python'] as Set, true)

        when:
        def replay = cache(day.plusSeconds(86400)).assemble([python:[]], [], true, [:], ['python'] as Set, true)

        then:
        current[0].orderDate == '2026-11-10'
        replay.size() == 1
        replay[0].orderDate == null
        replay[0].paymentEvents*.key == ['charge']
    }

    def 'source changes reject prior observations without rewriting them'() {
        given:
        cache().assemble([python:[purchase()]], [payment()], true, [:], ['python'] as Set, true)
        def file = new File(config.amazonJournalFile + '.orders-cache.json')
        byte[] before = file.bytes
        if (change == 'session') config.amazonPythonConfigPath = 'another-session'
        if (change == 'household') config.amazonPythonIncludeHouseholdOrders = false
        if (change == 'payments') config.amazonTransactionEvidenceEnabled = false

        expect:
        cache(day.plusSeconds(86400)).assemble([:], [], false, [:], ['python'] as Set, false).empty
        Arrays.equals(before, file.bytes)

        where:
        change << ['session', 'household', 'payments']
    }

    def 'only unavailable traversal may reconstruct purchase scope from retained orders'() {
        given:
        cache().assemble([python:[purchase()]], [], false, [:], ['python'] as Set, false)
        def event = payment() + [competition_only:true, competition_reason:reason]

        when:
        def result = cache(day.plusSeconds(86400)).assemble([:], [event], true, [:], ['python'] as Set, false)

        then:
        result[0].paymentEvents[0].competition_only == competitor
        result[0].cachePaymentCoverage == false

        where:
        reason                    | competitor
        'order_traversal_failed'   | false
        'outside_purchase_scope'   | true
        'cancelled_order'          | true
        'historical_refund'        | true
    }

    def 'a corrupt payment payload does not overwrite files or suppress good orders or live payments'() {
        given:
        cache().assemble([python:[purchase()]], [payment()], true, [:], ['python'] as Set, true)
        def json = new com.fasterxml.jackson.databind.ObjectMapper()
        def file = new File(config.amazonJournalFile + '.payments-cache.json')
        Map document = json.readValue(file, Map)
        document.records.values().find { it.payload.kind == 'payment' }.payload.observations[0].raw_page = 'private-page'
        file.bytes = json.writeValueAsBytes(document)
        byte[] before = file.bytes

        when:
        def result = cache(day.plusSeconds(86400)).assemble([:], [payment()], true, [:], ['python'] as Set, false)

        then:
        result[0].orderDate == '2026-12-09'
        result[0].paymentEvents*.key == ['charge']
        result[0].cachePaymentCoverage == false
        Arrays.equals(before, file.bytes)
    }

    def 'reobserving fewer equal-key events cannot remove prior ambiguity'() {
        given:
        cache().assemble([python:[purchase()]], [payment(), payment()], true, [:], ['python'] as Set, true)

        when:
        def result = cache(day.plusSeconds(86400)).assemble([python:[purchase()]], [payment()], true, [:], ['python'] as Set, true)
        def replay = cache(day.plusSeconds(2 * 86400)).assemble([:], [], false, [:], ['python'] as Set, false)

        then:
        result[0].paymentEvents.size() == 2
        replay[0].paymentEvents.size() == 2
        replay[0].paymentEvents.every { it.competition_reason == 'conflicting_observation' && it.complete == false }
        !replay[0].cachePaymentCoverage
    }

    def 'dry replay excludes expired records without changing any document'() {
        given:
        cache().assemble([python:[purchase()]], [payment()], true, [:], ['python'] as Set, true)
        def orders = new File(config.amazonJournalFile + '.orders-cache.json')
        def payments = new File(config.amazonJournalFile + '.payments-cache.json')
        byte[] beforeOrders = orders.bytes
        byte[] beforePayments = payments.bytes
        config.dryRun = true

        expect:
        cache(day.plusSeconds(9 * 86400)).assemble([:], [], false, [:], ['python'] as Set, false).empty
        Arrays.equals(beforeOrders, orders.bytes)
        Arrays.equals(beforePayments, payments.bytes)
    }

    def 'refund notices retain distinct evidence and unresolved multiplicity across a narrower successful scan'() {
        given:
        def first = new AmazonOrder(orderId:'RETURN-order', orderDate:'2026-12-09', totalAmount:10G,
            isReturn:true, sourceOccurrence:'one', refundEvidence:[complete:true, full_total_cents:1000])
        def second = new AmazonOrder(orderId:'RETURN-order', orderDate:'2026-12-09', totalAmount:20G,
            isReturn:true, sourceOccurrence:'two', refundEvidence:[complete:true, full_total_cents:2000])
        def unknown = new AmazonOrder(orderId:'RETURN-unknown', orderDate:'2026-12-09', totalAmount:10G, isReturn:true)
        cache().assemble([email:[first, first, second, unknown, unknown]], [], false, [:], ['email'] as Set, false)

        when:
        def narrower = cache(day.plusSeconds(86400)).assemble([email:[first, unknown]], [], false, [:], ['email'] as Set, false)
        def replay = cache(day.plusSeconds(2 * 86400)).assemble([:], [], false, [:], ['email'] as Set, false)

        then:
        narrower.findAll { it.orderId == 'RETURN-unknown' }.size() == 2
        replay.findAll { it.orderId == 'RETURN-unknown' }.size() == 2
        replay.findAll { it.sourceOccurrence }*.refundEvidence*.full_total_cents.sort() == [1000, 2000]
    }

    def 'source corrections keep live precedence and durable conflict provenance'() {
        given:
        cache().assemble([python:[purchase()]], [payment()], true, [:], ['python'] as Set, true)
        def changed = purchase()
        changed.totalAmount = -12G

        when:
        def live = cache(day.plusSeconds(86400)).assemble([python:[changed]], [], false, [:], ['python'] as Set, false)
        def replay = cache(day.plusSeconds(2 * 86400)).assemble([:], [], false, [:], ['python'] as Set, false)

        then:
        live[0].totalAmount == -12G
        live[0].financialEvidence.conflicting_source == true
        replay[0].totalAmount == -12G
        replay[0].financialEvidence.conflicting_source == true
        !replay[0].cachePaymentCoverage
    }

    def 'missing coverage members cannot authorize allocation'() {
        given:
        def another = payment() + [key:'second', signed_cents:1000]
        cache().assemble([python:[purchase()]], [payment(), another], true, [:], ['python'] as Set, true)
        def json = new com.fasterxml.jackson.databind.ObjectMapper()
        def file = new File(config.amazonJournalFile + '.payments-cache.json')
        Map document = json.readValue(file, Map)
        document.records = document.records.findAll { key, value -> value.payload.kind != 'payment' || value.payload.observations[0].key != 'second' }
        file.bytes = json.writeValueAsBytes(document)

        when:
        def replay = cache(day.plusSeconds(86400)).assemble([:], [], false, [:], ['python'] as Set, false)

        then:
        replay[0].paymentEvents*.key == ['charge']
        replay[0].cachePaymentCoverage == false
    }
}
