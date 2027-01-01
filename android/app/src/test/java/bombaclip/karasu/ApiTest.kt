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
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class ApiTest {
    private val server = MockWebServer()
    private val host = server.url("/").toString()
    private val api = Api(host, "live")

    @After fun close() = server.shutdown()

    @Test fun discoveryRejectsForgedRedirectedAndReplayedReplies() {
        val token = "test-only-shared-key"
        val lookup = Discovery(token)
        val nonce = lookup.probe.split(' ')[2]
        assertFalse(lookup.probe.contains(token))
        fun sign(value: String): String = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(token.toByteArray(), "HmacSHA256"))
            doFinal(value.toByteArray()).hex()
        }
        val body = "bc1 here $nonce 10.0.0.2 8090 2000000000"
        val reply = body + " " + sign(body)
        val pc = checkNotNull(lookup.verify(reply, "10.0.0.2"))
        assertEquals("http://10.0.0.2:8090", pc.url)
        assertEquals("Bombaclip $nonce 2000000000 " + sign("bc1 session $nonce 2000000000"), pc.authorization)
        assertNull(lookup.verify(reply.replace(" 8090 ", " 8091 "), "10.0.0.2"))
        assertNull(lookup.verify(reply, "10.0.0.3"))
        assertNull(Discovery(token).verify(reply, "10.0.0.2"))
        assertNull(lookup.verify("invalid", "10.0.0.2"))
    }

    @Test fun automaticModeRequiresAToken() {
        assertThrows(IllegalArgumentException::class.java) { Api("", "").poll("") }
    }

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
