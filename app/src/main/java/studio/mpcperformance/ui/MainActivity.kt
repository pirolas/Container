package studio.mpcperformance.ui

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import studio.mpcperformance.StudioApp
import studio.mpcperformance.engine.StudioEngine

class MainActivity : ComponentActivity() {
    private val engine: StudioEngine get() = (application as StudioApp).engine
    private var onPermission: ((Boolean) -> Unit)? = null
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        onPermission?.invoke(res.values.all { it }); onPermission = null
        engine.onUiVisible(true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val wanted = buildList {
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) permLauncher.launch(wanted.toTypedArray())
        updateRotation()
        handleTestIntent(intent)
        setContent {
            StudioTheme {
                StudioScreen(
                    engine = engine,
                    requestMic = { cb -> requestMic(cb) },
                    share = { uri -> shareVideo(uri) },
                    shareText = { t -> shareText(t) },
                    lockOrientation = { lock -> requestedOrientation = if (lock) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_FULL_USER },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleTestIntent(intent)
    }

    /**
     * DEBUG BUILDS ONLY: lets automated smoke tests drive the app through adb, e.g.
     * adb shell am start -n studio.mpcperformance.debug/studio.mpcperformance.ui.MainActivity \
     *   --es host 10.0.2.2 --ei port 7447 --es password test1234 --es layout MPC_ONLY --ei recordSec 10
     */
    private fun handleTestIntent(i: Intent?) {
        if (!studio.mpcperformance.BuildConfig.DEBUG || i == null) return
        val host = i.getStringExtra("host") ?: return
        i.getStringExtra("layout")?.let { name ->
            runCatching { studio.mpcperformance.core.layout.LayoutPreset.valueOf(name) }.getOrNull()?.let { p ->
                engine.updateSettings { it.copy(composition = it.composition.copy(preset = p)) }
            }
        }
        if (i.hasExtra("fps")) engine.updateSettings { it.copy(fps = i.getIntExtra("fps", 30)) }
        engine.updateSettings { it.copy(separateScreen = i.getBooleanExtra("separateScreen", it.separateScreen), saveWav = true) }
        engine.connect(host, i.getIntExtra("port", 7447), i.getStringExtra("password") ?: "")
        val sec = i.getIntExtra("recordSec", 0)
        if (sec > 0) {
            val h = android.os.Handler(mainLooper)
            h.postDelayed({ engine.toggleRecording() }, i.getIntExtra("startDelaySec", 6) * 1000L)
            // stop [sec] seconds after the session has really started
            val waitStart = object : Runnable {
                override fun run() {
                    if (engine.isRecording) h.postDelayed({ engine.toggleRecording() }, sec * 1000L) else h.postDelayed(this, 500)
                }
            }
            h.postDelayed(waitStart, i.getIntExtra("startDelaySec", 6) * 1000L + 500)
        }
    }

    private fun requestMic(cb: (Boolean) -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { cb(true); return }
        onPermission = cb
        permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
    }

    private fun shareVideo(uri: Uri) {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(i, "Condividi il video"))
    }

    private fun shareText(t: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, t) }, "Condividi rapporto"))
    }

    @Suppress("DEPRECATION")
    private fun updateRotation() {
        val rot = (if (Build.VERSION.SDK_INT >= 30) display?.rotation else windowManager.defaultDisplay.rotation) ?: 0
        engine.setDisplayRotation(rot)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateRotation()
    }

    override fun onStart() { super.onStart(); engine.onUiVisible(true) }
    override fun onStop() { super.onStop(); engine.onUiVisible(false) }
}
