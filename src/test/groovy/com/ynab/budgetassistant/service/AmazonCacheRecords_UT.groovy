package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.ynab.budgetassistant.model.AmazonOrder
import spock.lang.Specification
import java.time.Instant

class AmazonCacheRecords_UT extends Specification {
    private static final Instant NOW = Instant.parse('2026-12-10T12:00:00Z')

    private static AmazonOrder refund(String occurrence, BigDecimal amount) {
        new AmazonOrder(orderId:'RETURN-order', orderDate:'2026-12-09', totalAmount:amount,
            isReturn:true, sourceOccurrence:occurrence, refundEvidence:[occurrence:occurrence,full_total_cents:amount * 100])
    }

    def 'refund occurrences remain separate and known duplicates corroborate'() {
        given:
        def first = refund('one', 10G)
        def second = refund('two', 20G)

        when:
        def records = AmazonCacheRecords.orders('email', [first, first, second], NOW)

        then:
        records.size() == 2
        records.values()*.payload*.observations*.size().sort() == [1, 1]
        records.values()*.payload*.observations.flatten()*.occurrence.sort() == ['one', 'two']
    }

    def 'unknown refund and repeated payment occurrences retain multiplicity'() {
        given:
        def notice = refund(null, 10G)
        def event = [key:'event',order_id:'order',date:'2026-12-09',signed_cents:1000,complete:false]

        expect:
        AmazonCacheRecords.orders('email', [notice, notice], NOW).values().first().payload.observations.size() == 2
        AmazonCacheRecords.payments('python', [event, event], NOW).values().first().payload.observations.size() == 2
    }

    def 'serialized records recover refund and payment occurrences without collapsing duplicates'() {
        given:
        def mapper = new ObjectMapper()
        def notice = refund(null, 10G)
        def event = [key:'event',order_id:'order',date:'2026-12-09',signed_cents:1000,complete:false]
        Map orders = mapper.readValue(mapper.writeValueAsBytes(AmazonCacheRecords.orders('email', [notice, notice, refund('two', 20G)], NOW)), Map)
        Map payments = mapper.readValue(mapper.writeValueAsBytes(AmazonCacheRecords.payments('python', [event, event], NOW)), Map)

        expect:
        AmazonCacheRecords.decodeOrders(orders, 'email')*.sourceOccurrence.count(null) == 2
        AmazonCacheRecords.decodeOrders(orders, 'email')*.sourceOccurrence.count('two') == 1
        AmazonCacheRecords.decodePayments(payments, 'python')*.key == ['event', 'event']
    }

    def 'cache decoding rejects mismatched source identity and retention date'() {
        given:
        Map records = AmazonCacheRecords.payments('python', [[key:'event',order_id:'order',date:'2026-12-09',signed_cents:-1000]], NOW)
        Map record = records.values().first()
        if (mutation == 'source') record.payload.source = 'other'
        if (mutation == 'identity') record.payload.observations[0].key = 'other'
        if (mutation == 'date') record.source_date = '2026-12-10'

        when:
        AmazonCacheRecords.decodePayments(records, 'python')

        then:
        thrown(IllegalArgumentException)

        where:
        mutation << ['source', 'identity', 'date']
    }

    def 'purchase keys separate sources and cannot collide on separator characters'() {
        expect:
        AmazonCacheRecords.purchaseKey('python', 'id') != AmazonCacheRecords.purchaseKey('csv', 'id')
        AmazonCacheRecords.purchaseKey('a,b', 'c') != AmazonCacheRecords.purchaseKey('a', 'b,c')
    }
}
