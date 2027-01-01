package bombaclip.karasu

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class DiscoveredPc(val url: String, val authorization: String) {
    private val created = System.nanoTime()
    fun expired() = System.nanoTime() - created >= TimeUnit.SECONDS.toNanos(60)
}

// The shared token stays local. A fresh nonce binds the reply to this lookup,
// and a separate, short-lived credential authenticates the HTTP requests.
internal class Discovery(private val token: String) {
    companion object {
        const val PORT = 38080
        private val usb by lazy {
            OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(700, TimeUnit.MILLISECONDS).build()
        }
    }

    private val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.hex()
    val probe = "bc1 find $nonce " + mac("bc1 find $nonce")

    private fun mac(message: String): String {
        val hmac = Mac.getInstance("HmacSHA256")
        hmac.init(SecretKeySpec(token.toByteArray(), "HmacSHA256"))
        return hmac.doFinal(message.toByteArray()).hex()
    }

    fun verify(reply: String, source: String): DiscoveredPc? {
        val parts = reply.split(' ')
        if (parts.size != 7 || parts[0] != "bc1" || parts[1] != "here" ||
            parts[2] != nonce || parts[3] != source) return null
        val port = parts[4].toIntOrNull() ?: return null
        if (port !in 1..65535 || !parts[5].matches(Regex("[0-9]{10}"))) return null
        val expected = mac(reply.substringBeforeLast(' '))
        if (!MessageDigest.isEqual(expected.toByteArray(), parts.last().toByteArray())) return null
        val session = "$nonce ${parts[5]}"
        return DiscoveredPc("http://$source:$port", "Bombaclip $session " + mac("bc1 session $session"))
    }

    private fun overUsb(): DiscoveredPc? {
        val request = Request.Builder().url("http://127.0.0.1:$PORT/discover")
            .header("X-Bombaclip", probe).build()
        usb.newCall(request).execute().use {
            if (it.code != 200 || it.body!!.contentLength() !in 1L..256L) return null
            return verify(it.body!!.string(), "127.0.0.1")
        }
    }

    fun find(): DiscoveredPc {
        // Only a user-configured adb reverse can connect the phone's localhost
        // to the PC. No VPN routing or device permissions are changed here.
        try {
            overUsb()?.let { return it }
        } catch (_: IOException) {
            // No USB tunnel. Discover on the default network.
        }
        DatagramSocket(null).use { socket ->
            socket.broadcast = true
            socket.bind(InetSocketAddress("0.0.0.0", 0))
            val bytes = probe.toByteArray()
            val target = InetAddress.getByName("255.255.255.255")
            val packet = DatagramPacket(bytes, bytes.size, target, PORT)
            val buffer = ByteArray(256)
            repeat(2) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                socket.send(packet)
                val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(650)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    val left = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime())
                    if (left <= 0) break
                    socket.soTimeout = left.toInt()
                    val response = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(response)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    if (response.port != PORT || response.address.isLoopbackAddress) continue
                    val source = response.address.hostAddress ?: continue
                    verify(String(buffer, 0, response.length), source)?.let { return it }
                }
            }
        }
        throw IOException("No matching PC found")
    }
}
