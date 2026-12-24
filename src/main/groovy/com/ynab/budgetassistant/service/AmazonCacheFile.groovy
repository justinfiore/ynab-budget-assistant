package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.DeserializationFeature
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import static java.nio.file.StandardOpenOption.*

/** Protected record store. Callers provide source-qualified, allowlisted payloads. */
class AmazonCacheFile {
    private static final LOG = LoggerFactory.getLogger(AmazonCacheFile)
    private static final ObjectMapper JSON = new ObjectMapper()
    private static final int LIMIT = 32 * 1024 * 1024
    private final Path path
    private final String scope
    private final int retentionDays
    private final LocalDate today
    private final Closure payloadValidator
    private final String part
    private final int version

    AmazonCacheFile(Path path, String scope, int retentionDays, Clock clock = Clock.systemUTC(), Closure payloadValidator = null, int version = 1) {
        if (!scope || retentionDays <= 0) throw new IllegalArgumentException('Invalid cache configuration')
        this.path = path.toAbsolutePath().normalize()
        this.scope = scope
        this.retentionDays = retentionDays
        this.today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
        this.payloadValidator = payloadValidator
        this.part = path.fileName.toString().contains('payments') ? 'payments' : 'orders'
        this.version = version
    }

    /** Missing input means no successful observation; empty input is a qualified empty observation. */
    Map<String, Map> assemble(Map<String, Map> incoming, boolean dryRun, Map<String, String> invalidated = [:]) {
        try {
            if (dryRun) return merge(read(), incoming, invalidated)
            Files.createDirectories(path.parent)
            Path lock = path.resolveSibling(path.fileName.toString() + '.lock')
            if (Files.notExists(lock, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.createFile(lock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString('rw-------'))) }
                catch (FileAlreadyExistsException ignored) { }
            }
            checkFile(lock)
            return FileChannel.open(lock, WRITE, LinkOption.NOFOLLOW_LINKS).withCloseable { channel ->
                def held = channel.tryLock()
                if (held == null) throw new IllegalStateException('Cache lock busy')
                held.withCloseable {
                    Map old = read()
                    Map result = merge(old, incoming, invalidated)
                    if (result != old) {
                        byte[] data = JSON.writeValueAsBytes([version:version, scope:scope, records:result])
                        if (data.length > LIMIT) throw new IllegalStateException('Cache size limit')
                        ProtectedJournal.atomic(path, data)
                    }
                    result
                }
            }
        } catch (Exception error) {
            String reason = error instanceof com.fasterxml.jackson.core.JacksonException ? 'malformed_document' :
                error instanceof java.nio.channels.OverlappingFileLockException ? 'lock_busy' :
                error instanceof java.io.IOException ? 'io_failure' : 'unsafe_or_incompatible_state'
            LOG.warn('Amazon retrieval cache unavailable: part={} reason={}', part, reason)
            return [:]
        }
    }

    private Map read() {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return [:]
        checkFile(path)
        byte[] bytes
        FileChannel.open(path, READ, LinkOption.NOFOLLOW_LINKS).withCloseable { channel ->
            if (channel.size() > LIMIT) throw new IllegalStateException('Cache size limit')
            ByteArrayOutputStream output = new ByteArrayOutputStream()
            ByteBuffer buffer = ByteBuffer.allocate(8192)
            while (channel.read(buffer) != -1) {
                buffer.flip()
                byte[] part = new byte[buffer.remaining()]
                buffer.get(part)
                output.write(part)
                if (output.size() > LIMIT) throw new IllegalStateException('Cache size limit')
                buffer.clear()
            }
            bytes = output.toByteArray()
        }
        Map document = JSON.readerFor(Map).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(bytes)
        if (document.keySet() != (['version', 'scope', 'records'] as Set) || !(document.version instanceof Integer) || document.version != version ||
            document.scope != scope || !(document.records instanceof Map)) throw new IllegalStateException('Invalid cache document')
        validate(document.records as Map)
        document.records as Map
    }

    private Map merge(Map old, Map incoming, Map invalidated) {
        Map result = old.findAll { key, record -> retained(record.source_date as String) }
        LOG.info('Amazon cache retention: part={} retained={} expired_or_invalid_date={}', part, result.size(), old.size() - result.size())
        incoming?.each { key, record ->
            if (validRecord(key, record) && retained(record.source_date as String) && (!result[key] ||
                !Instant.parse(record.observed_at as String).isBefore(Instant.parse(result[key].observed_at as String)))) {
                result[key] = preserveConflict(result[key] as Map, record as Map)
            }
        }
        invalidated.each { key, observedAt ->
            if (!(key instanceof String) || !(observedAt instanceof String)) throw new IllegalStateException('Invalid cache invalidation')
            Instant observed = Instant.parse(observedAt)
            if (result[key] && !observed.isBefore(Instant.parse(result[key].observed_at as String))) result.remove(key)
        }
        result
    }

    private static Map preserveConflict(Map previous, Map incoming) {
        if (!(previous?.payload instanceof Map) || !(incoming.payload instanceof Map) ||
            previous.payload.kind != incoming.payload.kind ||
            !(previous.payload.observations instanceof List) || !(incoming.payload.observations instanceof List)) return incoming
        List old = previous.payload.observations
        List fresh = incoming.payload.observations
        String kind = incoming.payload.kind
        if (kind == 'observation') {
            return new LinkedHashMap(incoming) + [payload:new LinkedHashMap(incoming.payload as Map) +
                [observations:AmazonPaymentObservations.merge(old, fresh)]]
        }
        boolean unknownRefund = kind == 'refund' && fresh.every { it instanceof Map && !it.occurrence }
        if (unknownRefund) {
            // A narrow response cannot prove that an indistinguishable earlier notice disappeared.
            fresh = (old + fresh).unique().collectMany { observation ->
                Collections.nCopies(Math.max(old.count(observation), fresh.count(observation)), observation)
            }
        }
        boolean conflicting
        if (kind == 'purchase') {
            conflicting = previous.source_date != incoming.source_date || old.any { earlier ->
                earlier.financial?.conflicting_source == true || fresh.any { later ->
                    ['total', 'order_date'].any { earlier[it] != later[it] } ||
                    (earlier.items && later.items && earlier.items != later.items) ||
                    ['currency','payment_identity','full_total_cents','gift_cents','reward_cents','items','adjustments'].any { field ->
                        earlier.financial?.get(field) != null && later.financial?.get(field) != null && earlier.financial[field] != later.financial[field]
                    }
                }
            }
        } else if (kind == 'payment') {
            conflicting = old.size() != fresh.size() || old.any { earlier ->
                earlier.competition_reason == 'conflicting_observation' || fresh.any { later ->
                    ['order_id','date','signed_cents','currency','payment_identity'].any { earlier[it] != later[it] }
                }
            }
            if (old.size() > fresh.size()) fresh = old
        } else if (kind == 'refund') {
            conflicting = !unknownRefund && (old != fresh || old.any { it.refund?.conflicting_source == true })
        } else return incoming
        if (!conflicting && !unknownRefund) return incoming
        Map result = new LinkedHashMap(incoming)
        result.payload = new LinkedHashMap(incoming.payload as Map)
        if (kind == 'payment') result.source_date = fresh*.date.min()
        result.payload.observations = fresh.collect { observation ->
            Map copy = new LinkedHashMap(observation as Map)
            if (conflicting && kind == 'purchase') copy.financial = new LinkedHashMap(observation.financial as Map) + [conflicting_source:true]
            if (conflicting && kind == 'refund') copy.refund = new LinkedHashMap(observation.refund as Map) + [conflicting_source:true, complete:false]
            if (conflicting && kind == 'payment') copy += [complete:false, competition_only:true, competition_reason:'conflicting_observation']
            copy
        }
        result
    }

    private void validate(Map records) {
        records.each { key, record ->
            if (!validRecord(key, record)) throw new IllegalStateException('Invalid cache record')
        }
    }

    private boolean validRecord(Object key, Object record) {
        if (!(key instanceof String) || !key || !(record instanceof Map) ||
            record.keySet() != (['source_date', 'observed_at', 'payload'] as Set) ||
            !(record.source_date instanceof String) || !(record.observed_at instanceof String) ||
            !(record.payload instanceof Map || record.payload instanceof List)) return false
        try {
            LocalDate.parse(record.source_date as String)
            Instant.parse(record.observed_at as String)
            if (payloadValidator != null) payloadValidator(key, record)
            return true
        } catch (Exception ignored) { return false }
    }

    private boolean retained(String date) {
        LocalDate value = LocalDate.parse(date)
        !value.isAfter(today) && value.isAfter(today.minusDays(retentionDays))
    }

    private static void checkFile(Path file) {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isReadable(file) || Files.getOwner(file, LinkOption.NOFOLLOW_LINKS) != Files.getOwner(Paths.get(System.getProperty('user.home'))) ||
            Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).any { it.name().startsWith('GROUP_') || it.name().startsWith('OTHERS_') }) {
            throw new IllegalStateException('Unsafe cache path')
        }
    }
}
