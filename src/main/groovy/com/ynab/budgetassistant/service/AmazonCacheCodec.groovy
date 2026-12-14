package com.ynab.budgetassistant.service

import com.ynab.budgetassistant.model.AmazonOrder
import com.ynab.budgetassistant.model.AmazonOrderItem

/** Projects source facts, not bridge responses or authorization decisions. */
class AmazonCacheCodec {
    private static final List EVIDENCE = ['version','source','currency','complete','payment_identity','purchase_eligible',
        'reason','adjustments_distinct','full_total_cents','gift_cents','reward_cents','history_total_cents',
        'details_total_cents','parse_failed','conflicting_source','occurrence','date','final_net','mixed_tender']
    private static final List ITEM = ['itemId','productId','title','quantity','cents','quantity_source','basis']
    private static final List ADJUSTMENT = ['id','kind','cents','item_id','item_ids']
    private static final List FIELD = ['shipping_total','free_shipping','promotion_applied','coupon_savings',
        'subscription_discount','multibuy_discount','amazon_discount','estimated_tax','gift_wrap',
        'subtotal','total_before_tax','grand_total','gift_card','reward_points','refund_total']
    private static final List EVENT = ['key','order_id','date','signed_cents','payment_identity','currency',
        'complete','source','competition_only','competition_reason','matching_dates']

    static Map order(AmazonOrder order) {
        [order_id:order.orderId, order_date:order.orderDate, total:order.knownTotalAmount,
         payment_method:order.paymentMethod, is_return:order.isReturn == true, occurrence:order.sourceOccurrence,
         items:(order.items ?: []).collect { item ->
             [title:item.title, asin:item.asin, price:item.price, quantity:item.quantity]
         }, financial:evidence(order.financialEvidence), refund:evidence(order.refundEvidence)]
    }

    static AmazonOrder orderFrom(Map payload) {
        requireKeys(payload, ['order_id','order_date','total','payment_method','is_return','occurrence','items','financial','refund'])
        if (!(payload.order_id instanceof String) || !(payload.order_date instanceof String) ||
            !(payload.total instanceof Number) || !(payload.is_return instanceof Boolean) || !(payload.items instanceof List) ||
            !(payload.financial instanceof Map) || !(payload.refund instanceof Map)) throw new IllegalArgumentException('Invalid order cache payload')
        if (evidence(payload.financial as Map) != payload.financial || evidence(payload.refund as Map) != payload.refund) {
            throw new IllegalArgumentException('Invalid evidence cache payload')
        }
        List<AmazonOrderItem> items = payload.items.collect { value ->
            if (!(value instanceof Map)) throw new IllegalArgumentException('Invalid cached item')
            requireKeys(value as Map, ['title','asin','price','quantity'])
            if (!(value.quantity instanceof Integer) || (value.price != null && !(value.price instanceof Number))) throw new IllegalArgumentException('Invalid cached item')
            new AmazonOrderItem(title:value.title, asin:value.asin, price:value.price, quantity:value.quantity)
        }
        new AmazonOrder(orderId:payload.order_id, orderDate:payload.order_date, totalAmount:payload.total,
            paymentMethod:payload.payment_method, isReturn:payload.is_return, sourceOccurrence:payload.occurrence,
            items:items, financialEvidence:payload.financial, refundEvidence:payload.refund)
    }

    static Map event(Map event) { select(event, EVENT) }

    static Map eventFrom(Map payload) {
        if (event(payload) != payload || !(payload.key instanceof String) || !(payload.order_id instanceof String) ||
            !(payload.date instanceof String) || !(payload.signed_cents instanceof Number)) throw new IllegalArgumentException('Invalid payment cache payload')
        new LinkedHashMap(payload)
    }

    private static Map evidence(Map value) {
        if (!value) return [:]
        Map result = select(value, EVIDENCE)
        if (value.items instanceof List) result.items = value.items.collect { select(it as Map, ITEM) }
        if (value.adjustments instanceof List) result.adjustments = value.adjustments.collect { select(it as Map, ADJUSTMENT) }
        if (value.fields instanceof Map) result.fields = select(value.fields as Map, FIELD)
        result
    }

    private static Map select(Map source, List keys) {
        Map result = [:]
        keys.each { key ->
            if (source.containsKey(key)) {
                def value = source[key]
                if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) result[key] = value
                else if (value instanceof List && value.every { it instanceof String }) result[key] = new ArrayList(value)
                else throw new IllegalArgumentException('Invalid cache fact')
            }
        }
        result
    }

    private static void requireKeys(Map value, List keys) {
        if (value.keySet() != keys.toSet()) throw new IllegalArgumentException('Invalid cache payload')
    }
}
