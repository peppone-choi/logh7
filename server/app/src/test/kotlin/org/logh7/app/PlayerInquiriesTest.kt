package org.logh7.app

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.app.PlayerInquiries.Submission
import org.logh7.gateway.FileAccounts
import org.logh7.ops.PlayerInquiryAdmin.Category
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerInquiriesTest {
    @TempDir lateinit var directory: Path
    private val path get() = directory.resolve("accounts.properties.inquiries")
    private var time = 1_793_000_000_000L
    private fun open(maxCount: Int = PlayerInquiries.MAX_COUNT, maxBytes: Int = PlayerInquiries.MAX_BYTES) =
        PlayerInquiries(path, "test-release", maxCount, maxBytes) { time }

    @Test fun inquiriesAndTheirHandlingSurviveARestart() {
        val first = open()
        first.watchConnections { listOf("pilot") }
        assertEquals(Submission.Received(1), first.submit("pilot", Category.CONNECTION, "첫 줄\n\"둘째\" <b>", "단계 2 실패"))
        assertEquals(Submission.Received(2), first.submit("other", Category.REPORT, "신고", ""))
        time += 60_000
        assertTrue(first.complete(1))
        assertFalse(first.complete(1))
        assertFalse(first.complete(99))
        val again = open()
        assertEquals(first.inquiries(), again.inquiries())
        val (handled, waiting) = again.inquiries()
        assertEquals("첫 줄\n\"둘째\" <b>", handled.body)
        assertEquals("단계 2 실패", handled.launcherError)
        assertEquals(1_793_000_000L, handled.receivedAt)
        assertEquals(1_793_000_060L, handled.completedAt)
        assertEquals("test-release", handled.serverVersion)
        assertTrue(handled.connected)
        assertFalse(waiting.connected)
        assertNull(waiting.completedAt)
        assertEquals(Submission.Received(3), again.submit("pilot", Category.OTHER, "다음", ""))
    }

    @Test fun aFullStoreRefusesRatherThanDroppingAnOpenInquiry() {
        val store = open(maxCount = 2)
        store.submit("a", Category.PLAY, "1", "")
        store.submit("b", Category.PLAY, "2", "")
        assertEquals(Submission.Full, store.submit("c", Category.PLAY, "3", ""))
        assertEquals(listOf(1L, 2L), open().inquiries().map { it.id })
        // Only a handled inquiry makes room, even when an older one is still open.
        assertTrue(store.complete(2))
        assertEquals(Submission.Received(3), store.submit("c", Category.PLAY, "3", ""))
        assertEquals(listOf(1L, 3L), open().inquiries().map { it.id })
    }

    @Test fun theFileSizeAndOneAccountsOpenInquiriesAreBounded() {
        val small = open(maxBytes = 2_000)
        assertEquals(Submission.Received(1), small.submit("a", Category.PLAY, "가".repeat(400), ""))
        assertEquals(Submission.Full, small.submit("b", Category.PLAY, "나".repeat(400), ""))
        assertTrue(Files.size(path) <= 2_000)
        Files.delete(path)
        val store = open()
        repeat(PlayerInquiries.MAX_OPEN_PER_ACCOUNT) { assertEquals(Submission.Received(it + 1L), store.submit("a", Category.PLAY, "x", "")) }
        assertEquals(Submission.AccountFull, store.submit("a", Category.PLAY, "x", ""))
        assertEquals(Submission.Received(11), store.submit("b", Category.PLAY, "x", ""))
        store.complete(1)
        assertEquals(Submission.Received(12), store.submit("a", Category.PLAY, "x", ""))
    }

    @Test fun anUnreadableFileStopsTheStartAndAFailedWriteChangesNothing() {
        Files.writeString(path, "{\"format\":\"LOGH7-INQUIRIES-1\",\"inquiries\":[{\"id\":1,\"body\":\"private text\"}]}")
        val failure = assertFailsWith<IOException> { open() }
        assertFalse("private text" in failure.stackTraceToString())
        Files.delete(path)
        val store = open()
        store.submit("a", Category.PLAY, "kept", "")
        Files.createDirectory(directory.resolve("accounts.properties.inquiries.tmp"))
        assertFailsWith<IOException> { store.submit("a", Category.PLAY, "lost", "") }
        assertEquals(listOf("kept"), store.inquiries().map { it.body })
    }

    @Test fun theVersionNamesTheReleaseWithoutItsPath() {
        assertEquals("good/app-0.1.0", PlayerInquiries.serverVersion(Path.of("srv", "releases", "good", "lib", "app-0.1.0.jar")))
        assertEquals("app-0.1.0", PlayerInquiries.serverVersion(Path.of("private", "app-0.1.0.jar")))
        assertEquals("development", PlayerInquiries.serverVersion(Path.of("private", "classes")))
    }

    @Test fun thePortalRouteChecksThePasswordAndLimitsAttempts() {
        val accountPath = directory.resolve("accounts.properties")
        Files.writeString(accountPath, "pilot=S3cret+%&\nother=pass\n")
        val accounts = FileAccounts(accountPath, reserveRemovedNames = true)
        assertTrue(accounts.remove("other"))
        val store = open(maxCount = 2)
        val elapsed = AtomicLong()
        val port = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        startPlayerRegistration(port, accounts, elapsed::get, store).use {
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
                fun post(vararg changes: Pair<String, String>, portal: Boolean = true, origin: String? = null): Pair<Int, String> {
                    val form = linkedMapOf("account" to "pilot", "password" to "S3cret+%&", "category" to "play",
                        "body" to "함대가 멈춤", "launcherError" to "") + changes
                    val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/inquiry")).timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                    if (portal) builder.header("X-Logh7-Portal", "1")
                    if (origin != null) builder.header("Origin", origin)
                    val response = client.send(builder.POST(HttpRequest.BodyPublishers.ofString(
                        form.entries.joinToString("&") { (key, value) -> key + "=" + URLEncoder.encode(value, Charsets.UTF_8) })).build(),
                        HttpResponse.BodyHandlers.ofString())
                    return response.statusCode() to response.body()
                }
                assertEquals(403 to "forbidden", post(portal = false))
                assertEquals(403 to "forbidden", post(origin = "http://other.test"))
                assertEquals(400 to "invalid_request", post("category" to "admin"))
                assertEquals(400 to "invalid_request", post("extra" to "1"))
                assertEquals(422 to "invalid_body", post("body" to " \r\n\u0007"))
                assertEquals(422 to "invalid_body", post("body" to "가".repeat(1001)))
                assertEquals(422 to "invalid_launcher_error", post("launcherError" to "x".repeat(1001)))
                assertEquals(413 to "too_large", post("body" to "x".repeat(20 * 1024)))
                val rejected = 401 to "invalid_credentials"
                assertEquals(rejected, post("account" to "missing"))
                assertEquals(rejected, post("account" to "other", "password" to "pass"))
                assertEquals(rejected, post("password" to "wrong"))
                assertTrue(store.inquiries().isEmpty())
                assertFalse(Files.exists(path))
                // The longest allowed texts fit the form limit.
                assertEquals(201 to "received:1", post("body" to "가".repeat(1000), "launcherError" to "나".repeat(1000)))
                assertEquals(201 to "received:2", post("body" to "한 줄\r\n두 줄\u0000"))
                assertEquals(503 to "full", post())
                assertEquals(rejected, post("password" to "wrong"))
                assertEquals(429 to "retry_later", post())
                // The password routes share the limit, so the inquiry form adds no guesses.
                assertEquals(429, client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/recovery-code")).header("X-Logh7-Portal", "1")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("account=pilot&currentPassword=wrong")).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode())
                elapsed.set(60_000_000_000L)
                store.complete(1)
                assertEquals(201 to "received:3", post())
            }
        }
        assertEquals("한 줄\n두 줄", store.inquiries().first { it.id == 2L }.body)
        val saved = Files.readString(path)
        for (secret in listOf("S3cret", "127.0.0.1", "wrong")) assertFalse(secret in saved, secret)
        // Without an inquiry store the route does not exist.
        startPlayerRegistration(port, accounts).use {
            HttpClient.newHttpClient().use { client ->
                assertEquals(404, client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/inquiry")).header("X-Logh7-Portal", "1")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode())
            }
        }
    }
}
