package com.ynab.budgetassistant.service

import spock.lang.Specification
import spock.lang.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class AmazonCacheFile_UT extends Specification {
    @TempDir File directory

    private AmazonCacheFile store(String date, int days = 10, String scope = 'scope') {
        new AmazonCacheFile(directory.toPath().resolve('orders.json'), scope, days,
            Clock.fixed(Instant.parse(date + 'T12:00:00Z'), ZoneOffset.UTC))
    }

    private static Map record(String date, String observed, Object payload = [value:'fixture']) {
        [source_date:date, observed_at:observed, payload:payload]
    }

    def 'empty observations do not create a cache but pruning persists an empty existing cache'() {
        given:
        Path path = directory.toPath().resolve('orders.json')
        def expired = record('2026-11-01', '2026-11-01T12:00:00Z')
        def current = record('2026-12-09', '2026-12-10T12:00:00Z')

        expect:
        store('2026-12-10').assemble(null, false).isEmpty()
        store('2026-12-10').assemble([:], false).isEmpty()
        store('2026-12-10').assemble([old:expired], false).isEmpty()
        !Files.exists(path)
        store('2026-12-10').assemble([id:current], false).containsKey('id')
        Files.exists(path)
        store('2026-12-20').assemble(null, false).isEmpty()
        Files.exists(path)
        new com.fasterxml.jackson.databind.ObjectMapper().readValue(path.toFile(), Map).records == [:]
    }

    def 'source dates expire at the UTC calendar boundary despite repeated observations'() {
        given:
        def first = record('2026-12-01', '2026-12-01T12:00:00Z')
        def replacement = record('2026-12-01', '2026-12-10T12:00:00Z', [value:'new'])

        expect:
        store('2026-12-01').assemble([id:first], false).keySet() == ['id'] as Set
        store('2026-12-10').assemble([id:replacement], false).id.payload.value == 'new'
        store('2026-12-11').assemble([id:replacement], false).isEmpty()
        store('2026-12-11').assemble(null, true).isEmpty()
    }

    def 'newer observations win and scope changes never overwrite protected state'() {
        given:
        Path path = directory.toPath().resolve('orders.json')
        def newer = record('2026-12-09', '2026-12-10T12:00:00Z', [value:'new'])
        def older = record('2026-12-09', '2026-12-09T12:00:00Z', [value:'old'])
        store('2026-12-10').assemble([id:newer], false)
        byte[] before = Files.readAllBytes(path)

        expect:
        store('2026-12-10').assemble([id:older], false).id.payload.value == 'new'
        store('2026-12-10', 10, 'other').assemble([id:older], false).isEmpty()
        Arrays.equals(before, Files.readAllBytes(path))
        Files.getPosixFilePermissions(path) == PosixFilePermissions.fromString('rw-------')
    }

    def 'invalid future and expired source dates do not suppress valid records'() {
        given:
        def now = '2026-12-10T12:00:00Z'
        def records = [valid:record('2026-12-08', now), old:record('2026-11-10', now),
                       future:record('2026-12-11', now), invalid:record('not-a-date', now),
                       missing:record(null, now)]

        expect:
        store('2026-12-10').assemble(records, false).keySet() == ['valid'] as Set
        store('2026-12-11', 3).assemble(null, false).isEmpty()
    }

    def 'newer invalidation removes retained facts without allowing an older run to delete newer observations'() {
        given:
        def now = '2026-12-10T12:00:00Z'
        def original = record('2026-12-08', now)
        store('2026-12-10').assemble([id:original], false)
        Path path = directory.toPath().resolve('orders.json')
        byte[] before = Files.readAllBytes(path)

        expect:
        store('2026-12-10').assemble(null, false, [id:'2026-12-09T12:00:00Z']).containsKey('id')
        store('2026-12-10').assemble(null, true, [id:'2026-12-10T13:00:00Z']).isEmpty()
        Arrays.equals(before, Files.readAllBytes(path))
        store('2026-12-10').assemble(null, false, [id:'2026-12-10T13:00:00Z']).isEmpty()
        store('2026-12-10').assemble(null, true).isEmpty()
    }

    def 'dry run does not create or prune files and unsafe files remain untouched'() {
        given:
        Path path = directory.toPath().resolve('orders.json')
        Path target = directory.toPath().resolve('target')
        def incoming = [id:record('2026-12-01', '2026-12-01T12:00:00Z')]

        expect:
        store('2026-12-01').assemble(incoming, true).keySet() == ['id'] as Set
        !Files.exists(path)
        !Files.exists(Path.of(path.toString() + '.lock'))

        when:
        Files.writeString(target, 'untouched')
        Files.createSymbolicLink(path, target)

        then:
        store('2026-12-01').assemble(incoming, false).isEmpty()
        Files.isSymbolicLink(path)
        Files.readString(target) == 'untouched'
    }

    def 'rejected documents remain untouched for #kind'() {
        given:
        Path path = directory.toPath().resolve('orders.json')
        store('2026-12-10').assemble([id:record('2026-12-09', '2026-12-10T12:00:00Z')], false)
        switch (kind) {
            case 'permissions': Files.setPosixFilePermissions(path, PosixFilePermissions.fromString('rw-r--r--')); break
            case 'oversized': new RandomAccessFile(path.toFile(), 'rw').withCloseable { it.setLength(32L * 1024 * 1024 + 1) }; break
            case 'directory': Files.delete(path); Files.createDirectory(path); break
            case 'version': Files.writeString(path, '{"version":2,"scope":"scope","records":{}}'); break
            case 'trailing': Files.writeString(path, Files.readString(path) + '{}'); break
            default: Files.writeString(path, '{broken')
        }
        byte[] before = kind == 'directory' ? null : Files.readAllBytes(path)

        expect:
        store('2026-12-10').assemble([other:record('2026-12-09', '2026-12-10T13:00:00Z')], false).isEmpty()
        kind == 'directory' ? Files.isDirectory(path) : Arrays.equals(before, Files.readAllBytes(path))

        where:
        kind << ['permissions', 'oversized', 'directory', 'version', 'trailing', 'malformed']
    }

    def 'lock contention and failed atomic replacement preserve the prior document'() {
        given:
        Path path = directory.toPath().resolve('orders.json')
        store('2026-12-10').assemble([id:record('2026-12-09', '2026-12-10T12:00:00Z')], false)
        byte[] before = Files.readAllBytes(path)
        def next = [id:record('2026-12-09', '2026-12-10T13:00:00Z', [value:'updated'])]
        def lockPath = Path.of(path.toString() + '.lock')

        expect:
        java.nio.channels.FileChannel.open(lockPath, java.nio.file.StandardOpenOption.WRITE).withCloseable { channel ->
            channel.lock().withCloseable { store('2026-12-10').assemble(next, false).isEmpty() }
        }
        Arrays.equals(before, Files.readAllBytes(path))

        when:
        def permissions = Files.getPosixFilePermissions(directory.toPath())
        Map result
        try {
            Files.setPosixFilePermissions(directory.toPath(), PosixFilePermissions.fromString('r-x------'))
            result = store('2026-12-10').assemble(next, false)
        } finally { Files.setPosixFilePermissions(directory.toPath(), permissions) }

        then:
        result.isEmpty()
        Arrays.equals(before, Files.readAllBytes(path))
    }
}
