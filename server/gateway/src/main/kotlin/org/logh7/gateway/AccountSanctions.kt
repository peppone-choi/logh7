package org.logh7.gateway

import java.io.IOException
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Properties

/**
 * Timed operator sanctions of login accounts, kept in `<accounts file>.sanctions` beside the account file:
 * a suspension refuses logins, a mute refuses chat, messenger text and personal mail. Both end by themselves.
 * Every session server shares the account file object and so the same sanctions. An unreadable file stops the
 * start instead of silently releasing everyone. Author: Peppone Choi.
 */
class AccountSanctions(private val path: Path, private val now: () -> Long = System::currentTimeMillis) {
    enum class Kind(internal val key: String) { SUSPENSION("suspend"), MUTE("mute") }
    private data class Entry(val kind: Kind, val account: String)

    @Volatile private var current: Map<Entry, Long> = load()

    /** End of the running sanction in epoch milliseconds, or null when there is none. */
    fun until(kind: Kind, account: String): Long? = current[Entry(kind, account)]?.takeIf { it > now() }

    /** Running sanctions: account to end in epoch milliseconds. */
    fun active(kind: Kind): Map<String, Long> {
        val time = now()
        return current.entries.filter { it.key.kind == kind && it.value > time }.associate { it.key.account to it.value }.toSortedMap()
    }

    /** Starts the sanction now, or replaces the end of a running one. */
    @Synchronized internal fun start(kind: Kind, account: String, minutes: Long) {
        require(FileAccounts.validName(account) && minutes in 1..MAX_MINUTES) { "invalid sanction" }
        write(current + (Entry(kind, account) to now() + minutes * 60_000))
    }

    @Synchronized internal fun lift(kind: Kind, account: String): Boolean {
        if (until(kind, account) == null) return false
        write(current - Entry(kind, account))
        return true
    }

    private fun load(): Map<Entry, Long> {
        if (!Files.exists(path)) return emptyMap()
        val properties = Properties()
        val text = Files.readString(path)
        try { properties.load(text.reader()) }
        catch (failure: IllegalArgumentException) { throw IOException("invalid sanctions file: $path", failure) }
        // The entry count and the last line's end tell an emptied or cut file from one without sanctions.
        if (!text.endsWith('\n') || (properties.remove(COUNT) as String?)?.toIntOrNull() != properties.size) throw IOException("invalid sanctions file: $path")
        return properties.stringPropertyNames().associate { name ->
            val kind = Kind.entries.firstOrNull { it.key == name.substringBefore('.') }
            val account = name.substringAfter('.', "")
            val end = properties.getProperty(name).toLongOrNull()
            if (kind == null || !FileAccounts.validName(account) || end == null || end <= 0) throw IOException("invalid sanctions file: $path")
            Entry(kind, account) to end
        }
    }

    /** The file is replaced before the new state is used, so a failed write changes nothing. */
    private fun write(next: Map<Entry, Long>) {
        val time = now()
        val kept = next.filterValues { it > time }
        val properties = Properties().apply { kept.forEach { (entry, end) -> setProperty("${entry.kind.key}.${entry.account}", end.toString()) }
            setProperty(COUNT, kept.size.toString()) }
        val text = StringWriter().also { properties.store(it, "LOGH7 account sanctions (end in epoch milliseconds)") }.toString()
        val temp = path.resolveSibling(path.fileName.toString() + ".tmp")
        FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { channel ->
            val bytes = ByteBuffer.wrap(text.toByteArray())
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        current = kept
    }

    companion object {
        const val MAX_MINUTES = 366L * 24 * 60
        private const val COUNT = "@count"
    }
}
