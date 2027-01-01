package bombaclip.karasu

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class ClipboardSyncService : Service() {
    private val prefs by lazy { getSharedPreferences("bombaclip", MODE_PRIVATE) }
    private val clipboard by lazy { getSystemService(ClipboardManager::class.java) }
    private val scope = MainScope()
    private var worker: Job? = null
    private var endpoint: Api? = null
    private var watching = false
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var revision = 0L
    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        revision++
        changes.trySend(Unit)
    }

    companion object {
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ClipboardSyncService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ClipboardSyncService::class.java))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val api = Api.saved(prefs)
        if (api == null || !prefs.getBoolean("syncing", false)) return shutdown()
        if (worker?.isActive == true && api.sameEndpoint(endpoint)) return START_STICKY
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("sync", getString(R.string.sync_channel), NotificationManager.IMPORTANCE_LOW)
            )
            val notification = NotificationCompat.Builder(this, "sync")
                .setContentTitle(getString(R.string.launcher_name))
                .setContentText(getString(R.string.sync_target, api.host.ifEmpty { getString(R.string.auto_address) }))
                .setSmallIcon(R.drawable.ic_sync)
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                    Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(1, notification)
            }
            if (!watching) {
                clipboard.addPrimaryClipChangedListener(listener)
                watching = true
            }
        } catch (e: RuntimeException) {
            Log.w("Bombaclip", "Cannot start sync (${e.javaClass.simpleName})")
            return shutdown()
        }
        cancelWorker()
        prefs.edit().remove("resolvedHost").apply()
        endpoint = api
        changes.tryReceive()
        worker = scope.launch { Session(api).run() }
        return START_STICKY
    }

    private fun cancelWorker() {
        worker?.cancel()
        endpoint?.cancel()
        endpoint = null
    }

    private fun shutdown(): Int {
        cancelWorker()
        prefs.edit().putBoolean("syncing", false).remove("offline").apply()
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        shutdown()
    }

    // One writer per session. All network, provider, hashing and Shizuku work
    // runs off main. Returning to the main dispatcher checks cancellation before
    // changing the clipboard or persisting a hash from an old session.
    private inner class Session(private val api: Api) {
        private var lastHash = if (prefs.getString("syncedHost", "") == api.host)
            prefs.getString("lastHash", "").orEmpty() else ""
        private var lastPhoneHash: String? = null
        private var pending: ClipData? = null
        private var failures = 0

        suspend fun run() {
            var handled = revision
            while (currentCoroutineContext().isActive && prefs.getBoolean("syncing", false)) {
                try {
                    val before = revision
                    if (handled != before) {
                        handled = before
                        pending = runInterruptible(Dispatchers.IO) { clipboard.primaryClip }
                    }
                    upload()
                    if (revision == before) poll(before)
                    if (api.host.isEmpty() && api.connectedHost.isNotEmpty() &&
                        api.connectedHost != prefs.getString("resolvedHost", "")) {
                        prefs.edit().putString("resolvedHost", api.connectedHost).apply()
                    }
                    if (failures != 0 || prefs.getBoolean("offline", false)) {
                        prefs.edit().remove("offline").apply()
                    }
                    failures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Blocking I/O may throw IOException instead of CancellationException.
                    currentCoroutineContext().ensureActive()
                    if (!prefs.getBoolean("syncing", false)) return
                    if (failures == 0) {
                        Log.w("Bombaclip", "Sync failed, retrying (${e.javaClass.simpleName})")
                        prefs.edit().putBoolean("offline", true).apply()
                    }
                    failures = minOf(failures + 1, 4)
                }
                val wait = minOf(1500L shl failures, 15000L)
                if (handled == revision) withTimeoutOrNull(wait) { changes.receive() }
            }
        }

        private suspend fun upload() {
            val clip = pending
            // A pre-existing clipboard is not a new phone copy. Never push it
            // over the PC's content when starting or changing servers.
            if (clip == null && lastPhoneHash == null) {
                lastPhoneHash = runInterruptible(Dispatchers.IO) {
                    ShizukuClipboard.read()?.let { clipHash(it.toByteArray()) }.orEmpty()
                }
                return
            }
            val hash = runInterruptible(Dispatchers.IO) {
                val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
                val uri = item?.uri
                if (uri != null) {
                    if (uri.authority == "$packageName.fileprovider" ||
                        uri.scheme != "content" || !clip.description.hasMimeType("image/*")) {
                        return@runInterruptible null
                    }
                    val type = clip.description.getMimeType(0)
                    var staged = false
                    try {
                        contentResolver.withImage(uri, type, cacheDir) { file, mime, h ->
                            staged = true
                            if (h != lastPhoneHash) api.postImage(file, mime)
                            h
                        }
                    } catch (e: Exception) {
                        if (staged) throw e
                        // A revoked URI grant cannot be retried indefinitely.
                        Log.w("Bombaclip", "Cannot read image (${e.javaClass.simpleName})")
                        null
                    }
                } else {
                    val text = (if (clip == null) ShizukuClipboard.read() else item?.text?.toString())
                        ?: return@runInterruptible null
                    if (text.length > TEXT_LIMIT) return@runInterruptible null
                    val h = clipHash(text.toByteArray())
                    if (h != lastPhoneHash) api.postText(text)
                    h
                }
            }
            pending = null
            if (hash != null && hash != lastPhoneHash) record(hash)
        }

        private suspend fun poll(before: Long) {
            val state = runInterruptible(Dispatchers.IO) { api.poll(lastHash) } ?: return
            if (revision != before || state.hash == lastHash) return
            val clip = runInterruptible(Dispatchers.IO) {
                if (state.kind == "image") imageClip(state)
                else ClipData.newPlainText("bombaclip", state.text)
            }
            // Background copies may never trigger our listener. Recheck after
            // a slow GET so a more recent phone copy wins on the next pass.
            val phoneChanged = runInterruptible(Dispatchers.IO) {
                val text = ShizukuClipboard.read()
                text != null && text.length <= TEXT_LIMIT && clipHash(text.toByteArray()) != lastPhoneHash
            }
            if (phoneChanged || revision != before || !prefs.getBoolean("syncing", false)) return
            clipboard.setPrimaryClip(clip)
            record(state.hash)
            if (state.kind == "image") withContext(Dispatchers.IO) {
                File(cacheDir, "clips").listFiles()?.filter { !it.name.startsWith(state.hash) }
                    ?.forEach { it.delete() }
            }
        }

        private fun record(hash: String) {
            lastPhoneHash = hash
            lastHash = hash
            prefs.edit().putString("lastHash", hash).putString("syncedHost", api.host).apply()
        }

        private fun imageClip(state: ClipState): ClipData {
            val dir = File(cacheDir, "clips").apply { mkdirs() }
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(state.ct) ?: "img"
            val file = File(dir, "${state.hash}.$ext")
            val temp = File.createTempFile("download-", ".tmp", cacheDir)
            try {
                api.download(temp, state.hash)
                check(temp.renameTo(file))
            } finally {
                temp.delete()
            }
            val uri = FileProvider.getUriForFile(this@ClipboardSyncService, "$packageName.fileprovider", file)
            return ClipData(ClipDescription("bombaclip", arrayOf(state.ct)), ClipData.Item(uri))
        }
    }

    override fun onDestroy() {
        cancelWorker()
        scope.cancel()
        if (watching) {
            try {
                clipboard.removePrimaryClipChangedListener(listener)
            } catch (e: RuntimeException) {
                Log.w("Bombaclip", "Clipboard disconnected (${e.javaClass.simpleName})")
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
