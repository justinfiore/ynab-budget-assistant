package com.ynab.budgetassistant.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.ynab.budgetassistant.config.Configuration
import org.slf4j.LoggerFactory
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import static java.nio.file.StandardOpenOption.WRITE

/** Retrieval health stays separate from enrichment intent. */
class AmazonLoadCooldown {
    enum State { READY, ACTIVE, UNSAFE }
    private static final LOG = LoggerFactory.getLogger(AmazonLoadCooldown)
    private static final ObjectMapper JSON = new ObjectMapper()
    final Path path
    final String source
    private final Configuration config
    private final Clock clock
    private final Instant started
    private Instant fetchStarted
    private Map record
    private boolean unsafe

    AmazonLoadCooldown(Configuration config, Clock clock = Clock.systemUTC(), String source = 'payments') {
        if (!(source in ['orders', 'payments'])) throw new IllegalArgumentException('Unsupported cooldown source')
        this.source = source
        this.config = config
        this.clock = clock
        this.started = clock.instant()
        path = Paths.get(config.amazonJournalFile + (source == 'payments' ? '.load-cooldown' : '.orders-load-cooldown')).toAbsolutePath().normalize()
        readRecord()
    }

    private static void checkFile(Path file) {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
            Files.size(file) > 32 * 1024 * 1024 || !Files.isReadable(file) ||
            Files.getOwner(file) != Files.getOwner(Paths.get(System.getProperty('user.home'))) ||
            Files.getPosixFilePermissions(file).any { it.name().startsWith('GROUP_') || it.name().startsWith('OTHERS_') }) {
            throw new IllegalStateException('Unsafe cooldown')
        }
    }

    private void readRecord() {
        record = null
        unsafe = false
        try {
            if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                checkFile(path)
                record = JSON.readValue(Files.readAllBytes(path), Map)
                if (record.version != 1 || record.failure_class != (source == 'payments' ? 'transaction_load_failure' : 'order_load_failure') ||
                    !(record.consecutive_count instanceof Integer) || record.consecutive_count < 1 ||
                    !Instant.parse(record.expires_at).isAfter(Instant.parse(record.started_at))) {
                    throw new IllegalStateException('Unsupported cooldown')
                }
            }
        } catch (Exception ignored) { unsafe = true }
    }

    /** Serialize retrieval and its health update, without waiting on another run. */
    boolean locked(Closure action, boolean allowActive = false) {
        FileChannel channel
        def held
        try {
            Files.createDirectories(path.parent)
            Path lock = path.resolveSibling(path.fileName.toString() + '.lock')
            if (Files.notExists(lock, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.createFile(lock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString('rw-------'))) }
                catch (FileAlreadyExistsException ignored) { }
            }
            checkFile(lock)
            channel = FileChannel.open(lock, WRITE, LinkOption.NOFOLLOW_LINKS)
            held = channel.tryLock()
        } catch (Exception ignored) {
            channel?.close()
            LOG.warn('Amazon retrieval lock is busy or unsafe; skipping Amazon only')
            return false
        }
        channel.withCloseable {
            if (held == null) {
                LOG.info('Amazon retrieval lock is busy; skipping Amazon only')
                return false
            }
            held.withCloseable {
                readRecord()
                if (state == State.UNSAFE || (state == State.ACTIVE && !allowActive)) {
                    shouldSkip()
                    return false
                }
                if (state == State.READY) beginFetch()
                action()
                true
            }
        }
    }

    boolean shouldSkip() {
        State state = getState()
        if (state == State.UNSAFE) {
            LOG.warn('Amazon cooldown record is unsafe or unsupported; skipping Amazon only')
            return true
        }
        if (state == State.ACTIVE) {
            LOG.info('Amazon cooldown source={} reason={} active count={} expiry={}', source, record.failure_class, record.consecutive_count, record.expires_at)
            return true
        }
        false
    }

    State getState() {
        if (unsafe) return State.UNSAFE
        if (record && started.isBefore(Instant.parse(record.expires_at))) return State.ACTIVE
        State.READY
    }

    void beginFetch() { fetchStarted = clock.instant() }

    void failed() {
        if (config.isDryRun() || unsafe) {
            LOG.info('Amazon cooldown source={} action=unchanged reason={}; failure not persisted', source, unsafe ? 'unsafe_state' : 'dry_run')
            return
        }
        int count = ((record?.consecutive_count ?: 0) as int) + 1
        long hours = Math.min(1L << Math.min(count - 1, 31), config.amazonTransactionLoadBackoffMaxHours as long)
        Instant since = fetchStarted ?: started
        Map next = [version:1, failure_class:source == 'payments' ? 'transaction_load_failure' : 'order_load_failure', consecutive_count:count,
                    started_at:since.toString(), expires_at:since.plusSeconds(hours * 3600).toString()]
        Files.createDirectories(path.parent)
        ProtectedJournal.atomic(path, JSON.writeValueAsBytes(next))
        record = next
        LOG.warn('Amazon cooldown source={} action=increment reason={} prior_count={} count={} expiry={}', source, next.failure_class, count - 1, count, next.expires_at)
    }

    void recovered() {
        if (config.isDryRun() || unsafe) {
            LOG.info('Amazon cooldown source={} action=unchanged reason={}; recovery not persisted', source, unsafe ? 'unsafe_state' : 'dry_run')
            return
        }
        if (!record) {
            LOG.info('Amazon cooldown source={} qualified live success resets failure history count=0 expiry=none', source)
            return
        }
        Files.delete(path)
        LOG.info('Amazon cooldown source={} reason={} resumed fetch recovered count={} expiry={}; cooldown cleared',
            source, record.failure_class, record.consecutive_count, record.expires_at)
        record = null
    }
}
