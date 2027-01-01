package org.logh7.gateway

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * The local account file as a live map (2026-11-03 account management, file storage chosen as the default):
 * a login reads the current file, so accounts added, reset or removed by the operator page apply without a
 * restart. Writes go to a sibling temp file and replace the original atomically. Passwords are stored hashed
 * ([AccountPassword]) and never listed.
 * Author: Peppone Choi.
 */
class FileAccounts(private val path: Path, private val reserveRemovedNames: Boolean = false) : AbstractMap<String, String>() {
    private var loadedAt: java.nio.file.attribute.FileTime? = null
    private var current: Map<String, String> = emptyMap()
    private val recoveryVersions = ConcurrentHashMap<String, Long>()
    /** Timed operator sanctions of these accounts, in their own file beside the account file. */
    val sanctions = AccountSanctions(path.resolveSibling(path.fileName.toString() + ".sanctions"))

    companion object {
        // Older readers accept this hash prefix and reject the deliberately incomplete hash.
        private const val REMOVED = "pbkdf2-sha256:removed"
        private const val RECOVERY_MARKER = ":recovery-v1:"
        private val random = SecureRandom()
        private val recoveryCode = Regex("[A-Za-z0-9_-]{22}")
        private fun codeDigest(code: String) = MessageDigest.getInstance("SHA-256").digest(code.toByteArray(Charsets.US_ASCII))
        // Keep missing and reserved accounts on the same verification path.
        private const val UNAVAILABLE_PASSWORD =
            "pbkdf2-sha256:600000:AAAAAAAAAAAAAAAAAAAAAA==:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

        /** Native login strings: account 1..30 (no leading @), password 1..10; no separator or control characters. */
        private val name = Regex("[A-Za-z0-9._-]{1,30}")
        private val secret = Regex("[!-~]{1,10}")
        fun validName(account: String) = name.matches(account)
        fun validPassword(password: String) = secret.matches(password)
        fun validRecoveryCode(code: String) = recoveryCode.matches(code)
    }

    @Synchronized private fun fresh(): Map<String, String> {
        val modified = Files.getLastModifiedTime(path)
        if (modified != loadedAt) { current = loadTestAccounts(path); loadedAt = modified }
        return current
    }
    private fun passwordPart(record: String) = if (AccountPassword.isHashed(record)) record.substringBefore(RECOVERY_MARKER) else record
    override val entries: Set<Map.Entry<String, String>> get() =
        fresh().filterValues { it != REMOVED }.mapValues { passwordPart(it.value) }.entries
    override fun get(key: String): String? = fresh()[key]?.takeUnless { it == REMOVED }?.let(::passwordPart)
    override fun containsKey(key: String): Boolean = get(key) != null

    @Synchronized fun names(): List<String> = keys.sorted()

    @Synchronized fun set(account: String, password: String) {
        require(validName(account) && validPassword(password)) { "invalid account or password" }
        val accounts = fresh()
        if (account in accounts) replacePasswordAndRevoke(accounts, account, password)
        else write(accounts + (account to AccountPassword.hash(password)))
    }

    @Synchronized fun create(account: String, password: String): Boolean {
        require(validName(account) && validPassword(password)) { "invalid account or password" }
        val accounts = fresh()
        if (account in accounts) return false
        write(accounts + (account to AccountPassword.hash(password)))
        return true
    }

    /** Checks a portal request without changing anything; a missing account costs the same time as a wrong password. */
    fun verifyPassword(account: String, password: String): Boolean {
        require(validName(account) && validPassword(password)) { "invalid account or password" }
        return matchesPassword(fresh()[account], password)
    }

    @Synchronized fun changePassword(account: String, currentPassword: String, newPassword: String): Boolean {
        require(validName(account) && validPassword(currentPassword) && validPassword(newPassword)) { "invalid account or password" }
        val accounts = fresh()
        if (!matchesPassword(accounts[account], currentPassword)) return false
        replacePasswordAndRevoke(accounts, account, newPassword)
        return true
    }

    @Synchronized fun issueRecoveryCode(account: String, currentPassword: String): String? {
        require(validName(account) && validPassword(currentPassword))
        val accounts = fresh()
        val record = accounts[account]
        if (!matchesPassword(record, currentPassword)) return null
        val stored = passwordPart(checkNotNull(record))
        val hash = if (AccountPassword.isHashed(stored)) stored else AccountPassword.hash(currentPassword)
        val code = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))
        write(accounts + (account to (hash + RECOVERY_MARKER + HexFormat.of().formatHex(codeDigest(code)))))
        return code
    }

    @Synchronized fun recoverPassword(account: String, code: String, newPassword: String): Boolean {
        require(validName(account) && validRecoveryCode(code) && validPassword(newPassword))
        val accounts = fresh()
        val digest = accounts[account]?.substringAfter(RECOVERY_MARKER, "")?.takeIf { it.length == 64 }
            ?.let { runCatching { HexFormat.of().parseHex(it) }.getOrNull() }
        val matches = MessageDigest.isEqual(digest ?: ByteArray(32), codeDigest(code))
        if (!matches || digest == null) return false
        replacePasswordAndRevoke(accounts, account, newPassword)
        return true
    }

    private fun replacePasswordAndRevoke(accounts: Map<String, String>, account: String, password: String) =
        writeAndRevoke(accounts + (account to AccountPassword.hash(password)), account)

    private fun writeAndRevoke(accounts: Map<String, String>, account: String) {
        write(accounts)
        recoveryVersions.merge(account, 1L, Long::plus)
    }

    internal fun recoveryVersion(account: String) = recoveryVersions[account] ?: 0L

    private fun matchesPassword(record: String?, currentPassword: String): Boolean {
        val stored = record?.takeUnless { it == REMOVED }?.let(::passwordPart)
        if (stored == null || !AccountPassword.isHashed(stored)) {
            AccountPassword.matches(UNAVAILABLE_PASSWORD, currentPassword)
        }
        return stored != null && AccountPassword.matches(stored, currentPassword)
    }

    @Synchronized fun remove(account: String): Boolean {
        val accounts = fresh()
        val stored = accounts[account] ?: return false
        if (stored == REMOVED) return false
        val next = if (reserveRemovedNames) accounts + (account to REMOVED) else accounts - account
        writeAndRevoke(next, account)
        return true
    }

    /** Refuses logins for [minutes] and revokes live connections and unused tickets; false without such an account. */
    @Synchronized fun suspendLogin(account: String, minutes: Long): Boolean {
        if (!containsKey(account)) return false
        // The stored suspension comes first: a login that reads the new version also sees the suspension.
        sanctions.start(AccountSanctions.Kind.SUSPENSION, account, minutes)
        recoveryVersions.merge(account, 1L, Long::plus)
        return true
    }

    /** Refuses chat, messenger text and personal mail for [minutes]; play continues. False without such an account. */
    @Synchronized fun mute(account: String, minutes: Long): Boolean {
        if (!containsKey(account)) return false
        sanctions.start(AccountSanctions.Kind.MUTE, account, minutes)
        return true
    }

    @Synchronized fun lift(kind: AccountSanctions.Kind, account: String) = sanctions.lift(kind, account)

    private fun write(accounts: Map<String, String>) {
        val properties = Properties().apply { accounts.forEach { (k, v) -> setProperty(k, v) } }
        val temp = path.resolveSibling(path.fileName.toString() + ".tmp")
        Files.newBufferedWriter(temp).use { properties.store(it, "LOGH7 local accounts") }
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        loadedAt = null
    }
}
