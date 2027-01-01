package bombaclip.karasu

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Mirrors phone notifications to the PC: each posted notification is POSTed
 *  to the bombaclip server, which shows it via notify-send. Fire-and-forget,
 *  no state. Skipped when the "mirror_notifs" pref is off. Identical repeats
 *  within a few seconds (progress/ongoing spam) are coalesced. */
class NotificationMirror : NotificationListenerService() {

    private val prefs by lazy { getSharedPreferences("bombaclip", MODE_PRIVATE) }

    private val worker = ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
        ArrayBlockingQueue(16), ThreadPoolExecutor.DiscardOldestPolicy())

    @Volatile private var sending: Api? = null

    override fun onDestroy() {
        worker.shutdownNow()
        sending?.cancel()
        super.onDestroy()
    }

    /** key -> last sent uptimeMs, guarded by itself. Bounded: drops the oldest. */
    private val recent = LinkedHashMap<String, Long>()
    private val recentLock = Any()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!prefs.getBoolean("mirror_notifs", false)) return
        val pkg = sbn.packageName
        if (pkg == packageName || pkg == "com.android.systemui") return
        // Ongoing stuff (media players, foreground services, progress bars)
        // reposts constantly; mirroring it would DDoS notify-send.
        if (sbn.isOngoing) return
        val extras = sbn.notification.extras
        val title: String
        val text: String
        try {
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().take(512)
            text = pickText(sbn, extras).take(4096)
        } catch (_: Exception) {
            return
        }
        if (title.isBlank() && text.isBlank()) return
        if (!dedup("$pkg|$title|$text")) return
        val api = Api.saved(prefs) ?: return
        worker.execute {
            sending = api
            try {
                if (!prefs.getBoolean("mirror_notifs", false) || worker.isShutdown) return@execute
                val json = JSONObject()
                    .put("app", pickAppName(pkg))
                    .put("title", title)
                    .put("text", text)
                    .put("icon", iconPng(pkg))
                if (prefs.getBoolean("mirror_notifs", false) && !worker.isShutdown &&
                    api.sameEndpoint(Api.saved(prefs))) {
                    api.postNotification(json)
                }
            } catch (e: Exception) {
                Log.w("Bombaclip", "Mirror failed (${e.javaClass.simpleName})")
            } finally {
                sending = null
            }
        }
    }

    private fun pickText(sbn: StatusBarNotification, extras: Bundle): String {
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.let {
            if (it.isNotBlank()) return it
        }
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.let {
            if (it.isNotBlank()) return it
        }
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.joinToString("\n") { it.toString() }
            ?.takeIf { it.isNotBlank() }?.let { return it }
        return sbn.notification.tickerText?.toString().orEmpty()
    }

    /** True if this exact notification wasn't sent in the last window. */
    private fun dedup(key: String): Boolean {
        val now = SystemClock.uptimeMillis()
        synchronized(recentLock) {
            recent[key]?.let { if (now - it < DEDUP_MS) return false }
            recent[key] = now
            if (recent.size > DEDUP_CAP) {
                val oldest = recent.keys.firstOrNull()
                if (oldest != null) recent.remove(oldest)
            }
            return true
        }
    }

    private fun pickAppName(pkg: String): String = try {
        val app = packageManager.getApplicationLabel(
            packageManager.getApplicationInfo(pkg, 0))
        app?.toString() ?: pkg
    } catch (_: Exception) {
        pkg
    }

    private fun iconPng(pkg: String): String = try {
        val size = 48
        val d = packageManager.getApplicationIcon(pkg)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, size, size)
        d.draw(canvas)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        if (!bmp.isRecycled) bmp.recycle()
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    } catch (_: Exception) {
        ""
    }

    companion object {
        private const val DEDUP_MS = 4000L
        private const val DEDUP_CAP = 64
    }
}
