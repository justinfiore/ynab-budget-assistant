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
        Path cooldown = Path.of(journal.toString() + '.load-cooldown')
        [journal, orders, payments, cooldown].each {
            Files.writeString(it, 'fixture')
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString('rw-------'))
        }
        def config = new Configuration(amazonJournalFile:journal.toString(), amazonEnabled:false,
            amazonCacheEnabled:false, dryRun:dry)

        when:
        AmazonCacheDisposal.disposeIfDisabled(config)

        then:
        Files.exists(orders) == dry
        Files.exists(payments) == dry
        Files.readString(journal) == 'fixture'
        Files.readString(cooldown) == 'fixture'
        Files.exists(Path.of(orders.toString() + '.lock')) == !dry
        Files.exists(Path.of(payments.toString() + '.lock')) == !dry

        where:
        dry << [true, false]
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
        Path orders = Path.of(journal.toString() + '.orders-cache.json')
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
    }

    def 'unsafe cache paths are not followed or deleted and do not suppress the other file'() {
        given:
        Path journal = directory.toPath().resolve('journal')
        Path orders = Path.of(journal.toString() + '.orders-cache.json')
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
    }
}
