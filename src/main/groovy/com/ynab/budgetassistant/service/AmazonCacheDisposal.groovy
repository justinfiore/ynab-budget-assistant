package com.ynab.budgetassistant.service

import com.ynab.budgetassistant.config.Configuration
import org.slf4j.LoggerFactory
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import static java.nio.file.StandardOpenOption.WRITE

/** Explicit disposal is independent of the Amazon retrieval and enrichment gates. */
class AmazonCacheDisposal {
    private static final LOG = LoggerFactory.getLogger(AmazonCacheDisposal)

    static void disposeIfDisabled(Configuration config) {
        if (config.amazonCacheEnabled || config.isDryRun()) return
        Path journal = Paths.get(config.amazonJournalFile).toAbsolutePath().normalize()
        ['.orders-cache.json', '.payments-cache.json', '.payments-raw-cache.json'].each { suffix ->
            Path path = journal.resolveSibling(journal.fileName.toString() + suffix)
            try {
                // Do not create a directory or lock for an absent document.
                if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return
                Path lock = path.resolveSibling(path.fileName.toString() + '.lock')
                if (Files.notExists(lock, LinkOption.NOFOLLOW_LINKS)) {
                    try { Files.createFile(lock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString('rw-------'))) }
                    catch (FileAlreadyExistsException ignored) { }
                }
                checkFile(lock)
                FileChannel.open(lock, WRITE, LinkOption.NOFOLLOW_LINKS).withCloseable { channel ->
                    def held = channel.tryLock()
                    if (held == null) throw new IllegalStateException('Cache lock busy')
                    held.withCloseable {
                        if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                            checkFile(path)
                            Files.delete(path)
                        }
                    }
                }
            } catch (Exception ignored) {
                LOG.warn('Amazon cache disposal unavailable for {}; caching remains disabled', suffix.startsWith('.orders') ? 'orders' : 'payments')
            }
        }
    }

    private static void checkFile(Path path) {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            Files.getOwner(path, LinkOption.NOFOLLOW_LINKS) != Files.getOwner(Paths.get(System.getProperty('user.home'))) ||
            Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).any { it.name().startsWith('GROUP_') || it.name().startsWith('OTHERS_') }) {
            throw new IllegalStateException('Unsafe cache path')
        }
    }
}
