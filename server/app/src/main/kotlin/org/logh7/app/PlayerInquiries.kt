package org.logh7.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonArray
import org.logh7.ops.PlayerInquiryAdmin
import org.logh7.ops.PlayerInquiryAdmin.Category
import org.logh7.ops.PlayerInquiryAdmin.Inquiry
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Player inquiries kept in `<accounts file>.inquiries` beside the account file, so they survive a restart and
 * travel with the account backup. The file is bounded: the oldest handled inquiries make room for a new one,
 * an open one is never dropped; when only open ones are left the new one is refused. An unreadable file stops
 * the start instead of being overwritten. Author: Peppone Choi.
 */
internal class PlayerInquiries(private val path: Path, private val serverVersion: String,
    private val maxCount: Int = MAX_COUNT, private val maxBytes: Int = MAX_BYTES,
    private val now: () -> Long = System::currentTimeMillis) : PlayerInquiryAdmin {
    sealed interface Submission {
        data class Received(val id: Long) : Submission
        /** This account already has [MAX_OPEN_PER_ACCOUNT] open inquiries. */
        data object AccountFull : Submission
        data object Full : Submission
    }

    private val connections = CopyOnWriteArrayList<() -> Collection<String>>()
    @Volatile private var current: List<Inquiry> = load()

    /** Accounts now in one game session; every session of this process adds its own source. */
    fun watchConnections(accounts: () -> Collection<String>) { connections.add(accounts) }

    override fun inquiries(): List<Inquiry> = current

    @Synchronized fun submit(account: String, category: Category, body: String, launcherError: String): Submission {
        if (current.count { it.account == account && it.completedAt == null } >= MAX_OPEN_PER_ACCOUNT) return Submission.AccountFull
        val added = Inquiry((current.maxOfOrNull { it.id } ?: 0) + 1, now() / 1000, account, category, body, launcherError,
            serverVersion, connections.any { account in it() })
        var next = current + added
        var bytes = encode(next)
        while (next.size > maxCount || bytes.size > maxBytes) {
            val oldest = next.firstOrNull { it.completedAt != null } ?: return Submission.Full
            next = next - oldest
            bytes = encode(next)
        }
        write(next, bytes)
        return Submission.Received(added.id)
    }

    @Synchronized override fun complete(id: Long): Boolean {
        if (current.none { it.id == id && it.completedAt == null }) return false
        val next = current.map { if (it.id == id) it.copy(completedAt = now() / 1000) else it }
        write(next, encode(next))
        return true
    }

    /** The file is on disk and in place before the new state is used, so a failed write changes nothing. */
    private fun write(next: List<Inquiry>, bytes: ByteArray) {
        val temp = path.resolveSibling(path.fileName.toString() + ".tmp")
        FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        current = next
    }

    private fun encode(inquiries: List<Inquiry>): ByteArray = buildJsonObject {
        put("format", FORMAT)
        put("inquiries", JsonArray(inquiries.map { inquiry -> buildJsonObject {
            put("id", inquiry.id)
            put("receivedAt", inquiry.receivedAt)
            put("account", inquiry.account)
            put("category", inquiry.category.name)
            put("body", inquiry.body)
            put("launcherError", inquiry.launcherError)
            put("serverVersion", inquiry.serverVersion)
            put("connected", inquiry.connected)
            inquiry.completedAt?.let { put("completedAt", it) }
        } }))
    }.toString().toByteArray(Charsets.UTF_8)

    private fun load(): List<Inquiry> {
        if (!Files.exists(path)) return emptyList()
        return try {
            val root = Json.parseToJsonElement(Files.readString(path)).jsonObject
            require(root.text("format") == FORMAT)
            root.getValue("inquiries").jsonArray.map { element ->
                val row = element.jsonObject
                Inquiry(row.number("id"), row.number("receivedAt"), row.text("account"), Category.valueOf(row.text("category")), row.text("body"),
                    row.text("launcherError"), row.text("serverVersion"), row.getValue("connected").jsonPrimitive.boolean,
                    row["completedAt"]?.jsonPrimitive?.long)
            }.also { rows -> require(rows.zipWithNext().all { (a, b) -> a.id < b.id }) }
        } catch (_: RuntimeException) {
            // The cause could quote a player's text into the log.
            throw IOException("invalid inquiries file: $path")
        }
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.also { require(it.isString) }.content
    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long

    companion object {
        private const val FORMAT = "LOGH7-INQUIRIES-1"
        const val MAX_COUNT = 500
        const val MAX_BYTES = 2 * 1024 * 1024
        const val MAX_OPEN_PER_ACCOUNT = 10
        const val MAX_TEXT = 1000

        fun beside(accounts: Path) = PlayerInquiries(accounts.resolveSibling("${accounts.fileName}.inquiries"), serverVersion())

        /** Player text with one kind of line break and no other control characters. */
        fun clean(text: String) = text.replace("\r\n", "\n").filter { it == '\n' || it == '\t' || !it.isISOControl() }.trim()

        /** `<release folder>/<jar>` of an installed release (tools/ops/server_release.py); only the names, never the full path. */
        internal fun serverVersion(code: Path? = PlayerInquiries::class.java.protectionDomain.codeSource?.location?.let { Path.of(it.toURI()) }): String {
            val jar = code?.fileName?.toString()?.takeIf { it.endsWith(".jar") } ?: return "development"
            val release = code?.parent?.takeIf { it.fileName?.toString() == "lib" }?.parent?.fileName ?: return jar.removeSuffix(".jar")
            return "$release/${jar.removeSuffix(".jar")}"
        }
    }
}
