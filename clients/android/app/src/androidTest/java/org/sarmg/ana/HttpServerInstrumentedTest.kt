package org.sarmg.ana

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpServerInstrumentedTest {
    @Test fun explicitHttpOriginWorksWithTheInstalledAppNetworkPolicy() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val listener = Executors.newSingleThreadExecutor()
            try {
                val response = listener.submit<List<String>> {
                    server.accept().use { accepted ->
                        accepted.soTimeout = 5_000
                        val input = accepted.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val headers = generateSequence { input.readLine() }.takeWhile(String::isNotEmpty).toList()
                        val bytes = "HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\nfixture"
                        accepted.getOutputStream().write(bytes.toByteArray(Charsets.US_ASCII))
                        headers
                    }
                }
                val output = ByteArrayOutputStream()
                val api = BackupApi("http://127.0.0.1:${server.localPort}", "local-test-token")
                runBlocking { withTimeout(5_000) { api.downloadCancellable("/resource", output) } }
                assertEquals("fixture", output.toString("UTF-8"))
                val headers = response.get(5, TimeUnit.SECONDS)
                assertEquals("GET /resource HTTP/1.1", headers.first())
                assertTrue(headers.any { it.equals("Authorization: Bearer local-test-token", ignoreCase = true) })
            } finally {
                listener.shutdownNow()
            }
        }
    }
}
