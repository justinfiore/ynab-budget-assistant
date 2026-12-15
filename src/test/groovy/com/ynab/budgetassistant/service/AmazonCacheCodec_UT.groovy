package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.ynab.budgetassistant.model.AmazonOrder
import com.ynab.budgetassistant.model.AmazonOrderItem
import spock.lang.Specification

class AmazonCacheCodec_UT extends Specification {
    def 'order projection keeps source facts and excludes unrelated or payment completeness data'() {
        given:
        def order = new AmazonOrder(orderId:'RETURN-order', orderDate:'2026-12-01', totalAmount:10G,
            isReturn:true, sourceOccurrence:'return-1', shippingAddress:'private-address',
            items:[new AmazonOrderItem(title:'Fixture', asin:'B000000000', price:10G, quantity:1, category:'private-decision')],
            financialEvidence:[version:1, payments_complete:true, complete:true, secret:'private-secret'],
            refundEvidence:[version:1, occurrence:'return-1', complete:true,
                items:[[itemId:'1', title:'Fixture', cents:1000, unknown:'private-detail']]])

        when:
        Map payload = AmazonCacheCodec.order(order)
        Map reloaded = new ObjectMapper().readValue(new ObjectMapper().writeValueAsBytes(payload), Map)
        def copy = AmazonCacheCodec.orderFrom(reloaded)

        then:
        copy.orderId == 'RETURN-order'
        copy.sourceOccurrence == 'return-1'
        copy.refundEvidence.items[0] == [itemId:'1', title:'Fixture', cents:1000]
        !copy.financialEvidence.containsKey('payments_complete')
        !new ObjectMapper().writeValueAsString(payload).contains('private-')
        copy.items[0].category == null
    }

    def 'event projection preserves occurrence and scope without retaining unrelated fields'() {
        given:
        def event = [key:'key', order_id:'order', date:'2026-12-01', signed_cents:-100,
            currency:'USD', payment_identity:'fixture', complete:true, source:'python', competition_only:true,
            competition_reason:'outside_scope', matching_dates:['2026-12-01','2026-12-02'], raw_page:'private']

        when:
        def copy = AmazonCacheCodec.eventFrom(AmazonCacheCodec.event(event))

        then:
        copy == event.findAll { it.key != 'raw_page' }
    }

    def 'unknown original amounts are not converted into cached zero amounts'() {
        given:
        def order = new AmazonOrder(orderId:'order', orderDate:'2026-12-01')

        expect:
        order.totalAmount == 0
        AmazonCacheCodec.order(order).total == null
    }
}
