package app.palimpsest

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

class PalimpsestApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var repository: VaultRepository
        private set
    lateinit var settings: AppSettings
        private set
    lateinit var clipboard: ClipboardGuard
        private set
    lateinit var biometrics: Biometrics
        private set

    lateinit var themes: Themes
        private set

    private var backgroundLock: Job? = null

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        repository = VaultRepository(File(filesDir, "data.bin"), File(cacheDir, "transfer"))
        settings = AppSettings(this)
        clipboard = ClipboardGuard(this, settings)
        biometrics = Biometrics(this)
        repository.forgetBiometrics = biometrics::forget
        themes = Themes(this, settings) { repository.session.value }
        repository.onLocked = {
            themes.close()
            clipboard.clearOnLock()
        }
        // Create the container (and its initial chaff) on first launch, before any vault exists.
        scope.launch { repository.container }

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "chaff",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ChaffWorker>(1, TimeUnit.DAYS).build(),
        )

        lockWhenLeavingApp()
        lockWhenScreenTurnsOff()
        lockWhenIdle()
    }

    private fun lock() {
        scope.launch { repository.lock() }
    }

    /** A shake or the volume key (see [MainActivity]): lock now, off the main thread. */
    fun lockNow() = lock()

    private fun lockWhenLeavingApp() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                val seconds = settings.values.value.backgroundLockSeconds
                // Apart from the lock timer: a hung cloud provider must not keep the vault open.
                scope.launch { repository.flush() }
                backgroundLock = if (seconds == AppSettings.NEVER) null else scope.launch {
                    delay(seconds * 1000L)
                    repository.lock()
                }
            }

            override fun onStart(owner: LifecycleOwner) {
                backgroundLock?.cancel()
                backgroundLock = null
                repository.touch()
            }
        })
    }

    private fun lockWhenScreenTurnsOff() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (settings.values.value.lockOnScreenOff) lock()
            }
        }
        ContextCompat.registerReceiver(
            this, receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /**
     * Inactivity while the app is on screen. In the background the background setting decides,
     * so "never" there is not undone by this timer; coming back counts as activity.
     */
    private fun lockWhenIdle() {
        scope.launch {
            while (true) {
                delay(5_000)
                val minutes = settings.values.value.idleLockMinutes
                val idle = SystemClock.elapsedRealtime() - repository.lastActivity
                val onScreen = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                if (minutes > 0 && onScreen && repository.session.value != null && idle > minutes * 60_000L) repository.lock()
            }
        }
    }
}
