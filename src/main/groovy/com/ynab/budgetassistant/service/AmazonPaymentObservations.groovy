package com.ynab.budgetassistant.service

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Non-authoritative facts shared by the bridge boundary, cache and write veto. */
class AmazonPaymentObservations {
    static final List STAGES = ['global_bootstrap','global_continuation','order_ledger_bootstrap','order_ledger_continuation']
    static final List REASONS = ['not_requested','intentional_first_page','source_terminal','date_boundary',
        'repeated_cursor','missing_cursor','unordered_history','page_budget','time_budget','schema_failure',
        'authentication','load_failure','transport_failure']
    static final List FACTS = ['order_ids','date','signed_cents','currency','status','payment_identity','source_id']
    private static final Set KEYS = (FACTS + ['version','parser_version','multiplicity','ambiguous','stages','stop_reason']).toSet()

    static Map validate(Map row) {
        if (row.keySet() != KEYS || row.version != 1 || row.parser_version != 'requests-v3' ||
            !(row.order_ids instanceof List) || row.order_ids.size() > 50 ||
            row.order_ids.any { !(it instanceof String) || !(it ==~ /(?:[0-9]{3}|D[0-9]{2})-[0-9]{7}-[0-9]{7}/) } ||
            row.order_ids != row.order_ids.unique(false).sort(false) ||
            !(row.status in ['settled','pending','unknown']) ||
            (row.currency != null && (!(row.currency instanceof String) || !(row.currency ==~ /[A-Z]{3}/))) ||
            !(row.multiplicity instanceof Integer) || row.multiplicity < 1 || row.multiplicity > 20000 ||
            !(row.ambiguous instanceof Boolean) || (row.multiplicity > 1 && !row.ambiguous) ||
            !(row.stages instanceof List) || !row.stages || row.stages.size() > 4 || !STAGES.containsAll(row.stages) ||
            !(row.stop_reason in REASONS) ||
            (row.signed_cents != null && !(row.signed_cents instanceof Integer || row.signed_cents instanceof Long)) ||
            (row.payment_identity != null && (!(row.payment_identity instanceof String) || !(row.payment_identity ==~ /python:[a-z0-9 -]{1,80}:\d{4}/))) ||
            (row.source_id != null && (!(row.source_id instanceof String) || !(row.source_id ==~ /[A-Za-z0-9_-]{1,128}/)))) {
            throw new IllegalArgumentException('Invalid payment observation')
        }
        if (row.date != null && (!(row.date instanceof String) || LocalDate.parse(row.date).toString() != row.date)) {
            throw new IllegalArgumentException('Invalid observation date')
        }
        new LinkedHashMap(row)
    }

    /** Repeated captures retain the largest observed multiplicity, never sum snapshots. */
    static List<Map> merge(List<Map> before, List<Map> after) {
        Map groups = [:]
        (before + after).each { row ->
            String key = ItemClassificationService.fingerprint(row.subMap(FACTS))
            Map old = groups[key]
            groups[key] = old ? new LinkedHashMap(row) + [multiplicity:Math.max(old.multiplicity as int, row.multiplicity as int),
                ambiguous:old.ambiguous || row.ambiguous, stages:(old.stages + row.stages).unique().sort()] : new LinkedHashMap(row)
        }
        groups.values().groupBy { ItemClassificationService.fingerprint(it.subMap(FACTS - ['source_id'])) }.values().each { copies ->
            if (copies.size() > 1) copies.each { it.ambiguous = true }
        }
        groups.values() as List<Map>
    }

    /** An exact corroborating copy does not compete. Unknown overlap can only veto. */
    static boolean conflicts(Map row, Map event) {
        boolean sameOrder = row.order_ids.contains(event.order_id)
        if (row.signed_cents != null && event.signed_cents != null &&
            (row.signed_cents < 0) != (event.signed_cents < 0)) return false
        boolean near = false
        try { near = Math.abs(ChronoUnit.DAYS.between(LocalDate.parse(row.date as String), LocalDate.parse(event.date as String))) <= 14 }
        catch (Exception ignored) { }
        if (!sameOrder && !(near && row.signed_cents != null && row.signed_cents == event.signed_cents)) return false
        !corroborates(row, event)
    }

    static boolean corroborates(Map row, Map event) {
        boolean sameDate = row.date != null && row.date in ([event.date] + (event.matching_dates ?: []))
        if (event.source == 'order' && row.date && event.date) {
            long delay = ChronoUnit.DAYS.between(LocalDate.parse(event.date as String), LocalDate.parse(row.date as String))
            sameDate = delay >= 0 && delay <= 5
        }
        row.order_ids == [event.order_id] && sameDate && row.signed_cents == event.signed_cents &&
            row.currency == 'USD' && row.status == 'settled' && row.payment_identity != null &&
            row.payment_identity == event.payment_identity && row.multiplicity == 1 && !row.ambiguous
    }
}
