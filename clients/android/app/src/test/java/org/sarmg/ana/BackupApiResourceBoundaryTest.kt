package org.sarmg.ana

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class BackupApiResourceBoundaryTest {
    private val resource = RemoteResource("fixture", "primary", "media.jpg", "image/jpeg", "/image", 7, null, "a".repeat(64))

    @Test fun onlySameOriginResourcesAreAcceptedForHttps() {
        val api = BackupApi("https://backup.example.test", "secret")
        assertEquals("https://backup.example.test/v1/resources/id/content", api.resolve("/v1/resources/id/content"))
        assertEquals("https://backup.example.test/a", api.resolve("https://backup.example.test/a"))
        for (url in listOf("http://backup.example.test/a", "https://evil.example/a", "//evil.example/a",
            "https://backup.example.test:444/a", "https://user:pass@backup.example.test/a")) {
            assertThrows(IllegalArgumentException::class.java) { api.resolve(url) }
        }
    }

    @Test fun explicitHttpOriginAcceptsOnlyItsOwnSchemeHostAndPort() {
        val api = BackupApi("http://10.8.0.1:9081/", "secret")
        assertEquals("http://10.8.0.1:9081", api.serverUrl)
        assertEquals("http://10.8.0.1:9081/v1/resources/id/content", api.resolve("/v1/resources/id/content"))
        assertEquals("http://10.8.0.1:9081/a", api.resolve("http://10.8.0.1:9081/a"))
        for (url in listOf("https://10.8.0.1:9081/a", "http://10.8.0.1/a", "//10.8.0.2:9081/a",
            "http://user:pass@10.8.0.1:9081/a")) {
            assertThrows(IllegalArgumentException::class.java) { api.resolve(url) }
        }
    }

    @Test fun serverAddressRequiresAnExplicitHttpOrHttpsRoot() {
        for (url in listOf("backup.example.test", "https:backup.example.test", "ftp://backup.example.test",
            "http://backup.example.test/library", "http://backup.example.test/?q=1",
            "https://backup.example.test/#fragment", "http://user:pass@backup.example.test")) {
            assertThrows(IllegalArgumentException::class.java) { BackupApi.serverOrigin(url) }
        }
    }
    @Test fun streamingRejectsRedirectResponsesWithoutWritingTheirBody() {
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            assertEquals("backup.example.test", chain.request().url.host)
            assertEquals("/image", chain.request().url.encodedPath)
            assertEquals("Bearer secret", chain.request().header("Authorization"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302)
                .message("Moved").header("Location", "https://evil.example/content")
                .body("redirect response".toResponseBody()).build()
        }.build()
        val output = ByteArrayOutputStream()
        val api = BackupApi("https://backup.example.test/", "secret", client)
        assertThrows(IllegalStateException::class.java) { runBlocking { api.downloadCancellable(resource, output) } }
        assertEquals(1, requests)
        assertEquals(0, output.size())
    }

    @Test fun resourceDownloadsRequireTheRepresentationETagBeforeWriting() {
        val previewTag = "\"account:${resource.contentBlake3}:preview1600-v1\""
        for ((preview, etag, accepted) in listOf(
            Triple(false, resource.originalETag, true), Triple(false, null, false), Triple(false, previewTag, false),
            Triple(true, previewTag, true), Triple(true, resource.originalETag, false), Triple(true, null, false),
        )) {
            var received: okhttp3.Request? = null
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                received = request
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .apply { etag?.let { header("ETag", it) } }.body("fixture".toResponseBody()).build()
            }.build()
            val api = BackupApi("https://backup.example.test", "secret", client)
            val output = ByteArrayOutputStream()
            if (accepted) {
                runBlocking { api.downloadCancellable(resource, output, preview) }
                assertEquals("fixture", output.toString("UTF-8"))
            } else {
                assertThrows(IllegalStateException::class.java) { runBlocking { api.downloadCancellable(resource, output, preview) } }
                assertEquals(0, output.size())
            }
            val request = checkNotNull(received)
            assertEquals(if (preview) "/v1/resources/fixture/preview" else "/image", request.url.encodedPath)
            assertNull(request.header("If-Range"))
        }
    }
}
