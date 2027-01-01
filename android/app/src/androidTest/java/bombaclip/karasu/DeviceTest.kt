package bombaclip.karasu

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = context.getSharedPreferences("bombaclip", Context.MODE_PRIVATE)

    @Test fun testAutomaticUsbDiscovery() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("usbDiscovery") == "true")
        val old = prefs.all
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.findViewById<EditText>(R.id.server).setText("")
                it.findViewById<EditText>(R.id.token).setText("test-only-shared-key")
                it.findViewById<Button>(R.id.test).performClick()
            }
            waitUntil {
                var ok = false
                scenario.onActivity {
                    ok = it.findViewById<TextView>(R.id.status_headline).text == it.getString(R.string.reachable) &&
                        it.findViewById<TextView>(R.id.status_sub).text == "http://127.0.0.1:38080"
                }
                ok
            }
            assertEquals(old, prefs.all)
        }
    }

    @Test fun invalidServerDoesNotStartAndDraftSurvivesRecreation() {
        check(!prefs.getBoolean("syncing", false))
        val old = prefs.getString("host", null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                val server = it.findViewById<EditText>(R.id.server)
                server.setText("http://")
                it.findViewById<Button>(R.id.start_stop).performClick()
                assertNotNull(server.error)
                assertFalse(prefs.getBoolean("syncing", false))
                assertEquals(old, prefs.getString("host", null))
            }
            scenario.recreate()
            scenario.onActivity {
                assertEquals("http://", it.findViewById<EditText>(R.id.server).text.toString())
                assertEquals(it.getString(R.string.start_sync), it.findViewById<Button>(R.id.start_stop).text)
            }
        }
    }

    @Test fun testConnectionDoesNotSaveDraftOrStartSync() {
        check(!prefs.getBoolean("syncing", false))
        val old = prefs.all
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(204))
            val host = server.url("/").toString()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    it.findViewById<EditText>(R.id.server).setText(host)
                    it.findViewById<EditText>(R.id.token).setText("test-only")
                    it.findViewById<Button>(R.id.test).performClick()
                }
                val request = server.takeRequest(5, TimeUnit.SECONDS)
                assertEquals("Bearer test-only", request?.getHeader("Authorization"))
                waitUntil {
                    var done = false
                    scenario.onActivity {
                        done = it.findViewById<TextView>(R.id.status_headline).text == it.getString(R.string.reachable)
                    }
                    done
                }
                assertEquals(old, prefs.all)
            }
        }
    }

    @Test fun lightAndDarkModesRespectSystemBarsAndKeepActionsVisible() {
        val original = AppCompatDelegate.getDefaultNightMode()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        try {
            for (mode in listOf(AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.MODE_NIGHT_YES)) {
                instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(mode) }
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val dark = (it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                            Configuration.UI_MODE_NIGHT_YES
                        assertEquals(mode == AppCompatDelegate.MODE_NIGHT_YES, dark)
                        val scroll = it.findViewById<View>(R.id.scroll)
                        val action = it.findViewById<Button>(R.id.start_stop)
                        val pos = IntArray(2)
                        action.getLocationInWindow(pos)
                        assertTrue(action.isShown && action.width > 0)
                        assertTrue(pos[1] >= scroll.paddingTop)
                        assertTrue(pos[0] + action.width <= scroll.width - scroll.paddingRight)
                    }
                }
            }
        } finally {
            instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(original) }
        }
    }

    @Test fun narrowAndWideLayoutsKeepButtonsInsideTheirRows() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for ((width, font) in listOf(320 to 1.5f, 600 to 1f, 840 to 1.3f)) {
                val config = Configuration(context.resources.configuration).apply {
                    screenWidthDp = width
                    fontScale = font
                }
                val themed = ContextThemeWrapper(context.createConfigurationContext(config), R.style.Theme_Bombaclip)
                val root = LayoutInflater.from(themed).inflate(R.layout.activity_main, null) as ScrollView
                adaptControls(root, config)
                val px = (width * themed.resources.displayMetrics.density).toInt()
                root.measure(View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                root.layout(0, 0, px, root.measuredHeight)
                for (id in listOf(R.id.start_stop, R.id.test, R.id.grant_access, R.id.shizuku_action)) {
                    val button = root.findViewById<Button>(id)
                    assertTrue(button.width > 0 && button.height > 0)
                    assertTrue(button.left >= 0 && button.right <= (button.parent as View).width)
                    assertTrue(button.layout.getEllipsisCount(0) == 0)
                }
            }
        }
    }

    @Test fun shareTextReachesOnlyConfiguredEndpoint() {
        check(!prefs.getBoolean("syncing", false) && !prefs.getBoolean("mirror_notifs", false))
        val host = prefs.getString("host", null)
        val token = prefs.getString("token", null)
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("ok"))
                prefs.edit().putString("host", server.url("/").toString()).putString("token", "qa").apply()
                val intent = Intent(context, ShareReceiverActivity::class.java)
                    .setAction(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "QA 🎈")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                val request = server.takeRequest(5, TimeUnit.SECONDS)
                assertEquals("/clipboard", request?.path)
                assertEquals("Bearer qa", request?.getHeader("Authorization"))
                assertEquals("QA 🎈", request?.body?.readUtf8())
            }
        } finally {
            check(prefs.edit().putString("host", host).putString("token", token).commit())
        }
    }
}

fun waitUntil(condition: () -> Boolean) {
    repeat(100) {
        if (condition()) return
        Thread.sleep(100)
    }
    fail("Condition did not become true in ten seconds")
}
