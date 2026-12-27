package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.ObjectMapper

/** Complete v4 envelopes for tests that are not testing protocol corruption. */
class BridgeFixture {
    static Map envelope(Map fields = [:]) {
        Map outcomes = fields.outcomes ?: [orders:'success', payments:'not_requested']
        String payment = outcomes.payments
        Map capture = [mode:'history', requested_start:'2026-01-01', requested_end:'2026-12-31',
            observed_start:null, observed_end:null, page_count:payment == 'success' ? 1 : 0,
            validated_rows:0, rejected_rows:0, coverage:payment == 'success' ? 'exhausted' : 'unknown',
            order_ledgers_complete:false, terminal_stage:payment == 'not_requested' ? 'not_requested' : 'global_bootstrap',
            stop_reason:payment == 'success' ? 'source_terminal' : payment == 'not_requested' ? 'not_requested' : 'schema_failure',
            health:payment == 'success' ? 'loaded' : payment == 'not_requested' ? 'not_requested' : 'unavailable']
        Map actualCapture = fields.payment_capture ?: capture
        Map acquisition = [orders:[successful:outcomes.orders == 'success', failure:outcomes.orders in ['failed','partial'] ? 'source_failure' : 'none',
                stage:outcomes.orders == 'skipped' ? 'not_requested' : 'order_list'],
            payments:[successful:actualCapture.health == 'loaded',
                failure:actualCapture.health == 'load_failed' ? 'load_failure' : actualCapture.health == 'auth_required' ? 'authentication' : actualCapture.health == 'unavailable' ? actualCapture.stop_reason : 'none',
                stage:payment == 'not_requested' ? 'not_requested' : (actualCapture.terminal_stage.startsWith('order_ledger') ? 'ledger' : 'global')]]
        [schema_version:4, orders:[], outcomes:outcomes, cancellations:[], payment_observations:[], payment_capture:capture,
            acquisition:acquisition] + fields
    }

    static String json(Map fields = [:]) { new ObjectMapper().writeValueAsString(envelope(fields)) }

    static Map observation(Map changes = [:]) {
        [version:1, parser_version:'requests-v3', order_ids:['113-1234567-1234567'], date:'2026-12-09',
            signed_cents:-1000, currency:'USD', status:'settled', payment_identity:'python:visa:1234', source_id:null,
            multiplicity:1, ambiguous:false, stages:['global_bootstrap'], stop_reason:'intentional_first_page'] + changes
    }
}
