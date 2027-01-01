package org.logh7.gateway

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.AccountSanctions.Kind
import org.logh7.gateway.load.*
import org.logh7.protocol.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class AccountSanctionsTest {
    @TempDir lateinit var directory: Path
    private fun code(packet: ByteArray) = ByteBuffer.wrap(packet).getShort(4).toInt() and 65535
    private fun body(packet: ByteArray) = packet.copyOfRange(4, packet.size)
    private fun through(client: SyntheticClient, end: Int): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        repeat(100) { val packet = client.receive(); result += packet; if (code(packet) == end) return result }
        error("Missing opcode $end")
    }

    @Test fun sanctionsSurviveAReloadEndByThemselvesAndAFailedWriteChangesNothing() {
        var time = 1_000_000L
        val file = directory.resolve("accounts.properties.sanctions")
        val sanctions = AccountSanctions(file) { time }
        sanctions.start(Kind.SUSPENSION, "pilot.1", 10)
        sanctions.start(Kind.MUTE, "pilot.1", 20)
        val reloaded = AccountSanctions(file) { time }
        assertEquals(time + 600_000, reloaded.until(Kind.SUSPENSION, "pilot.1"))
        assertEquals(mapOf("pilot.1" to time + 1_200_000), reloaded.active(Kind.MUTE))
        time += 600_000
        assertNull(reloaded.until(Kind.SUSPENSION, "pilot.1"))
        assertFalse(reloaded.lift(Kind.SUSPENSION, "pilot.1"), "an ended sanction is no longer there to lift")
        val blocked = Files.createDirectory(directory.resolve("accounts.properties.sanctions.tmp"))
        assertFailsWith<IOException> { reloaded.lift(Kind.MUTE, "pilot.1") }
        assertNotNull(reloaded.until(Kind.MUTE, "pilot.1"))
        Files.delete(blocked)
        assertTrue(reloaded.lift(Kind.MUTE, "pilot.1"))
        assertTrue(AccountSanctions(file) { time }.active(Kind.MUTE).isEmpty())
        for (minutes in listOf(0L, -1L, AccountSanctions.MAX_MINUTES + 1))
            assertFailsWith<IllegalArgumentException> { sanctions.start(Kind.MUTE, "pilot", minutes) }
        for (broken in listOf("", "mute.pilot=5\n", "@count=2\nmute.pilot=5\n", "@count=1\nmute.pilot=17930", "@count=1\nmute.pilot=soon\n",
            "@count=1\nban.pilot=5\n", "@count=1\nmute=5\n", "@count=1\nmute.pilot=\\u00zz\n")) {
            Files.writeString(file, broken)
            assertFailsWith<IOException>(broken) { AccountSanctions(file) }
        }
    }

    @Test fun suspensionClosesLiveConnectionsAndRefusesLoginUntilLiftedWhileMuteOnlyStopsMessages() {
        val file = directory.resolve("accounts.properties")
        Files.writeString(file, (0..4).joinToString("") { "load-%03d=fixture\n".format(it) })
        val accounts = FileAccounts(file)
        val galaxy = Galaxy(listOf(GalaxySystem(3, 2487, 4, "Empire", 2), GalaxySystem(4, 2015, 4, "Alliance", 3)),
            listOf(GalaxyBase(1049, 2487, 3, 0, "Odin", 0, 1f, 1, 0, 0f, 1f)),
            mapOf(Power.EMPIRE to 2487, Power.ALLIANCE to 2015))
        LoadFixture(directory, 2, LoadMetrics(), galaxy, ticking = false, accountSource = accounts).use { fixture ->
            val first = fixture.join(fixture.account(0), true, false).client
            first.send(SyntheticClient.opcode(0x0f00)); through(first, 0x0f01)
            val second = fixture.join(fixture.account(1), true, false).client
            second.send(SyntheticClient.opcode(0x0f00)); through(second, 0x0f01)
            fun drain(client: SyntheticClient): List<ByteArray> {
                client.send(SyntheticClient.opcode(0x0300)); return through(client, 0x0301)
            }
            fun grid(client: SyntheticClient, id: Int, text: String) =
                client.send(body(ChatMessages.grid(ChatMessages.Grid(id, 0, text), 0)))
            fun heard(client: SyntheticClient) = drain(client).any { code(it) in setOf(0x0f1c, 0x0f1d) }
            drain(first); drain(second)

            assertFalse(accounts.mute("ghost", 60)); assertFalse(accounts.suspendLogin("ghost", 60))
            assertTrue(accounts.mute("load-000", 60))
            for (send in listOf<() -> Unit>({ grid(first, 10000, "욕설") },
                { first.send(body(ChatMessages.spot(ChatMessages.Spot(10000, "욕설"), 0))) })) {
                send()
                val notice = ChatMessages.spot(body(through(first, 0x0f1d).last()))
                assertEquals(10000, notice.characterId)
                assertTrue(notice.text.startsWith("[운영] 채팅 금지 중") && "욕설" !in notice.text, notice.text)
                assertFalse(heard(second), "nobody else receives a muted player's text")
            }
            val peer = MailMessages.Peer(10000)
            fun refusal(request: ByteArray, opcode: Int) {
                first.send(body(request))
                val packet = first.receive()
                assertEquals(0x0500, code(packet))
                assertEquals(opcode, ByteBuffer.wrap(packet).getShort(6).toInt() and 65535, "refused request opcode")
                // Only the mute's own text proves the mute: an unconnected messenger line is refused anyway.
                assertTrue("채팅 금지 중" in packet.copyOfRange(10, packet.size).toString(Charsets.UTF_16BE))
            }
            refusal(MessengerMessages.text(MessengerMessages.Text(0, peer, "욕설")), 0x0f0f)
            refusal(MailMessages.item(MailMessages.Item(0, -1, false, peer, MailMessages.Peer(10001), 0, "제목", "욕설"), 0x0f10), 0x0f10)
            val cut = body(ChatMessages.grid(ChatMessages.Grid(10001, 0, "가"), 0)).also { it[it.size - 2] = 0xd8.toByte() }
            val spot = body(ChatMessages.spot(ChatMessages.Spot(10001, "가"), 0)).also { it[it.size - 2] = 0; it[it.size - 1] = 7 }
            for ((request, opcode) in listOf(cut to 0x0f1c, spot to 0x0f1d)) {
                second.send(request)
                // A notice, not a closed connection; world updates may already be queued before it.
                val packet = through(second, 0x0500).last()
                assertEquals(opcode, ByteBuffer.wrap(packet).getShort(6).toInt() and 65535)
            }
            grid(second, 10001, "들린다")
            assertContentEquals(through(second, 0x0f1c).last(), through(first, 0x0f1c).last(), "a muted player still hears others")
            assertTrue(accounts.lift(Kind.MUTE, "load-000"))
            grid(first, 10000, "풀림")
            assertContentEquals(through(first, 0x0f1c).last(), through(second, 0x0f1c).last())

            assertTrue(accounts.suspendLogin("load-000", 60))
            first.expectClosed()
            assertFalse(heard(second), "the other account stays connected")
            assertFails { fixture.join("load-000", false, false) }
            assertTrue(accounts.lift(Kind.SUSPENSION, "load-000"))
            val deadline = System.nanoTime() + 5_000_000_000
            while (true) {
                val back = runCatching { fixture.join("load-000", false, false) }.getOrNull()
                if (back?.accepted == true) break
                check(System.nanoTime() < deadline) { "a lifted account can play again" }
                Thread.sleep(100)
            }
        }
    }
}
