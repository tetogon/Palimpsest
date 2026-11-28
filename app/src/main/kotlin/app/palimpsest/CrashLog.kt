package app.palimpsest

import android.content.Context
import android.os.Build
import java.io.File

/**
 * The last crash, kept so it can be pasted into an issue. One small file in the app's private
 * folder holding the stack trace only: exception types, their messages cut short, and code
 * locations. Nothing from the vaults goes into it: the app's own exceptions never carry entry
 * text, and no device name or time is written. The next crash overwrites it; the settings
 * show it and delete it.
 */
object CrashLog {
    private const val NAME = "crash.txt"
    private const val MAX_CAUSES = 8
    private const val MAX_FRAMES = 60
    private const val MAX_MESSAGE = 200

    fun install(context: Context) {
        val file = file(context)
        val version = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).let { "${it.versionName} (${it.versionCode})" }
        }.getOrDefault("?")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching { file.writeText(report(version, thread, e)) }
            previous?.uncaughtException(thread, e)
        }
    }

    fun read(context: Context): String? = runCatching { file(context).takeIf { it.exists() }?.readText() }.getOrNull()

    fun delete(context: Context) {
        file(context).delete()
    }

    private fun file(context: Context) = File(context.filesDir, NAME)

    private fun report(version: String, thread: Thread, e: Throwable) = buildString {
        appendLine("Palimpsest $version")
        appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.SUPPORTED_ABIS.firstOrNull()}")
        appendLine("Thread: ${thread.name}")
        var t: Throwable? = e
        var n = 0
        while (t != null && n < MAX_CAUSES) {
            if (n > 0) append("Caused by: ")
            append(t.javaClass.name)
            t.message?.let { append(": ").append(it.take(MAX_MESSAGE)) }
            appendLine()
            t.stackTrace.take(MAX_FRAMES).forEach { appendLine("    at $it") }
            if (t.stackTrace.size > MAX_FRAMES) appendLine("    … ${t.stackTrace.size - MAX_FRAMES} more")
            t = t.cause?.takeIf { it !== t }
            n++
        }
    }
}
