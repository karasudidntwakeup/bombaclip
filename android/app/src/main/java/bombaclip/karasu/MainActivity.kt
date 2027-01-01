package bombaclip.karasu

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {
    private lateinit var serverInput: TextInputEditText
    private lateinit var tokenInput: TextInputEditText
    private lateinit var startStop: Button
    private lateinit var test: Button
    private lateinit var shizukuAction: Button
    private val prefs by lazy { getSharedPreferences("bombaclip", MODE_PRIVATE) }
    private val syncing get() = prefs.getBoolean("syncing", false)
    private var testing: Job? = null
    private var testApi: Api? = null
    private var checking: Job? = null
    private var observing = false
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "syncing" || key == "offline" || key == "resolvedHost") render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        val scroll = findViewById<ScrollView>(R.id.scroll)
        WindowCompat.getInsetsController(window, scroll).isAppearanceLightNavigationBars =
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
                Configuration.UI_MODE_NIGHT_YES
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        serverInput = findViewById(R.id.server)
        tokenInput = findViewById(R.id.token)
        startStop = findViewById(R.id.start_stop)
        test = findViewById(R.id.test)
        shizukuAction = findViewById(R.id.shizuku_action)
        shizukuAction.isEnabled = false
        adaptControls(scroll, resources.configuration)
        serverInput.setText(prefs.getString("host", ""))
        tokenInput.setText(prefs.getString("token", ""))
        findViewById<TextView>(R.id.version_footer).text =
            getString(R.string.version_footer, packageManager.getPackageInfo(packageName, 0).versionName)
        val mirror = findViewById<MaterialSwitch>(R.id.mirror_switch)
        mirror.isChecked = prefs.getBoolean("mirror_notifs", false)
        mirror.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("mirror_notifs", on).apply()
            refreshNotifUi()
            if (on && !hasNotificationAccess()) openNotificationSettings()
        }
        findViewById<Button>(R.id.grant_access).setOnClickListener { openNotificationSettings() }
        shizukuAction.setOnClickListener { requestPermission() }
        startStop.setOnClickListener {
            cancelTest()
            render()
            if (syncing) {
                prefs.edit().putBoolean("syncing", false).remove("offline").apply()
                ClipboardSyncService.stop(this)
            } else {
                val host = validatedHost() ?: return@setOnClickListener
                val token = tokenInput.text.toString().trim()
                val edit = prefs.edit().remove("resolvedHost")
                if (host.isEmpty() && token != prefs.getString("token", "")) {
                    edit.remove("lastHash").remove("syncedHost")
                }
                edit.putString("host", host).putString("token", token)
                    .putBoolean("syncing", true).remove("offline").apply()
                startServiceSafely()
            }
            render()
        }
        test.setOnClickListener { testConnection() }
        if (syncing) startServiceSafely()
    }

    private fun startServiceSafely() {
        try {
            ClipboardSyncService.start(this)
        } catch (_: RuntimeException) {
            prefs.edit().putBoolean("syncing", false).apply()
            toast(R.string.sync_failed)
        }
    }

    private fun validatedHost(): String? {
        val host = serverInput.text.toString().trim()
        if (host.isEmpty() && tokenInput.text.isNullOrBlank()) {
            tokenInput.error = getString(R.string.token_required)
            return null
        }
        if (host.isNotEmpty() && !validHost(host)) {
            serverInput.error = getString(R.string.bad_url)
            return null
        }
        if (tokenInput.text.toString().trim().any { it.code !in 32..126 }) {
            tokenInput.error = getString(R.string.bad_token)
            return null
        }
        return host
    }

    private fun cancelTest() {
        testing?.cancel()
        testApi?.cancel()
        testApi = null
        test.isEnabled = true
    }

    private fun testConnection() {
        val host = validatedHost() ?: return
        val api = Api(host, tokenInput.text.toString().trim())
        testApi = api
        test.isEnabled = false
        setStatus(R.color.status_warn, R.string.testing, host.ifEmpty { getString(R.string.finding_pc) })
        testing = lifecycleScope.launch {
            val ok = try {
                runInterruptible(Dispatchers.IO) { api.poll("") }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            ensureActive()
            testApi = null
            test.isEnabled = true
            val result = when {
                ok -> R.string.reachable
                host.isEmpty() -> R.string.pc_missing
                else -> R.string.unreachable
            }
            if (syncing) render()
            else setStatus(if (ok) R.color.status_ok else R.color.status_bad, result,
                api.connectedHost.ifEmpty { getString(R.string.check_network) })
            toast(result)
        }
    }

    private fun render() {
        val host = prefs.getString("host", "").orEmpty()
        val resolved = prefs.getString("resolvedHost", "").orEmpty()
        val label = getString(if (syncing) R.string.stop_sync else R.string.start_sync)
        if (startStop.text != label) startStop.text = label
        when {
            !syncing -> setStatus(R.color.status_idle, R.string.sync_off,
                host.ifEmpty { getString(R.string.auto_address) })
            prefs.getBoolean("offline", false) -> setStatus(R.color.status_warn, R.string.retrying,
                host.ifEmpty { getString(R.string.check_network) })
            host.isEmpty() && resolved.isEmpty() -> setStatus(R.color.status_warn,
                R.string.finding_pc, getString(R.string.auto_address))
            else -> setStatus(R.color.status_ok, R.string.syncing, host.ifEmpty { resolved })
        }
    }

    private fun setStatus(color: Int, headline: Int, sub: String) {
        val dot = findViewById<ImageView>(R.id.status_dot)
        if (dot.isLaidOut && dot.tag != color) {
            dot.alpha = 0.4f
            dot.animate().alpha(1f).setDuration(180).start()
        }
        dot.tag = color
        dot.setColorFilter(ContextCompat.getColor(this, color))
        findViewById<TextView>(R.id.status_headline).setText(headline)
        findViewById<TextView>(R.id.status_sub).text = sub
    }

    private val received = Shizuku.OnBinderReceivedListener { refreshShizuku() }
    private val dead = Shizuku.OnBinderDeadListener { refreshShizuku() }
    private val permission = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (observing && code == REQUEST) {
            if (result != PackageManager.PERMISSION_GRANTED) toast(R.string.shizuku_denied)
            refreshShizuku()
        }
    }

    override fun onStart() {
        super.onStart()
        observing = true
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        Shizuku.addBinderReceivedListener(received)
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addRequestPermissionResultListener(permission)
        render()
    }

    override fun onResume() {
        super.onResume()
        refreshShizuku()
        refreshNotifUi()
    }

    override fun onStop() {
        observing = false
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeBinderDeadListener(dead)
        Shizuku.removeRequestPermissionResultListener(permission)
        checking?.cancel()
        cancelTest()
        super.onStop()
    }

    private fun refreshShizuku() {
        if (!observing) return
        if (ShizukuClipboard.transaction(Build.VERSION.SDK_INT) == null) {
            findViewById<TextView>(R.id.shizuku_status).setText(
                if (Build.VERSION.SDK_INT < 29) R.string.native_clipboard else R.string.unsupported_clipboard
            )
            shizukuAction.visibility = android.view.View.GONE
            return
        }
        checking?.cancel()
        checking = lifecycleScope.launch {
            val state = runInterruptible(Dispatchers.IO) { ShizukuClipboard.status() }
            val via = when (state?.uid) {
                0 -> getString(R.string.via_root)
                2000 -> getString(R.string.via_adb)
                else -> ""
            }
            findViewById<TextView>(R.id.shizuku_status).text = when {
                state == null -> getString(R.string.shizuku_off)
                state.granted -> getString(R.string.shizuku_granted, via)
                else -> getString(R.string.shizuku_needed, via)
            }
            shizukuAction.isEnabled = state?.granted == false
            shizukuAction.setText(if (state?.granted == true) R.string.granted else R.string.authorize)
        }
    }

    private fun requestPermission() {
        shizukuAction.isEnabled = false
        lifecycleScope.launch {
            try {
                val denied = runInterruptible(Dispatchers.IO) {
                    Shizuku.shouldShowRequestPermissionRationale().also {
                        if (!it) Shizuku.requestPermission(REQUEST)
                    }
                }
                if (denied) {
                    toast(R.string.shizuku_denied)
                    refreshShizuku()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                ensureActive()
                toast(R.string.request_failed)
                refreshShizuku()
            }
        }
    }

    private fun hasNotificationAccess() = if (Build.VERSION.SDK_INT >= 27) {
        getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(ComponentName(this, NotificationMirror::class.java))
    } else {
        packageName in NotificationManagerCompat.getEnabledListenerPackages(this)
    }

    private fun refreshNotifUi() {
        val allowed = hasNotificationAccess()
        findViewById<TextView>(R.id.notif_status).setText(when {
            allowed -> R.string.allowed
            prefs.getBoolean("mirror_notifs", false) -> R.string.mirror_needs_access
            else -> R.string.need_access
        })
        findViewById<Button>(R.id.grant_access).setText(if (allowed) R.string.granted else R.string.grant)
    }

    private fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                    putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        ComponentName(this@MainActivity, NotificationMirror::class.java).flattenToString())
                })
                return
            } catch (_: RuntimeException) {
                // Some OEMs only expose the general settings page.
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (_: RuntimeException) {
            toast(R.string.open_settings)
        }
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQUEST = 1
    }
}

// Keep labels and touch targets intact in split-screen and at large font scales.
internal fun adaptControls(root: ScrollView, config: Configuration) {
    if (config.screenWidthDp >= 360 && config.fontScale <= 1.25f) return
    for (id in listOf(R.id.sync_actions, R.id.shizuku_row, R.id.access_row)) {
        val row = root.findViewById<LinearLayout>(id)
        row.orientation = LinearLayout.VERTICAL
        for (index in 0 until row.childCount) {
            row.getChildAt(index).layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
    }
}
