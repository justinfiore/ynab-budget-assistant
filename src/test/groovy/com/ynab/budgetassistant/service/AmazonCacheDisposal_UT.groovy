package com.ynab.budgetassistant.service

import com.ynab.budgetassistant.config.Configuration
import spock.lang.Specification
import spock.lang.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class AmazonCacheDisposal_UT extends Specification {
    @TempDir File directory

    def 'disabled cache removes only protected documents even when Amazon is paused'() {
        given:
        Path journal = directory.toPath().resolve('journal')
        Path orders = Path.of(journal.toString() + '.orders-cache.json')
        Path payments = Path.of(journal.toString() + '.payments-cache.json')
        Path rawPayments = Path.of(journal.toString() + '.payments-raw-cache.json')
        Path cooldown = Path.of(journal.toString() + '.load-cooldown')
        [journal, orders, payments, rawPayments, cooldown].each {
            Files.writeString(it, 'fixture')
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString('rw-------'))
        }
        def config = new Configuration(amazonJournalFile:journal.toString(), amazonEnabled:false,
            amazonCacheEnabled:enabled, dryRun:dry)

        when:
        AmazonCacheDisposal.disposeIfDisabled(config)

        then:
        Files.exists(orders) == (dry || enabled)
        Files.exists(payments) == (dry || enabled)
        Files.exists(rawPayments) == (dry || enabled)
        Files.readString(journal) == 'fixture'
        Files.readString(cooldown) == 'fixture'
        Files.exists(Path.of(orders.toString() + '.lock')) == (!dry && !enabled)
        Files.exists(Path.of(payments.toString() + '.lock')) == (!dry && !enabled)
        Files.exists(Path.of(rawPayments.toString() + '.lock')) == (!dry && !enabled)

        where:
        dry   | enabled
        true  | false
        false | false
        true  | true
        false | true
    }

    def 'missing documents create no disposal locks'() {
        given:
        Path journal = directory.toPath().resolve('journal')

        when:
        AmazonCacheDisposal.disposeIfDisabled(new Configuration(amazonJournalFile:journal.toString(), amazonCacheEnabled:false))

        then:
        directory.list().length == 0
    }

    def 'lock contention and deletion failure leave documents unused and intact'() {
        given:
        Path journal = directory.toPath().resolve('journal')
        Path orders = Path.of(journal.toString() + suffix)
        Path lock = Path.of(orders.toString() + '.lock')
        [orders, lock].each {
            Files.writeString(it, 'fixture')
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString('rw-------'))
        }
        def config = new Configuration(amazonJournalFile:journal.toString(), amazonCacheEnabled:false)
        def permissions = Files.getPosixFilePermissions(directory.toPath())

        when:
        java.nio.channels.FileChannel.open(lock, java.nio.file.StandardOpenOption.WRITE).withCloseable { channel ->
            channel.lock().withCloseable { AmazonCacheDisposal.disposeIfDisabled(config) }
        }

        then:
        Files.readString(orders) == 'fixture'

        when:
        try {
            Files.setPosixFilePermissions(directory.toPath(), PosixFilePermissions.fromString('r-x------'))
            AmazonCacheDisposal.disposeIfDisabled(config)
        } finally { Files.setPosixFilePermissions(directory.toPath(), permissions) }

        then:
        Files.readString(orders) == 'fixture'
        !Files.exists(journal)
        !Files.exists(Path.of(journal.toString() + '.load-cooldown'))

        where:
        suffix << ['.orders-cache.json', '.payments-raw-cache.json']
    }

    def 'unsafe cache paths are not followed or deleted and do not suppress the other file'() {
        given:
        Path journal = directory.toPath().resolve('journal')
        Path orders = Path.of(journal.toString() + suffix)
        Path payments = Path.of(journal.toString() + '.payments-cache.json')
        Files.writeString(journal, 'protected')
        Files.createSymbolicLink(orders, journal)
        Files.writeString(payments, 'fixture')
        Files.setPosixFilePermissions(payments, PosixFilePermissions.fromString('rw-------'))

        when:
        AmazonCacheDisposal.disposeIfDisabled(new Configuration(amazonJournalFile:journal.toString(), amazonCacheEnabled:false))

        then:
        Files.isSymbolicLink(orders)
        Files.readString(journal) == 'protected'
        !Files.exists(payments)

        where:
        suffix << ['.orders-cache.json', '.payments-raw-cache.json']
    }

    def 'raw payment disposal rejects unsafe permissions and symbolic locks'() {
        given:
        Path journal = directory.toPath().resolve('journal')
        Path raw = Path.of(journal.toString() + '.payments-raw-cache.json')
        Path lock = Path.of(raw.toString() + '.lock')
        Files.writeString(raw, 'fixture')
        Files.setPosixFilePermissions(raw, PosixFilePermissions.fromString(unsafe == 'document' ? 'rw-r-----' : 'rw-------'))
        if (unsafe == 'symlink') {
            Files.writeString(journal, 'protected')
            Files.createSymbolicLink(lock, journal)
        } else {
            Files.writeString(lock, '')
            Files.setPosixFilePermissions(lock, PosixFilePermissions.fromString(unsafe == 'lock' ? 'rw-r-----' : 'rw-------'))
        }

        when:
        AmazonCacheDisposal.disposeIfDisabled(new Configuration(amazonJournalFile:journal.toString(), amazonCacheEnabled:false))

        then:
        Files.readString(raw) == 'fixture'
        if (unsafe == 'symlink') {
            assert Files.isSymbolicLink(lock)
            assert Files.readString(journal) == 'protected'
        }

        where:
        unsafe << ['document', 'lock', 'symlink']
    }
}
