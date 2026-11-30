package org.sarmg.ana

import android.net.Uri
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpServerInstrumentedTest {
    @Test fun explicitHttpOriginWorksWithTheInstalledAppNetworkPolicy() {
        val resource = RemoteResource("original", "primary", "fixture", "application/octet-stream", "/resource", 7, null, "a".repeat(64))
        val headers = exchange("HTTP/1.1 200 OK\r\nContent-Length: 7\r\nETag: ${resource.originalETag}\r\nConnection: close\r\n\r\nfixture") { port ->
            val output = ByteArrayOutputStream()
            val api = BackupApi("http://127.0.0.1:$port", "local-test-token")
            runBlocking { withTimeout(5_000) { api.downloadCancellable(resource, output) } }
            assertEquals("fixture", output.toString("UTF-8"))
        }
        assertEquals("GET /resource HTTP/1.1", headers.first())
        assertTrue(headers.any { it.equals("Authorization: Bearer local-test-token", ignoreCase = true) })
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun videoRangesSendTheOriginalValidatorAndRejectChangedContent() {
        val resource = RemoteResource("original", "primary", "fixture.mp4", "video/mp4", "/resource", 7, null, "a".repeat(64))
        val fullHeaders = exchange("HTTP/1.1 200 OK\r\nContent-Length: 7\r\nETag: ${resource.originalETag}\r\nConnection: close\r\n\r\nfixture") { port ->
            val api = BackupApi("http://127.0.0.1:$port", "local-test-token")
            val source = api.videoFactory(resource).createDataSource()
            val full = DataSpec.Builder().setUri(Uri.parse(api.resolve(resource.contentPath))).build()
            try { assertEquals(7L, source.open(full)) }
            finally { source.close() }
        }
        assertTrue(fullHeaders.none { it.startsWith("Range:", ignoreCase = true) || it.startsWith("If-Range:", ignoreCase = true) })

        for (etag in listOf(resource.originalETag, "\"${"b".repeat(64)}\"")) {
            val headers = exchange("HTTP/1.1 206 Partial Content\r\nContent-Length: 3\r\nContent-Range: bytes 1-3/7\r\nETag: $etag\r\nConnection: close\r\n\r\nabc") { port ->
                val api = BackupApi("http://127.0.0.1:$port", "local-test-token")
                val source = api.videoFactory(resource).createDataSource()
                val range = DataSpec.Builder().setUri(Uri.parse(api.resolve(resource.contentPath))).setPosition(1).setLength(3).build()
                try {
                    if (etag == resource.originalETag) assertEquals(3L, source.open(range))
                    else assertThrows(IOException::class.java) { source.open(range) }
                } finally {
                    source.close()
                }
            }
            assertTrue(headers.any { it.equals("Range: bytes=1-3", ignoreCase = true) })
            assertTrue(headers.any { it.equals("If-Range: ${resource.originalETag}", ignoreCase = true) })
        }
    }

    private fun exchange(wireResponse: String, request: (Int) -> Unit): List<String> =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val listener = Executors.newSingleThreadExecutor()
            try {
                val response = listener.submit<List<String>> {
                    server.accept().use { accepted ->
                        accepted.soTimeout = 5_000
                        val input = accepted.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val headers = generateSequence { input.readLine() }.takeWhile(String::isNotEmpty).toList()
                        accepted.getOutputStream().write(wireResponse.toByteArray(Charsets.US_ASCII))
                        headers
                    }
                }
                request(server.localPort)
                response.get(5, TimeUnit.SECONDS)
            } finally {
                listener.shutdownNow()
            }
        }
}
