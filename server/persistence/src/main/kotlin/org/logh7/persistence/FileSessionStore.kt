package org.logh7.persistence

import org.logh7.engine.*
import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*

enum class StorePoint { BEFORE_APPEND, AFTER_APPEND, AFTER_FORCE, CHECKPOINT_FORCED, CHECKPOINT_RENAMED,
    PREVIOUS_FORCED, PREVIOUS_RENAMED, SEGMENT_CREATED, BASE_FORCED, BASE_RENAMED, SEGMENT_PRUNED }
enum class DirectorySync {
    REQUIRED, FILE_CONTENTS_ONLY
}
/** Bytes on disk are broken. Only this failure leads to the recovery steps; settings, release and access errors do not. */
internal class DamagedFrameException(message: String) : IllegalArgumentException(message)

/**
 * Local single-writer journal. A bad/partial tail blocks boot; it is never silently truncated.
 * The journal is split into segments named after their first record. `session.checkpoint` names the base state
 * where replay starts; `session.checkpoint.previous` and its segment stay for a recovery the operator asks for
 * (docs/server/session-persistence.md) and every older segment is deleted.
 */
class FileSessionStore(private val directory: Path, private val rules: SessionRules,
    initialGeneration: Long = 1, private val checkpointEvery: Long = 256,
    val directorySync: DirectorySync = DirectorySync.REQUIRED,
    private val segmentRecords: Long = SEGMENT_RECORDS, private val segmentBytes: Long = SEGMENT_BYTES,
    private val failPoint: (StorePoint) -> Unit = {}) : SessionDurability {
    private val fingerprint = SessionCodec.fingerprint(rules)
    private val checkpointPath = directory.resolve("session.checkpoint")
    private val previousPath = directory.resolve("session.checkpoint.previous")
    private val lockChannel: FileChannel
    private val lock: java.nio.channels.FileLock
    private var journal: FileChannel
    private var state: DurableWorldState
    /** State after record [baseSeq], where this store's replay starts. */
    private var base: DurableWorldState
    private var baseSeq = 0L
    private var sequence = 0L
    private var failed = false
    private var closed = false
    /** What this start replayed, then anything the operator should look at; the server prints it. */
    val opening: List<String>

    init {
        require(checkpointEvery > 0 && segmentRecords > 0 && segmentBytes > 0)
        val parent = directory.toAbsolutePath().parent
        require(Files.isDirectory(parent)) { "Create the store parent directory before starting the server" }
        Files.createDirectories(directory); forceDirectory(parent)
        lockChannel = FileChannel.open(directory.resolve("session.lock"), CREATE, WRITE)
        lock = try { checkNotNull(lockChannel.tryLock()) { "Session store already has a writer" } }
            catch (failure: Exception) { lockChannel.close(); throw failure }
        var opened: FileChannel? = null
        val notes = mutableListOf<String>()
        var replayedFrom = emptyList<Long>()
        try {
            // Moving a damaged checkpoint aside asks for recovery from the previous base.
            val recovering = !Files.exists(checkpointPath) && Files.exists(previousPath)
            if (!Files.exists(checkpointPath) && !recovering) {
                require(segments(directory).isEmpty()) { "Journal exists without a checkpoint; preserve files for investigation" }
                base = DurableWorldState(SessionSimulation(rules, initialGeneration).exportState())
                state = base
                writeCheckpoint()
            } else {
                val checkpoint = readCheckpoint(if (recovering) previousPath else checkpointPath)
                base = checkpoint.base; baseSeq = checkpoint.baseSeq
                if (recovering) {
                    // The cut ends the previous segment, so that segment alone would pass every check below.
                    require(Math.addExact(checkpoint.cutSeq, 1) in segments(directory)) {
                        "Cannot recover from ${previousPath.fileName}: the journal segment after record ${checkpoint.cutSeq} is missing; restore a backup" }
                    notes += "Session checkpoint was absent; recovered from ${previousPath.fileName}"
                } else if (Files.exists(previousPath)) {
                    val earlier = readCheckpoint(previousPath)
                    if (earlier.cutSeq == baseSeq) require(sameState(earlier.state, base)) { "Checkpoint base does not match the previous segment" }
                    // The same base means that a switch wrote this file and stopped before its checkpoint rename.
                    else if (earlier.baseSeq != baseSeq) notes += staleNote("is stale (records ${earlier.baseSeq}-${earlier.cutSeq})")
                } else if (baseSeq > 0) notes += staleNote("is absent")
                state = base; sequence = baseSeq
                var cutVerified = checkpoint.cutSeq == baseSeq && sameState(state, checkpoint.state)
                var previous: ByteArray? = null
                // Segments before the base are only kept for recovery; the rest must continue without a gap.
                val replayed = segments(directory).filterKeys { it > baseSeq }
                require(if (replayed.isEmpty()) baseSeq == 0L else replayed.keys.first() == baseSeq + 1) {
                    "Journal segment after the checkpoint base is missing" }
                replayedFrom = replayed.keys.toList()
                var last = base
                for ((start, path) in replayed) {
                    require(start == Math.addExact(sequence, 1)) { "Journal segments overlap or a segment is missing" }
                    last = state; previous = null
                    visitFrames(path) { bytes ->
                        val entry = SessionCodec.readEntry(fingerprint, bytes)
                        require(SessionCodec.entry(fingerprint, entry).contentEquals(bytes)) { "Noncanonical journal record" }
                        if (entry.seq == sequence && previous?.contentEquals(bytes) == true) return@visitFrames
                        require(entry.seq == Math.addExact(sequence, 1)) { "Missing, reordered or conflicting duplicate journal sequence" }
                        val computed = transitionSession(rules, state, entry.action)
                        require(SessionCodec.entry(fingerprint, entry.copy(transition = computed)).contentEquals(bytes)) { "Journal state/admission/event replay mismatch" }
                        state = computed.state; sequence = entry.seq; previous = bytes
                        if (sequence == checkpoint.cutSeq) {
                            require(sameState(state, checkpoint.state)) { "Checkpoint does not match journal cut" }; cutVerified = true
                        }
                    }
                }
                require(cutVerified && checkpoint.cutSeq <= sequence) { "Checkpoint cut is missing from journal" }
                // Finish a switch stopped after the new segment appeared, before anything is appended to it:
                // a release that only knows the first segment must already be refused by the checkpoint schema.
                if (replayed.size > 1) changeBase(replayed.keys.last() - 1, last)
            }
            notes.add(0, "Session store: last record $sequence, base $baseSeq, replayed segments ${replayedFrom.ifEmpty { listOf(1L) }.joinToString()}")
            opening = notes
            opened = FileChannel.open(segmentPath(baseSeq + 1), CREATE, WRITE, APPEND)
            opened.force(true); forceDirectory(directory)
            journal = opened
        } catch (failure: Exception) { opened?.close(); lock.release(); lockChannel.close(); throw failure }
    }

    @Synchronized override fun load(): DurableWorldState {
        check(!closed && !failed)
        // Return a detached state, so a caller cannot mutate the store's committed maps.
        return SessionSimulation.restore(rules, state.session, false).exportState().let { state.copy(session = it) }
    }
    @Synchronized override fun commit(action: SessionAction, transition: SessionTransition) {
        check(!closed && !failed) { "Store is closed or failed; reopen and verify before continuing" }
        val expected = transitionSession(rules, state, action)
        require(SessionCodec.entry(fingerprint, SessionCodec.Entry(1, action, expected)).contentEquals(
            SessionCodec.entry(fingerprint, SessionCodec.Entry(1, action, transition)))) { "Candidate differs from deterministic transition" }
        val next = Math.addExact(sequence, 1)
        val bytes = frame(SessionCodec.entry(fingerprint, SessionCodec.Entry(next, action, expected)))
        try {
            failPoint(StorePoint.BEFORE_APPEND)
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) journal.write(buffer)
            failPoint(StorePoint.AFTER_APPEND)
            journal.force(true)
            failPoint(StorePoint.AFTER_FORCE)
            state = expected.state; sequence = next
            if (sequence - baseSeq >= segmentRecords || journal.size() >= segmentBytes) startSegment()
            else if (sequence % checkpointEvery == 0L) writeCheckpoint()
        } catch (failure: Exception) { failed = true; throw failure }
    }
    @Synchronized fun checkpoint() { check(!closed && !failed); writeCheckpoint() }
    private fun startSegment() {
        // The switch itself is the checkpoint rename in changeBase; until then the old base replays both files.
        val path = segmentPath(Math.addExact(sequence, 1))
        writePrevious(sequence, state)
        val next = FileChannel.open(path, CREATE_NEW, WRITE, APPEND)
        try {
            next.force(true); forceDirectory(directory)
            failPoint(StorePoint.SEGMENT_CREATED)
            changeBase(sequence, state, previousWritten = true)
        } catch (failure: Exception) { next.close(); throw failure }
        val finished = journal
        journal = next
        finished.close()
    }
    private fun changeBase(nextSeq: Long, next: DurableWorldState, previousWritten: Boolean = false) {
        if (!previousWritten) writePrevious(nextSeq, next)
        val kept = baseSeq
        write(checkpointPath, SessionCodec.checkpointAt(sequence, next, state, nextSeq), StorePoint.BASE_FORCED, StorePoint.BASE_RENAMED)
        base = next; baseSeq = nextSeq
        for ((start, path) in segments(directory)) if (start <= kept) {
            // A backup or virus scanner may hold the file on Windows; the next switch tries again.
            try { Files.deleteIfExists(path) } catch (_: IOException) { continue }
            failPoint(StorePoint.SEGMENT_PRUNED)
        }
    }
    private fun writePrevious(cut: Long, state: DurableWorldState) =
        write(previousPath, SessionCodec.checkpointAt(cut, base, state, baseSeq), StorePoint.PREVIOUS_FORCED, StorePoint.PREVIOUS_RENAMED)
    private fun writeCheckpoint() = write(checkpointPath, SessionCodec.checkpointAt(sequence, base, state, baseSeq),
        StorePoint.CHECKPOINT_FORCED, StorePoint.CHECKPOINT_RENAMED)
    private fun readCheckpoint(path: Path): SessionCodec.Checkpoint = try {
        val frames = readFrames(path, SessionCodec.MAX_CHECKPOINT_FRAME)
        intact(frames.size == 1) { "Checkpoint must contain exactly one frame" }
        SessionCodec.readCheckpoint(fingerprint, frames.single()).also { checkpoint ->
            val base = checkpoint.base
            require(checkpoint.baseSeq > 0 || base == DurableWorldState(SessionSimulation(rules, base.session.generation).exportState())) { "Invalid genesis state" }
            require(SessionCodec.checkpoint(fingerprint, checkpoint).contentEquals(frames.single())) { "Noncanonical checkpoint" }
        }
    } catch (failure: DamagedFrameException) {
        throw IllegalStateException("Damaged ${path.fileName}: ${failure.message}; recovery steps: docs/server/session-persistence.md", failure)
    } catch (failure: IOException) {
        throw IllegalStateException("Cannot open ${path.fileName}: ${failure.message ?: failure.javaClass.simpleName}; the file could not be read, " +
            "so keep the files in place and check the disk, locks and file access first", failure)
    } catch (failure: Exception) {
        throw IllegalStateException("Cannot open ${path.fileName}: ${failure.message ?: failure.javaClass.simpleName}; no damage was found, " +
            "so keep the files in place and check the session settings and the release first", failure)
    }
    private fun staleNote(problem: String) =
        "WARNING: ${previousPath.fileName} $problem; a damaged checkpoint can only be restored from a backup until the next segment switch"
    private fun segmentPath(start: Long): Path =
        directory.resolve(if (start == 1L) JOURNAL else "$JOURNAL.%020d".format(java.util.Locale.ROOT, start))
    private fun write(target: Path, checkpoint: SessionCodec.Checkpoint, forced: StorePoint, renamed: StorePoint) {
        val bytes = frame(SessionCodec.checkpoint(fingerprint, checkpoint), SessionCodec.MAX_CHECKPOINT_FRAME)
        val temporary = Files.createTempFile(directory, "checkpoint-", ".tmp")
        try {
            FileChannel.open(temporary, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true)
            }
            require(Files.readAllBytes(temporary).contentEquals(bytes)) { "Checkpoint was not stored as written" }
            failPoint(forced)
            replaceAtomically(temporary, target)
            forceDirectory(directory)
            failPoint(renamed)
        } finally { Files.deleteIfExists(temporary) }
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        try { journal.close() } finally { try { lock.release() } finally { lockChannel.close() } }
    }
    private fun sameState(a: DurableWorldState, b: DurableWorldState) = SessionCodec.worldBytes(a).contentEquals(SessionCodec.worldBytes(b))
    private fun forceDirectory(path: Path) {
        if (directorySync == DirectorySync.REQUIRED) FileChannel.open(path, READ).use { it.force(true) }
    }
    companion object {
        /** One segment holds about 68 minutes of idle ticks; the byte limit ends it sooner in a crowded world. */
        const val SEGMENT_RECORDS = 16_384L
        const val SEGMENT_BYTES = 32L * 1024 * 1024
        /** Two segments and their last records fit; more means that old segments are not being deleted. */
        const val JOURNAL_LIMIT_BYTES = 3 * SEGMENT_BYTES
        private const val JOURNAL = "session.journal"
        private val segmentName = Regex("session\\.journal\\.([0-9]{20})")
        /** First record number to file, in replay order. The first segment keeps the name of the older format. */
        internal fun segments(directory: Path): Map<Long, Path> = Files.newDirectoryStream(directory, "$JOURNAL*").use { files ->
            files.mapNotNull { file ->
                val name = file.fileName.toString()
                (if (name == JOURNAL) 1L else segmentName.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull())?.let { it to file }
            }.toMap(java.util.TreeMap())
        }
        /** Journal bytes of a store for the ops metrics; a segment deleted meanwhile counts as zero. */
        fun journalBytes(directory: Path): Long = Files.newDirectoryStream(directory, "$JOURNAL*").use { files ->
            files.sumOf { try { Files.size(it) } catch (_: NoSuchFileException) { 0L } }
        }
        internal fun frame(payload: ByteArray, limit: Int = SessionCodec.MAX_FRAME): ByteArray = ByteArrayOutputStream().also { raw ->
            require(payload.size in 1..limit)
            DataOutputStream(raw).use { it.writeInt(payload.size); it.write(payload); it.write(SessionCodec.digest(payload)) }
        }.toByteArray()
        internal fun readFrames(path: Path, limit: Int = SessionCodec.MAX_FRAME): List<ByteArray> =
            mutableListOf<ByteArray>().also { result -> visitFrames(path, limit) { result += it } }
        private inline fun intact(value: Boolean, message: () -> String) { if (!value) throw DamagedFrameException(message()) }
        private fun visitFrames(path: Path, limit: Int = SessionCodec.MAX_FRAME, visit: (ByteArray) -> Unit) = Files.newInputStream(path).use { raw ->
            val input = DataInputStream(BufferedInputStream(raw))
            while (true) {
                val first = input.read(); if (first == -1) break
                val rest = input.readNBytes(3); intact(rest.size == 3) { "Partial frame length" }
                val size = ByteBuffer.wrap(byteArrayOf(first.toByte()) + rest).int
                intact(size in 1..limit) { "Invalid frame length" }
                val payload = input.readNBytes(size); intact(payload.size == size) { "Partial journal/checkpoint payload" }
                val checksum = input.readNBytes(32)
                intact(checksum.size == 32 && checksum.contentEquals(SessionCodec.digest(payload))) { "Journal/checkpoint checksum mismatch" }
                visit(payload)
            }
        }
    }
}
