package bombaclip.karasu

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

class ShareReceiverActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val model = ViewModelProvider(this)[ShareModel::class.java]
        val result = model.send(intent)
        lifecycleScope.launch {
            Toast.makeText(this@ShareReceiverActivity, result.await(), Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}

// Survives rotation without posting the same share twice or retaining an Activity.
class ShareModel(application: Application) : AndroidViewModel(application) {
    private var request: Deferred<Int>? = null

    fun send(intent: Intent): Deferred<Int> = request ?: viewModelScope.async {
        try {
            runInterruptible(Dispatchers.IO) { upload(intent) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            R.string.send_failed
        }
    }.also { request = it }

    private fun upload(intent: Intent): Int {
        val app = getApplication<Application>()
        if (intent.action != Intent.ACTION_SEND) return R.string.nothing_to_share
        val api = Api.saved(app.getSharedPreferences("bombaclip", Context.MODE_PRIVATE))
            ?: return R.string.configure_first
        val type = intent.type?.lowercase() ?: return R.string.nothing_to_share
        if (type.startsWith("image/")) {
            val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                ?: return R.string.nothing_to_share
            require(uri.authority != "${app.packageName}.fileprovider")
            app.contentResolver.withImage(uri, type, app.cacheDir) { file, mime, _ ->
                api.postImage(file, mime)
            }
        } else {
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            if (type != "text/plain" || text.isNullOrEmpty()) return R.string.nothing_to_share
            api.postText(text)
        }
        return R.string.sent
    }
}
