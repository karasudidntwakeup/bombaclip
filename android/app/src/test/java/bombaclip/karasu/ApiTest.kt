package bombaclip.karasu

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files

class ApiTest {
    private val server = MockWebServer()
    private val host = server.url("/").toString()
    private val api = Api(host, "live")

    @After fun close() = server.shutdown()

    @Test fun validatesServerAddress() {
        for (invalid in listOf("", "http", "http://", "https://:9", "file:///test", "http://a:0",
            "http://a:", "http://a:65536", "http://user@a", "http://a?b", "https://a/#fragment")) {
            assertFalse(invalid, validHost(invalid))
        }
        for (valid in listOf(host, "http://[::1]:8080", "https://my-pc.local/base/")) {
            assertTrue(valid, validHost(valid))
        }
    }

    @Test fun transferLimitIncludesExactBoundary() {
        val out = ByteArrayOutputStream()
        assertEquals(3, "abc".byteInputStream().copyBounded(out, 3))
        assertThrows(IOException::class.java) { "abcd".byteInputStream().copyBounded(out, 3) }
        assertEquals("abc", out.toString())
    }

    @Test fun testConnectionCannotChangeLiveToken() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(204)) }
        assertNull(Api(host, "trial").poll(""))
        api.postText("hello")
        Api(host, "").poll("")
        assertEquals("Bearer trial", server.takeRequest().getHeader("Authorization"))
        val post = server.takeRequest()
        assertEquals("Bearer live", post.getHeader("Authorization"))
        assertEquals("hello", post.body.readUtf8())
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test fun cancelledSessionCannotSubmitAnotherRequest() {
        api.cancel()
        assertThrows(IOException::class.java) { api.postText("stale") }
        assertEquals(0, server.requestCount)
    }

    @Test fun rejectsRedirectsAndAuthenticationErrors() {
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", host + "other"))
        server.enqueue(MockResponse().setResponseCode(401))
        assertThrows(IOException::class.java) { api.postText("private") }
        assertThrows(IOException::class.java) { api.poll("") }
        assertEquals(2, server.requestCount)
    }

    @Test fun matchesDesktopProtocolAndRejectsMismatchedHash() {
        val hash = "a9993e364706816aba3e25717850c26c9cd0d89d"
        val json = JSONObject().put("kind", "text").put("h", hash).put("text", "abc")
        server.enqueue(MockResponse().setBody(json.toString()))
        assertEquals("abc", api.poll("")?.text)
        assertEquals("/clipboard?since=", server.takeRequest().path)
        server.enqueue(MockResponse().setBody(json.put("text", "changed").toString()))
        assertThrows(IllegalArgumentException::class.java) { api.poll(hash) }
    }

    @Test fun rejectsChangedOrEmptyImageAndAllowsRetry() {
        val file = Files.createTempFile("clip", ".png").toFile()
        try {
            val hash = clipHash("image".toByteArray())
            for (bad in listOf("", "stale")) {
                server.enqueue(MockResponse().setBody(bad))
                assertThrows(IOException::class.java) { api.download(file, hash) }
            }
            server.enqueue(MockResponse().setBody("image"))
            api.download(file, hash)
            assertEquals("image", file.readText())
        } finally {
            file.delete()
        }
    }

    @Test fun onlyUsesKnownClipboardTransactions() {
        assertNull(ShizukuClipboard.transaction(28))
        assertEquals(3, ShizukuClipboard.transaction(30))
        assertEquals(4, ShizukuClipboard.transaction(31))
        assertEquals(4, ShizukuClipboard.transaction(36))
        assertNull(ShizukuClipboard.transaction(37))
    }
}
