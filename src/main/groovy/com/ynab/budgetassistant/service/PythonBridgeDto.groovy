package com.ynab.budgetassistant.service

import com.fasterxml.jackson.annotation.JsonProperty

/** Order records within the coordinated v3 bridge envelope. */
class PythonBridgeOrder {
    @JsonProperty('order_number')
    String orderNumber
    @JsonProperty('order_placed_date')
    String orderPlacedDate
    @JsonProperty('grand_total')
    BigDecimal grandTotal
    @JsonProperty('payment_method')
    String paymentMethod
    @JsonProperty('payment_method_last_4')
    String paymentMethodLast4
    Boolean cancelled
    List<PythonBridgeItem> items
    @JsonProperty('financial_evidence')
    Map financialEvidence
    @JsonProperty('payment_events')
    List<Map> paymentEvents
}

class PythonBridgeItem {
    String title
    String asin
    BigDecimal price
    Integer quantity
}
