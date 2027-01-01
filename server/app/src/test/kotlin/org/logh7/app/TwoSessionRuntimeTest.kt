package org.logh7.app

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.gateway.FameLedger
import org.logh7.gateway.FileAccounts
import org.logh7.gateway.GameSessionDirectory
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.*

/** Two configured worlds of one process, driven through their own operator ports. Author: Peppone Choi. */
class TwoSessionRuntimeTest {
    @TempDir lateinit var directory: Path
    private val http = HttpClient.newHttpClient()

    private fun call(port: String?, path: String, post: Boolean = false): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(20))
            .header("X-LOGH7-Operator", "tester")
        if (post) request.POST(HttpRequest.BodyPublishers.noBody())
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun configuration(): List<SessionRuntimeConfiguration> {
        val reserved = List(8) { ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) }
        val ports = reserved.map { it.localPort }.also { reserved.forEach(ServerSocket::close) }
        val world = directory.resolve("world.properties")
        fun base(index: Int, id: Int, grid: Int) = listOf("id=$id", "grid=$grid", "model=80", "kind=0", "name=Base$id", "class=0",
            "radius=20", "cycle=86400", "direction=0", "angle=0", "diameter=2").joinToString("\n") { "base.$index.$it" }
        Files.writeString(world, """schema=1
unmapped.cells=local-space-default
terrain=none
systems=2
system.0.kind=3
system.0.grid=2487
system.0.star=4
system.0.name=Empire
system.0.power=2
system.1.kind=4
system.1.grid=2015
system.1.star=4
system.1.name=Alliance
system.1.power=3
bases=2
${base(0, 1000, 2487)}
${base(1, 1001, 2015)}
start.empire=2487
start.alliance=2015
""")
        Files.writeString(directory.resolve("accounts.properties"), "player=fixture\n")
        val fields = listOf("gamePort", "opsPort", "updatePort", "sessionPort")
        Files.writeString(directory.resolve("sessions.properties"), listOf("Alpha", "Beta").flatMapIndexed { index, name ->
            listOf("name=$name", "stateDirectory=${name.lowercase()}") + fields.mapIndexed { i, field -> "$field=${ports[index * 4 + i]}" }
        }.mapIndexed { line, field -> "session.${line / 6 + 1}.$field" }.joinToString("\n"))
        return SessionRuntimeConfiguration.load(RuntimeEnvironment.load(mapOf(
            "LOGH7_SESSIONS_FILE" to directory.resolve("sessions.properties").toString(),
            "LOGH7_WORLD_FILE" to world.toString(),
            "LOGH7_ACCOUNTS_FILE" to directory.resolve("accounts.properties").toString(),
            "LOGH7_BACKUP_DIR" to "enabled", "LOGH7_SESSION_DIRECTORY_SYNC" to "files-only"), directory))
    }

    @Test fun operatorActionsStateAndRestartOfOneWorldStayOutOfTheOther() {
        val (alpha, beta) = configuration()
        val accounts = FileAccounts(directory.resolve("accounts.properties"))
        val lobby = GameSessionDirectory()
        val identities = mutableSetOf<String>()
        fun offered() = lobby.sessions().map { it.id }
        fun file(session: SessionRuntimeConfiguration, name: String) = checkNotNull(session.stateDirectory).resolve(name)
        fun audit(session: SessionRuntimeConfiguration) = Files.readAllLines(file(session, "ops-audit.jsonl"))
        fun backups(session: SessionRuntimeConfiguration) = file(session, "backups").let { root ->
            if (Files.exists(root)) Files.list(root).use { it.count() } else 0L }
        fun closed(session: SessionRuntimeConfiguration) = call(session.environment["LOGH7_OPS_PORT"], "/metrics").body().lineSequence()
            .single { it.startsWith("logh7_maintenance_closed ") }.substringAfter(' ')
        FameLedger.openShared(Path.of(checkNotNull(alpha.environment["LOGH7_ACCOUNT_FAME_FILE"])), forceDirectory = false).use { fame ->
            fun open(session: SessionRuntimeConfiguration): AutoCloseable {
                Files.createDirectories(checkNotNull(session.stateDirectory))
                return startGameRuntime(session.environment, lobby, session.id, session.name, accounts, fame, identities)
            }
            open(beta).use {
                val alphaPort = alpha.environment["LOGH7_OPS_PORT"]
                val betaPort = beta.environment["LOGH7_OPS_PORT"]
                open(alpha).use {
                    assertEquals(listOf(1, 2), offered())
                    assertEquals(2, identities.size)
                    assertEquals(200, call(alphaPort, "/commands/maintenance/on", post = true).statusCode())
                    assertEquals(200, call(alphaPort, "/commands/backup", post = true).statusCode())
                    assertEquals(listOf("1", "0"), listOf(closed(alpha), closed(beta)))
                    assertEquals(listOf(2), offered())
                    assertEquals(listOf(1L, 0L), listOf(backups(alpha), backups(beta)))
                    assertEquals(4, audit(alpha).size)
                    assertTrue(audit(beta).isEmpty())
                }
                // Alpha is stopped: its lobby entry and ports are gone while Beta keeps answering.
                assertEquals(listOf(2), offered())
                assertEquals(1, identities.size)
                assertFails { call(alphaPort, "/health") }
                assertEquals(200, call(betaPort, "/health").statusCode())
                val stopped = Files.readString(file(alpha, "session/world.identity"))
                open(alpha).use {
                    assertEquals(listOf("1", "0"), listOf(closed(alpha), closed(beta)))
                    assertEquals(200, call(alphaPort, "/commands/maintenance/off", post = true).statusCode())
                    assertEquals(listOf(1, 2), offered())
                }
                assertEquals(stopped, Files.readString(file(alpha, "session/world.identity")))
                assertNotEquals(stopped, Files.readString(file(beta, "session/world.identity")))
                assertEquals(200, call(betaPort, "/health").statusCode())
                assertTrue(audit(beta).isEmpty())
            }
        }
    }
}
