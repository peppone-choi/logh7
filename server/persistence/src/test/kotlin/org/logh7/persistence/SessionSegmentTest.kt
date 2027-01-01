package org.logh7.persistence

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import java.io.IOException
import java.nio.file.*
import java.time.LocalDateTime
import kotlin.test.*

/** The journal stays bounded, and no switch point, damage or recovery path loses a confirmed record. */
class SessionSegmentTest {
    @TempDir lateinit var directory: Path
    private val rules = SessionRules.load()
    private val fingerprint get() = SessionCodec.fingerprint(rules)
    private val session get() = directory.resolve("session")
    private val checkpoint get() = session.resolve("session.checkpoint")
    private val previous get() = session.resolve("session.checkpoint.previous")
    private fun open(records: Long = 4, bytes: Long = FileSessionStore.SEGMENT_BYTES, at: Path = session, failPoint: (StorePoint) -> Unit = {}) =
        localSessionStore(at, rules, 7, checkpointEvery = 3, segmentRecords = records, segmentBytes = bytes, failPoint = failPoint)
    private fun advance(store: FileSessionStore, elapsed: Long) = SessionAction.Advance(elapsed).let { action ->
        transitionSession(rules, store.load(), action).also { store.commit(action, it) }.state }
    /** The same records in memory: what any reopened store must hold after [count] of them. */
    private fun expected(count: Int): DurableWorldState = (1..count).fold(
        DurableWorldState(SessionSimulation(rules, 7).exportState())) { state, n -> transitionSession(rules, state, SessionAction.Advance(n * 250L)).state }
    private fun fill(count: Int, from: Int = 1, records: Long = 4, bytes: Long = FileSessionStore.SEGMENT_BYTES) =
        open(records, bytes).use { store -> for (n in from..count) advance(store, n * 250L) }
    private fun names(at: Path = session) = Files.list(at).use { files -> files.map { it.fileName.toString() }.filter { it != "session.lock" }.sorted().toList() }
    private fun segment(start: Int) = "session.journal.%020d".format(start)
    private fun base(path: Path = checkpoint) = SessionCodec.readCheckpoint(fingerprint, FileSessionStore.readFrames(path).single())
    private fun assertBlockedUnchanged() {
        fun contents() = Files.list(session).use { files -> files.toList() }.filter { it.fileName.toString() != "session.lock" }
            .associate { it.fileName.toString() to SessionCodec.digest(Files.readAllBytes(it)).toList() }
        val before = contents()
        assertFails { open().close() }
        assertEquals(before, contents())
    }

    @Test fun aLongRunKeepsOneFormerSegmentAndReplaysFromTheLastBase() {
        fill(18)
        assertEquals(listOf("session.checkpoint", "session.checkpoint.previous", segment(13), segment(17)), names())
        assertEquals(16L, base().baseSeq); assertEquals(expected(16), base().base)
        assertEquals(12L, base(previous).baseSeq); assertEquals(expected(16), base(previous).state)
        assertEquals(Files.size(session.resolve(segment(13))) + Files.size(session.resolve(segment(17))), FileSessionStore.journalBytes(session))
        open().use { store ->
            assertEquals(expected(18), store.load())
            assertEquals(expected(19), advance(store, 19 * 250L))
        }
    }
    @Test fun theByteLimitAlsoStartsASegment() {
        fill(3)
        val one = Files.size(session.resolve("session.journal")) / 3
        fill(9, from = 4, records = 1000, bytes = one * 5)
        assertEquals(listOf("session.checkpoint", "session.checkpoint.previous", "session.journal", segment(6)), names())
        open().use { assertEquals(expected(9), it.load()) }
    }
    @Test fun theOlderSingleJournalOpensAsItIsAndMovesToSegmentsWhileRunning() {
        fill(10, records = 1000)
        assertEquals(listOf("session.checkpoint", "session.journal"), names())
        assertEquals(3, base().schema)
        open(records = 1000).use { assertEquals(expected(10), it.load()) }
        assertEquals(3, base().schema, "an older release can still open a store that has not switched")
        fill(11, from = 11)
        assertEquals(listOf("session.checkpoint", "session.checkpoint.previous", "session.journal", segment(12)), names())
        assertEquals(4, base().schema)
        fill(15, from = 12)
        assertEquals(listOf("session.checkpoint", "session.checkpoint.previous", segment(12), segment(16)), names())
        open().use { assertEquals(expected(15), it.load()) }
    }
    @Test fun aFailureAtEveryPointReopensWithEveryConfirmedRecordAndKeepsGoing() {
        for (point in StorePoint.entries) for (failing in listOf(4, 8, 9)) {
            val at = directory.resolve("$point-$failing")
            var armed = false; var confirmed = 0; var failed = false
            open(at = at, failPoint = { if (armed && it == point) { armed = false; throw IOException("Injected at $point") } }).use { store ->
                for (n in 1..14) {
                    if (n == failing) armed = true
                    try { advance(store, n * 250L); confirmed = n } catch (_: IOException) { failed = true; break }
                }
            }
            open(at = at).use { store ->
                // The record whose commit failed may have survived, but it was never confirmed.
                val kept = (store.load().elapsed / 250).toInt()
                assertTrue(kept == confirmed || failed && kept == confirmed + 1, "$point at $failing kept $kept of $confirmed")
                assertEquals(expected(kept), store.load())
                for (n in kept + 1..24) advance(store, n * 250L)
            }
            open(at = at).use { assertEquals(expected(24), it.load()) }
            assertEquals(2, names(at).count { it.startsWith("session.journal") }, "$point at $failing: ${names(at)}")
        }
    }
    @Test fun aStoppedSwitchIsFinishedBeforeTheNextRecord() {
        open(failPoint = { if (it == StorePoint.SEGMENT_CREATED) throw IOException("Injected") }).use { store ->
            for (n in 1..3) advance(store, n * 250L)
            assertFailsWith<IOException> { advance(store, 1000) }
        }
        assertEquals(3, base().schema)
        open().close()
        assertEquals(4, base().schema, "a release without segments must be refused before anything enters the new segment")
        assertEquals(4L, base().baseSeq)
        open().use { assertEquals(expected(4), it.load()) }
    }
    @Test fun aDamagedCheckpointStopsTheServerAndThePreviousOneRecoversEveryRecord() {
        fill(18)
        val bytes = Files.readAllBytes(checkpoint)
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
        Files.write(checkpoint, bytes)
        assertBlockedUnchanged()
        // The documented operator steps.
        Files.move(checkpoint, session.resolve("session.checkpoint.damaged"))
        assertBlockedUnchanged()
        Files.move(previous, checkpoint)
        open().use { assertEquals(expected(18), it.load()); advance(it, 19 * 250L) }
        assertEquals(16L, base().baseSeq)
        assertEquals(expected(16), base(previous).state)
        open().use { assertEquals(expected(19), it.load()) }
    }
    @Test fun damageMissingSegmentsAndPartialTailsStillStopTheServer() {
        fill(18)
        val active = session.resolve(segment(17)); val saved = Files.readAllBytes(active)
        Files.write(active, saved + byteArrayOf(0)); assertBlockedUnchanged()
        Files.write(active, saved.copyOf(saved.size - 1)); assertBlockedUnchanged()
        Files.write(active, saved.clone().also { it[40] = (it[40].toInt() xor 1).toByte() }); assertBlockedUnchanged()
        Files.write(active, FileSessionStore.frame(FileSessionStore.readFrames(active.also { Files.write(it, saved) })[1])); assertBlockedUnchanged()
        Files.write(active, saved)
        // A later segment that does not follow the last record, and a missing one.
        val gap = session.resolve(segment(30)); Files.write(gap, byteArrayOf()); assertBlockedUnchanged(); Files.delete(gap)
        val aside = Files.move(active, session.resolve("aside")); assertBlockedUnchanged(); Files.move(aside, active)
        // The recovery checkpoint is checked at every start, while it can still be replaced from a backup.
        val spare = Files.readAllBytes(previous)
        val other = base(previous).let { it.copy(state = it.state.copy(acceptedCommands = 99)) }
        Files.write(previous, FileSessionStore.frame(SessionCodec.checkpoint(fingerprint, other))); assertBlockedUnchanged()
        Files.write(previous, spare.copyOf(spare.size - 1)); assertBlockedUnchanged()
        Files.write(previous, spare)
        open().use { assertEquals(expected(18), it.load()) }
    }
    @Test fun aLiveBackupCarriesBothSegmentsAndOpensAsAStore() {
        val characters = Files.writeString(directory.resolve("characters.properties"), "a=1\n")
        val world = Files.createDirectories(directory.resolve("world"))
        val backup = LiveStateBackup(characters, world, session, directory.resolve("backups"), keep = 1)
        val copied = open().use { store ->
            for (n in 1..18) advance(store, n * 250L)
            backup.finish(backup.copy(LocalDateTime.of(2027, 1, 1, 0, 0, 0)))
        }.resolve("session")
        assertEquals(names(), names(copied))
        open(at = copied).use { assertEquals(expected(18), it.load()) }
    }
}
