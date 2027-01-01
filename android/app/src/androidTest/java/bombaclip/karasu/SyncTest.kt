package bombaclip.karasu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Button
import android.widget.EditText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class SyncTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = context.getSharedPreferences("bombaclip", Context.MODE_PRIVATE)
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val args = InstrumentationRegistry.getArguments()

    private fun session(block: (ActivityScenario<MainActivity>, MockWebServer) -> Unit) {
        check(!prefs.getBoolean("syncing", false) && !prefs.getBoolean("mirror_notifs", false))
        val old = prefs.all
        try {
            MockWebServer().use { server ->
                val host = server.url("/").toString()
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity {
                        it.findViewById<EditText>(R.id.server).setText(host)
                        it.findViewById<EditText>(R.id.token).setText("")
                    }
                    block(scenario, server)
                }
            }
        } finally {
            ClipboardSyncService.stop(context)
            val edit = prefs.edit()
            for (key in listOf("host", "token", "syncedHost", "lastHash")) {
                edit.putString(key, old[key] as? String)
            }
            for (key in listOf("syncing", "offline")) {
                if (old.containsKey(key)) edit.putBoolean(key, old[key] as Boolean) else edit.remove(key)
            }
            check(edit.commit())
        }
    }

    private fun ActivityScenario<MainActivity>.toggle() {
        onActivity { it.findViewById<Button>(R.id.start_stop).performClick() }
    }

    @Test fun failedPollRecoversAfterRecreationAndStop() = session { scenario, server ->
        server.enqueue(MockResponse().setResponseCode(401))
        repeat(5) { server.enqueue(MockResponse().setResponseCode(204)) }
        scenario.toggle()
        waitUntil { prefs.getBoolean("offline", false) }
        scenario.recreate()
        waitUntil { server.requestCount >= 2 && !prefs.getBoolean("offline", false) }
        assertTrue(prefs.getBoolean("syncing", false))
        scenario.toggle()
        assertFalse(prefs.getBoolean("syncing", false))
        val count = server.requestCount
        Thread.sleep(1800)
        assertEquals(count, server.requestCount)
    }

    @Test fun stopDuringPollDiscardsLateResult() = session { scenario, server ->
        server.enqueue(MockResponse().setBody("{}").setBodyDelay(1, java.util.concurrent.TimeUnit.SECONDS))
        scenario.toggle()
        waitUntil { server.requestCount == 1 }
        scenario.toggle()
        Thread.sleep(1500)
        assertFalse(prefs.getBoolean("offline", false))
        assertFalse(prefs.getBoolean("syncing", false))
    }

    @Test fun twoWayTextNoEchoAndImageRetry() {
        assumeTrue(args.getString("clipboard") == "true")
        session { scenario, server ->
            assumeTrue(Build.VERSION.SDK_INT >= 28)
            scenario.onActivity { assertTrue(it.hasWindowFocus()) }
            assumeTrue("Requires an empty clipboard", !clipboard.hasPrimaryClip())
            val phone = "qa-phone"
            val pc = "qa-desktop"
            val png = android.util.Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=",
                android.util.Base64.DEFAULT)
            val imageHash = clipHash(png)
            val remote = AtomicReference(pc)
            val posts = AtomicInteger()
            val images = AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "POST") {
                        posts.incrementAndGet()
                        if (request.body.readUtf8() == phone) remote.set(phone)
                        return MockResponse().setBody("ok")
                    }
                    if (request.path == "/image") {
                        if (images.incrementAndGet() == 1) return MockResponse().setBody("stale")
                        return MockResponse().setBody(Buffer().write(png))
                    }
                    val value = remote.get()
                    val image = value == "image"
                    val hash = if (image) imageHash else clipHash(value.toByteArray())
                    if (request.path?.endsWith("since=$hash") == true) return MockResponse().setResponseCode(204)
                    return MockResponse().setBody(JSONObject().put("kind", if (image) "image" else "text")
                        .put("text", value).put("ct", "image/png").put("h", hash).toString())
                }
            }
            try {
                scenario.toggle()
                waitUntil { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == pc }
                if (args.getString("shizuku") == "true") {
                    scenario.moveToState(Lifecycle.State.CREATED)
                    assertTrue(ShizukuClipboard.read() == pc)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                }
                clipboard.setPrimaryClip(ClipData.newPlainText("qa", phone))
                waitUntil { remote.get() == phone }
                remote.set("image")
                waitUntil { images.get() > 0 && prefs.getBoolean("offline", false) }
                assertNotEquals(imageHash, prefs.getString("lastHash", ""))
                waitUntil { prefs.getString("lastHash", "") == imageHash }
                val uri = checkNotNull(clipboard.primaryClip?.getItemAt(0)?.uri)
                assertArrayEquals(png, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
                assertEquals(1, posts.get())
            } finally {
                scenario.moveToState(Lifecycle.State.RESUMED)
                if (prefs.getBoolean("syncing", false)) scenario.toggle()
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val current = clipboard.primaryClip?.getItemAt(0)
                if (current?.text?.toString() in listOf(phone, pc) ||
                    current?.uri?.authority == "${context.packageName}.fileprovider") {
                    if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                }
            }
        }
    }
}
