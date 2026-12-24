package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.ynab.budgetassistant.model.AmazonOrder
import java.time.Instant

/** Stable source and occurrence keys for the protected cache documents. */
class AmazonCacheRecords {
    private static final ObjectMapper JSON = new ObjectMapper()

    static Map<String, Map> orders(String source, List<AmazonOrder> orders, Instant observed) {
        Map<String, List<AmazonOrder>> groups = [:].withDefault { [] }
        orders.findAll { it.orderId && it.orderDate && it.knownTotalAmount != null }.each { order ->
            String identity = orderKey(source, order)
            groups[identity] << order
        }
        groups.collectEntries { key, copies ->
            List<Map> payloads = copies.collect { AmazonCacheCodec.order(it) }
            // A known occurrence seen in multiple messages is corroboration, not another credit.
            // Unknown occurrences remain separate because their identity is unproven.
            if (!copies[0].isReturn || copies[0].sourceOccurrence) payloads = payloads.unique()
            [(key):[source_date:copies*.orderDate.min(), observed_at:observed.toString(),
                    payload:[source:source, kind:copies[0].isReturn ? 'refund' : 'purchase', observations:payloads]]]
        }
    }

    static Map<String, Map> payments(String source, List<Map> events, Instant observed) {
        Map<String, List<Map>> groups = [:].withDefault { [] }
        events.findAll { it.key instanceof String && it.key && it.date instanceof String }.each { event ->
            groups[key([source, 'payment', event.key])] << AmazonCacheCodec.event(event)
        }
        groups.collectEntries { identity, copies ->
            [(identity):[source_date:copies*.date.min(), observed_at:observed.toString(),
                         payload:[source:source, kind:'payment', observations:copies]]]
        }
    }

    static String observationKey(Map row) {
        key(['python', 'observation', row.source_id, row.order_ids, row.date, row.signed_cents])
    }

    static Map<String, Map> observations(List<Map> rows, Instant observed) {
        rows.collect { AmazonPaymentObservations.validate(it) }.findAll { it.date }.groupBy { observationKey(it) }.collectEntries { id, copies ->
            [(id):[source_date:copies[0].date, observed_at:observed.toString(),
                payload:[source:'python', kind:'observation', observations:AmazonPaymentObservations.merge([], copies)]]]
        }
    }

    static List<Map> decodeObservations(Map<String, Map> records) {
        records.collectMany { identity, record ->
            Map payload = checkedPayload(record, 'python', ['observation'])
            payload.observations.collect { row ->
                Map checked = AmazonPaymentObservations.validate(row as Map)
                if (observationKey(checked) != identity || checked.date != record.source_date) throw new IllegalArgumentException('Invalid observation identity')
                checked
            }
        }
    }

    /** Decode only records belonging to the requested source, preserving occurrence multiplicity. */
    static List<AmazonOrder> decodeOrders(Map<String, Map> records, String source) {
        List<AmazonOrder> result = []
        records.each { identity, record ->
            Map payload = checkedPayload(record, source, ['purchase', 'refund'])
            if (payload.observations.any { !(it instanceof Map) || it.order_date != record.source_date }) {
                throw new IllegalArgumentException('Invalid cached order date')
            }
            payload.observations.each { observation ->
                if (!(observation instanceof Map)) throw new IllegalArgumentException('Invalid cached order')
                AmazonOrder order = AmazonCacheCodec.orderFrom(observation as Map)
                if (orderKey(source, order) != identity || (order.isReturn ? 'refund' : 'purchase') != payload.kind) {
                    throw new IllegalArgumentException('Invalid cached order identity')
                }
                result << order
            }
        }
        result
    }

    static List<Map> decodePayments(Map<String, Map> records, String source) {
        List<Map> result = []
        records.each { identity, record ->
            Map payload = checkedPayload(record, source, ['payment'])
            if (payload.observations.any { !(it instanceof Map) || it.date != record.source_date }) {
                throw new IllegalArgumentException('Invalid cached payment date')
            }
            payload.observations.each { observation ->
                if (!(observation instanceof Map)) throw new IllegalArgumentException('Invalid cached payment')
                Map event = AmazonCacheCodec.eventFrom(observation as Map)
                if (key([source, 'payment', event.key]) != identity) throw new IllegalArgumentException('Invalid cached payment identity')
                result << event
            }
        }
        result
    }

    private static Map checkedPayload(Map record, String source, List kinds) {
        def payload = record?.payload
        if (!(payload instanceof Map) || payload.keySet() != (['source', 'kind', 'observations'] as Set) ||
            payload.source != source || !(payload.kind in kinds) || !(payload.observations instanceof List) || !payload.observations) {
            throw new IllegalArgumentException('Invalid cached source record')
        }
        payload as Map
    }

    static void validateOrderRecord(String identity, Map record) {
        def payload = record.payload
        if (!(payload instanceof Map) || !(payload.source in ['python', 'email', 'csv'])) throw new IllegalArgumentException('Invalid cached source')
        if (payload.kind == 'cancellation') {
            if (payload.keySet() != (['source', 'kind', 'order_id'] as Set) || payload.source != 'python' ||
                !(payload.order_id instanceof String) || !payload.order_id || identity != key(['python', 'cancellation', payload.order_id])) {
                throw new IllegalArgumentException('Invalid cached cancellation')
            }
        } else decodeOrders([(identity):record], payload.source as String)
    }

    static void validatePaymentRecord(String identity, Map record) {
        def payload = record.payload
        if (!(payload instanceof Map) || payload.source != 'python') throw new IllegalArgumentException('Invalid cached source')
        if (payload.kind == 'ledger') {
            if (payload.keySet() != (['source', 'kind', 'order_id', 'order_fingerprint', 'members'] as Set) ||
                !(payload.order_id instanceof String) || !payload.order_id || identity != key(['python', 'ledger', payload.order_id]) ||
                !(payload.order_fingerprint instanceof String) || !(payload.order_fingerprint ==~ /[a-f0-9]{64}/) ||
                !(payload.members instanceof Map) || !payload.members) throw new IllegalArgumentException('Invalid cached coverage')
            payload.members.each { member, fingerprint ->
                def components = JSON.readValue(member as String, List)
                if (components.size() != 3 || components[0] != 'python' || components[1] != 'payment' ||
                    !(components[2] instanceof String) || !components[2] ||
                    !(fingerprint instanceof String) || !(fingerprint ==~ /[a-f0-9]{64}/)) throw new IllegalArgumentException('Invalid cached coverage member')
            }
        } else if (payload.kind == 'observation') decodeObservations([(identity):record])
        else decodePayments([(identity):record], 'python')
    }

    static String purchaseKey(String source, String orderId) { key([source, 'purchase', orderId]) }

    static String orderKey(String source, AmazonOrder order) {
        if (!order.isReturn) return purchaseKey(source, order.orderId)
        // The date distinguishes unknown-occurrence groups without inventing an occurrence identity.
        key([source, 'refund', order.orderId, order.sourceOccurrence, order.sourceOccurrence ? null : order.orderDate])
    }

    private static String key(List values) { JSON.writeValueAsString(values) }
}
