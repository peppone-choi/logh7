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
    private fun put(path: Path, value: SessionCodec.Checkpoint, rules: String = fingerprint) =
        Files.write(path, FileSessionStore.frame(SessionCodec.checkpoint(rules, value), SessionCodec.MAX_CHECKPOINT_FRAME))
    private fun damage(path: Path) = Files.write(path, Files.readAllBytes(path).also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() })
    private fun setAside() = Files.move(checkpoint, session.resolve("session.checkpoint.damaged"))
    /** Stops a new store at [point] of the switch after record [failing]. */
    private fun stopAt(point: StorePoint, failing: Int = 4, at: Path = session) {
        var armed = false
        open(at = at, failPoint = { if (armed && it == point) throw IOException("Injected at $point") }).use { store ->
            for (n in 1 until failing) advance(store, n * 250L)
            armed = true
            assertFailsWith<IOException> { advance(store, failing * 250L) }
        }
    }
    /** Damage must name the recovery steps and every other refusal must not. */
    private fun assertBlockedUnchanged(message: String? = null) {
        fun contents() = Files.list(session).use { files -> files.toList() }.filter { it.fileName.toString() != "session.lock" }
            .associate { it.fileName.toString() to SessionCodec.digest(Files.readAllBytes(it)).toList() }
        val before = contents()
        val failure = assertFails { open().close() }
        if (message != null) assertContains(failure.message.orEmpty(), message)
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
                assertEquals(1, store.opening.size, "$point at $failing: ${store.opening}")
                for (n in kept + 1..17) advance(store, n * 250L)
            }
            open(at = at).use { assertEquals(expected(17), it.load()) }
            assertEquals(2, names(at).count { it.startsWith("session.journal") }, "$point at $failing: ${names(at)}")
        }
    }
    @Test fun aStoppedSwitchIsFinishedBeforeTheNextRecord() {
        stopAt(StorePoint.SEGMENT_CREATED)
        assertEquals(3, base().schema)
        open().close()
        assertEquals(4, base().schema, "a release without segments must be refused before anything enters the new segment")
        assertEquals(4L, base().baseSeq)
        open().use { assertEquals(expected(4), it.load()) }
    }
    @Test fun aSecondStopWhileTheSwitchIsFinishedAtStartLosesNothing() {
        // The start itself stops at each point, first after a stopped switch and then during a recovery.
        for (recovery in listOf(false, true)) for (point in StorePoint.entries.filter { it >= StorePoint.PREVIOUS_FORCED && it != StorePoint.SEGMENT_CREATED }) {
            val at = directory.resolve("$recovery-$point")
            stopAt(StorePoint.SEGMENT_CREATED, failing = 8, at = at)
            if (recovery) Files.move(at.resolve("session.checkpoint"), at.resolve("session.checkpoint.damaged"))
            assertFailsWith<IOException>("$recovery $point") { open(at = at, failPoint = { if (it == point) throw IOException("Injected at $point") }).close() }
            open(at = at).use { store ->
                assertEquals(expected(8), store.load(), "$recovery $point")
                for (n in 9..13) advance(store, n * 250L)
            }
            open(at = at).use { assertEquals(expected(13), it.load()); assertEquals(1, it.opening.size) }
        }
    }
    @Test fun recoveryIsRefusedWhenTheCurrentSegmentIsMissing() {
        fill(18)
        damage(checkpoint); setAside()
        val active = session.resolve(segment(17)); val saved = Files.readAllBytes(active)
        Files.delete(active)
        assertBlockedUnchanged("the journal segment after record 16 is missing")
        Files.write(active, saved)
        open().use { assertEquals(expected(18), it.load()) }
    }
    @Test fun aFirstSwitchStoppedBeforeItsSegmentOpensWithoutRecovery() {
        stopAt(StorePoint.PREVIOUS_RENAMED)
        assertEquals(listOf("session.checkpoint", "session.checkpoint.previous", "session.journal"), names())
        open().use { assertEquals(expected(4), it.load()); assertEquals(1, it.opening.size) }
        // With the checkpoint gone too, this looks the same as a lost segment: refuse instead of guessing.
        setAside(); assertBlockedUnchanged("the journal segment after record 4 is missing")
    }
    @Test fun onlyDamageLeadsToTheRecoverySteps() {
        fill(18)
        val saved = Files.readAllBytes(checkpoint)
        for (broken in listOf(saved.copyOf(saved.size - 1), saved.copyOf(2), byteArrayOf(), saved + saved)) {
            Files.write(checkpoint, broken); assertBlockedUnchanged("Damaged session.checkpoint: ")
        }
        Files.write(checkpoint, saved); damage(checkpoint); assertBlockedUnchanged("recovery steps")
        put(checkpoint, SessionCodec.readCheckpoint(fingerprint, FileSessionStore.readFrames(checkpoint.also { Files.write(it, saved) }).single()), "other rules")
        assertBlockedUnchanged("no damage was found")
        val payload = FileSessionStore.readFrames(checkpoint).single().also { it[3] = 99 }
        Files.write(checkpoint, FileSessionStore.frame(payload)); assertBlockedUnchanged("Unsupported session schema; no damage was found")
        Files.delete(checkpoint); Files.createDirectory(checkpoint)
        assertContains(assertFails { open().close() }.message.orEmpty(), "Cannot open session.checkpoint: ")
        Files.delete(checkpoint); Files.write(checkpoint, saved)
        open().use { assertEquals(expected(18), it.load()) }
    }
    @Test fun aStalePreviousCheckpointIsReportedAndReplacedByTheNextSwitch() {
        fill(8); val old = Files.readAllBytes(previous)
        fill(18, from = 9)
        Files.write(previous, old)
        open().use { store ->
            assertEquals(expected(18), store.load())
            assertContains(store.opening.last(), "is stale (records 4-8)")
            for (n in 19..21) advance(store, n * 250L)
        }
        open().use { assertEquals(listOf("Session store: last record 21, base 20, replayed segments 21"), it.opening) }
        Files.delete(previous)
        open().use { assertEquals(expected(21), it.load()); assertContains(it.opening.last(), "is absent") }
    }
    @Test fun aCheckpointHoldsTwoStatesOfARecordsSize() {
        fill(16)
        val big = expected(16).let { state -> state.copy(session = state.session.copy(excluded = (1..90_000).associate { "account-%050d".format(it) to null })) }
        assertTrue(SessionCodec.worldBytes(big).size in SessionCodec.MAX_FRAME / 2..SessionCodec.MAX_FRAME)
        put(checkpoint, base().copy(base = big, state = big)); Files.delete(previous)
        open().use { assertEquals(big, it.load()); it.checkpoint() }
        open().use { assertEquals(big, it.load()) }
        assertFailsWith<IllegalArgumentException> { FileSessionStore.frame(ByteArray(SessionCodec.MAX_FRAME + 1)) }
    }
    @Test fun aDamagedCheckpointStopsTheServerAndThePreviousOneRecoversEveryRecord() {
        fill(18)
        damage(checkpoint)
        assertBlockedUnchanged("recovery steps")
        // The documented operator step.
        setAside()
        open().use {
            assertEquals(expected(18), it.load())
            assertEquals(listOf("Session store: last record 18, base 16, replayed segments 13, 17",
                "Session checkpoint was absent; recovered from session.checkpoint.previous"), it.opening)
            advance(it, 19 * 250L)
        }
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
