package app.palimpsest

import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.palimpsest.ui.AppRoot
import app.palimpsest.ui.PalimpsestTheme
import app.palimpsest.ui.isDark
import kotlin.math.sqrt

class MainActivity : ComponentActivity(), SensorEventListener {
    private val app get() = application as PalimpsestApp

    /** Any touch counts as activity for the idle lock; typing is reported by the editor. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        app.repository.touch()
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val settings = app.settings
        // No screenshots or screen recording unless allowed in the settings; never a preview
        // in the recents switcher.
        applyScreenshots(settings.values.value.allowScreenshots)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        setContent {
            val values by settings.values.collectAsStateWithLifecycle()
            val theme by app.themes.state.collectAsStateWithLifecycle()
            SideEffect {
                applyScreenshots(values.allowScreenshots)
                listenForShakes(values.shakeLock)
            }
            val dark = values.theme.isDark()
            PalimpsestTheme(dark, theme.css, theme.fonts) {
                // The bars' icons go by the background, which the theme may turn dark or light.
                val scheme = MaterialTheme.colorScheme
                val night = scheme.background.luminance() < scheme.onBackground.luminance()
                LaunchedEffect(night) {
                    enableEdgeToEdge(
                        SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { night },
                        SystemBarStyle.auto(Color.argb(0xe6, 0xFF, 0xFF, 0xFF), Color.argb(0x80, 0x1b, 0x1b, 0x1b)) { night },
                    )
                }
                AppRoot()
            }
        }
    }

    private fun applyScreenshots(allowed: Boolean) {
        if (allowed) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    // ---- Instant lock -------------------------------------------------------------------------

    private val unlocked get() = app.repository.session.value != null

    /** Volume down twice within [DOUBLE_PRESS_MS]: the second press locks and changes nothing. */
    private var lastVolumeDown = 0L

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && app.settings.values.value.volumeLock && unlocked) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastVolumeDown < DOUBLE_PRESS_MS) {
                    lastVolumeDown = 0L
                    app.lockNow()
                    return true
                }
                lastVolumeDown = now
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private var resumed = false
    private var shakeWanted = false
    private var listening = false
    /** Times of the last strong jolts: two within [SHAKE_WINDOW_MS] make a shake. */
    private var lastJolt = 0L

    override fun onResume() {
        super.onResume()
        resumed = true
        listenForShakes(shakeWanted)
    }

    override fun onPause() {
        resumed = false
        listenForShakes(shakeWanted)
        super.onPause()
    }

    /** The accelerometer is read only while the app is in front and the setting is on. */
    private fun listenForShakes(wanted: Boolean) {
        shakeWanted = wanted
        val sensors = getSystemService(SensorManager::class.java) ?: return
        val on = wanted && resumed
        if (on == listening) return
        if (on) {
            val accel = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            listening = sensors.registerListener(this, accel, SensorManager.SENSOR_DELAY_UI)
        } else {
            sensors.unregisterListener(this)
            listening = false
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val (x, y, z) = Triple(event.values[0], event.values[1], event.values[2])
        val g = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
        if (g < SHAKE_G) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastJolt in JOLT_GAP_MS..SHAKE_WINDOW_MS && unlocked) {
            lastJolt = 0L
            app.lockNow()
        } else if (now - lastJolt > JOLT_GAP_MS) {
            lastJolt = now
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private companion object {
        const val DOUBLE_PRESS_MS = 500L
        /** Well above walking or a phone put down hard (about 1.5 g), below a deliberate shake. */
        const val SHAKE_G = 2.6f
        /** Jolts closer than this are one movement. */
        const val JOLT_GAP_MS = 120L
        const val SHAKE_WINDOW_MS = 700L
    }
}
