package bombaclip.karasu

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import java.io.IOException
import java.security.MessageDigest

// Providers need not expose a length or support reopening the stream. Stage once
// in private cache so the PC gets Content-Length without buffering an image in RAM.
fun <T> ContentResolver.withImage(uri: Uri, fallback: String, cache: File, send: (File, String, String) -> T): T {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val type = getType(uri)?.lowercase()?.takeIf(::validImage) ?: fallback
    require(validImage(type))
    val file = File.createTempFile("upload-", ".tmp", cache)
    try {
        val digest = MessageDigest.getInstance("SHA-1")
        val input = openInputStream(uri) ?: throw IOException("Image unavailable")
        input.use { file.outputStream().use { out -> input.copyBounded(out, digest = digest) } }
        return send(file, type, digest.digest().hex())
    } finally {
        file.delete()
    }
}
