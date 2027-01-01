package bombaclip.karasu

import android.content.SharedPreferences
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.Proxy
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ClipState(val kind: String, val hash: String, val text: String, val ct: String)

// SHA-1 is the PC protocol's change identifier, never a credential.
fun clipHash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-1").digest(bytes).hex()

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

fun validHost(host: String): Boolean {
    val uri = try { URI(host) } catch (_: java.net.URISyntaxException) { return false }
    return uri.scheme?.lowercase() in listOf("http", "https") && !uri.host.isNullOrBlank() &&
        uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
        (uri.port == -1 || uri.port in 1..65535) && !uri.rawAuthority.endsWith(':') &&
        host.toHttpUrlOrNull() != null
}

private val imageType = Regex("image/[a-zA-Z0-9.+_-]+")
fun validImage(type: String) = imageType.matches(type)

private const val IMAGE_LIMIT = 100 * 1024 * 1024
private const val JSON_LIMIT = 2 * 1024 * 1024
const val TEXT_LIMIT = 200_000

fun InputStream.copyBounded(out: OutputStream, limit: Int = IMAGE_LIMIT, digest: MessageDigest? = null): Int {
    val buffer = ByteArray(32768)
    var total = 0
    while (true) {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        val n = read(buffer)
        if (n == -1) return total
        if (n > limit - total) throw IOException("Transfer exceeds size limit")
        out.write(buffer, 0, n)
        digest?.update(buffer, 0, n)
        total += n
    }
}

// One immutable endpoint per operation/session. A connection test cannot change live credentials.
class Api(val host: String, private val token: String) {
    private var pc: DiscoveredPc? = null
    val connectedHost get() = pc?.url ?: host

    companion object {
        private val client by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        private val direct by lazy { client.newBuilder().proxy(Proxy.NO_PROXY).build() }

        fun saved(prefs: SharedPreferences): Api? {
            val values = prefs.all
            val host = values["host"] as? String ?: return null
            val token = values["token"] as? String ?: ""
            if (host.isEmpty() && token.isNotBlank()) return Api(host, token)
            return if (validHost(host)) Api(host, token) else null
        }
    }

    fun sameEndpoint(other: Api?) = host == other?.host && token == other.token

    private fun request(path: String): Request.Builder {
        if (cancelled || Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        if (host.isEmpty()) {
            require(token.isNotBlank())
            val target = pc?.takeUnless { it.expired() } ?: Discovery(token).find().also { pc = it }
            return Request.Builder().url(target.url + path).header("Authorization", target.authorization)
        }
        return Request.Builder().url(host.trimEnd('/') + path).apply {
            if (token.isNotEmpty()) header("Authorization", "Bearer $token")
        }
    }

    // Each Api belongs to a single sequential worker. Cancel the socket too:
    // interrupting a thread alone cannot reliably wake a blocked network read.
    @Volatile private var activeCall: Call? = null
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }

    private fun <T> execute(request: Request.Builder, read: (Response) -> T): T {
        val call = (if (host.isEmpty()) direct else client).newCall(request.build())
        activeCall = call
        try {
            if (cancelled || Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            call.execute().use {
                if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                return read(it)
            }
        } catch (e: IOException) {
            // The next poll discovers again after a lease, network or USB change.
            pc = null
            throw e
        } finally {
            activeCall = null
        }
    }

    fun poll(since: String): ClipState? = execute(request("/clipboard?since=$since")) {
        if (it.code == 204) return@execute null
        if (it.code != 200) throw IOException("Unexpected clipboard response")
        val bytes = ByteArrayOutputStream()
        it.body!!.byteStream().copyBounded(bytes, JSON_LIMIT)
        val json = JSONObject(bytes.toString("UTF-8"))
        val hash = json.getString("h")
        require(hash.matches(Regex("[a-f0-9]{40}")))
        when (val kind = json.getString("kind")) {
            "text" -> {
                val text = json.getString("text")
                require(text.length <= TEXT_LIMIT && clipHash(text.toByteArray()) == hash)
                ClipState(kind, hash, text, "text/plain")
            }
            "image" -> {
                val type = json.getString("ct")
                require(validImage(type))
                ClipState(kind, hash, "", type)
            }
            else -> throw IOException("Unknown clipboard type")
        }
    }

    fun download(file: File, hash: String) = execute(request("/image")) {
        val digest = MessageDigest.getInstance("SHA-1")
        val size = file.outputStream().use { out -> it.body!!.byteStream().copyBounded(out, digest = digest) }
        // /image can change between the metadata request and this GET.
        if (size == 0 || digest.digest().hex() != hash) throw IOException("Image changed")
    }

    fun postText(text: String) {
        execute(request("/clipboard").post(text.toRequestBody("text/plain; charset=utf-8".toMediaType()))) {}
    }

    fun postImage(file: File, type: String) {
        require(validImage(type) && file.length() in 1..IMAGE_LIMIT.toLong())
        execute(request("/clipboard").post(file.asRequestBody(type.toMediaType()))) {}
    }

    fun postNotification(json: JSONObject) {
        execute(request("/notification").post(json.toString().toRequestBody("application/json".toMediaType()))) {}
    }
}
