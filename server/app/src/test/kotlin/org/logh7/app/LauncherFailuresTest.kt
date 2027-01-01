package org.logh7.app

import org.junit.jupiter.api.io.TempDir
import org.logh7.gateway.FileAccounts
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals

class LauncherFailuresTest {
    @TempDir lateinit var directory: Path

    @Test fun onlyKnownStagesAreCountedWithinTheSharedLimit() {
        val accountPath = directory.resolve("accounts.properties")
        Files.writeString(accountPath, "")
        val accounts = FileAccounts(accountPath, reserveRemovedNames = true)
        val failures = LauncherFailures()
        val elapsed = AtomicLong()
        val port = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
            fun post(body: String, portal: Boolean = true): Pair<Int, String> {
                val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/launcher-failure")).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                if (portal) builder.header("X-Logh7-Portal", "1")
                val response = client.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
                return response.statusCode() to response.body()
            }
            val names = listOf("download", "apply", "revert").map { "launcher_patch_${it}_failed_total" }
            startPlayerRegistration(port, accounts, elapsed::get, launcherFailures = failures).use {
                // Every series exists at zero, so the alert sees the first increase.
                assertEquals(names.associateWith { 0L }, failures.snapshot())
                assertEquals(403 to "forbidden", post("stage=download&version=0.1.0", portal = false))
                for (body in listOf("", "stage=download", "stage=DOWNLOAD&version=0.1.0", "stage=launch&version=0.1.0",
                    "stage=download&version=", "stage=download&version=a%0Ab", "stage=download&version=" + "1".repeat(33),
                    "stage=download&version=0.1.0&path=x", "stage=download&stage=apply&version=0.1.0"))
                    assertEquals(400 to "invalid_request", post(body), body)
                assertEquals(413 to "too_large", post("stage=download&version=" + "1".repeat(LauncherFailures.MAX_FORM)))
                assertEquals(names.associateWith { 0L }, failures.snapshot())
                // Refused requests did not use up the limit.
                repeat(LauncherFailures.MAX_PER_MINUTE) {
                    assertEquals(200 to "counted", post("stage=${listOf("download", "apply", "revert")[it % 3]}&version=0.1.0"))
                }
                assertEquals(429 to "retry_later", post("stage=apply&version=0.1.0"))
                assertEquals(names.associateWith { 20L }, failures.snapshot())
                elapsed.set(60_000_000_000L)
                assertEquals(200 to "counted", post("stage=apply&version=" + "1".repeat(32)))
                assertEquals(21L, failures.snapshot()["launcher_patch_apply_failed_total"])
            }
        }
        assertEquals(listOf("accounts.properties"), Files.list(directory).use { files -> files.map { it.fileName.toString() }.toList() })
    }
}
