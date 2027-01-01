package org.logh7.gateway

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.gateway.load.*
import org.logh7.protocol.LoginMessages
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** One account in two windows, and what a failed login leaves in the server log. Author: Peppone Choi. */
class DuplicateLoginWireTest {
    @TempDir lateinit var directory: Path

    @Test fun twoWindowsRacingIntoOneWorldAdmitExactlyOneAndTheOtherCanRetryAfterItDrops() {
        LoadFixture(directory, 2, LoadMetrics()).use { fixture ->
            val account = fixture.account(0)
            fixture.join(account, create = true).client.close()
            fixture.awaitState(0, 0, 1)
            // Both windows pass the login and the lobby; only the game admission decides.
            val windows = List(2) { CompletableFuture.supplyAsync {
                fixture.join(account, create = false, rejection = LoginMessages.SessionRejection.ALREADY_ONLINE)
            } }.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(1, windows.count { it.accepted })
            val playing = windows.single { it.accepted }.client
            windows.single { !it.accepted }.client.close()
            fixture.awaitState(1, 1, 1)
            fixture.clock(playing)
            assertEquals(1, fixture.gateway.counters.duplicateAdmissionRejected.get())
            playing.reset()
            fixture.awaitState(0, 0, 1)
            val retried = fixture.join(account, create = false)
            assertTrue(retried.accepted)
            fixture.clock(retried.client)
        }
    }

    @Test fun failedLoginsAndReplayedTicketsLeaveNoCredentialInTheServerLog() {
        val accountFile = directory.resolve("accounts.properties")
        Files.writeString(accountFile, "load-000=Zq7right\nload-001=Zq7right\n")
        val output = System.out
        val error = System.err
        val log = ByteArrayOutputStream()
        val stream = PrintStream(log, true, Charsets.UTF_8)
        var token = 0L
        try {
            System.setOut(stream); System.setErr(stream)
            LoadFixture(directory, 1, LoadMetrics(), accountSource = FileAccounts(accountFile)).use { fixture ->
                fun login(body: ByteArray, use: (SyntheticClient) -> Unit) =
                    SyntheticClient(fixture.loginPort, LoadMetrics()).use { it.send(body); use(it) }
                login(SyntheticClient.login("load-000", "Zq7wrong")) {
                    assertEquals(0x7002, ByteBuffer.wrap(it.receive(false)).short.toInt() and 65535)
                }
                login(SyntheticClient.login("load-000", "Zq7broken") + 0.toByte()) { it.expectClosed() }
                login(SyntheticClient.login("load-000", "Zq7right")) {
                    token = ByteBuffer.wrap(it.receive(false)).getInt(14).toLong() and 0xffffffffL
                }
                SyntheticClient(fixture.sessionPort, LoadMetrics()).use {
                    it.send(SyntheticClient.token(token), SyntheticClient.opcode(0x2000)); it.expect(0x2001)
                }
                SyntheticClient(fixture.sessionPort, LoadMetrics()).use {
                    it.send(SyntheticClient.token(token)); it.expectClosed()
                }
                assertEquals(1, fixture.gateway.counters.loginRejected.get())
                assertEquals(1, fixture.gateway.counters.sessionTicketRejected.get())
            }
        } finally { System.setOut(output); System.setErr(error) }
        val text = log.toString(Charsets.UTF_8)
        assertTrue("Unexpected login trailing bytes" in text, "the log still explains the failure")
        assertTrue("Invalid or expired session token" in text)
        for (secret in listOf("Zq7", "pbkdf2", token.toString(), "%08x".format(token))) assertFalse(secret in text, secret)
    }
}
