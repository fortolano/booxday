package com.boox.day.diagnostics

import android.content.Context
import android.os.Build
import android.os.Process
import com.boox.day.diagnostics.Log
import com.boox.day.BuildConfig
import com.boox.day.compat.OnyxCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/** A crash saved on this tablet by [CrashReporter], shown once at the next start ([CrashReportGate]). */
data class CrashReport(
    /** The whole report, as it is copied or sent. */
    val text: String,
    /** When the app stopped (epoch ms). */
    val crashedAtMs: Long,
)

/**
 * Keeps a report of a crash for the next start (Oct 2026, idea from CrossInk's crash screen).
 * Before this, a crash left nothing behind: StartupDiagnostics only knows the startup steps it
 * guards, and only until the process dies.
 *
 * Installed first thing in BooxDayApp.onCreate. On an uncaught exception it writes the report
 * (version, device, exception, stack, the app's own last log lines) to filesDir/crash, then hands
 * the exception to the handler that was there before (Android's "app stopped" and process exit).
 * It never throws and gives the log reader at most [LOG_TIMEOUT_MS].
 */
object CrashReporter {
    private const val TAG = "CrashReporter"
    private const val DIR = "crash"
    private const val FILE = "last-crash.txt"
    private const val LOG_LINES = 150
    private const val LOG_TIMEOUT_MS = 1_500L

    private val handling = AtomicBoolean(false)

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Only the first crash of the process is written (a second one may come from this handler)
            if (handling.compareAndSet(false, true)) {
                try {
                    save(app, buildReport(thread.name, error, recentLogLines(), System.currentTimeMillis()))
                } catch (_: Throwable) {
                }
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }

    /** The crash saved before this start, or null. */
    fun pending(context: Context): CrashReport? {
        val file = reportFile(context)
        if (!file.isFile) return null
        return try {
            // This can be a report saved before an upgrade, with old log and error text.
            CrashReport(text = redactIdentifiers(file.readText()), crashedAtMs = file.lastModified())
        } catch (e: Exception) {
            Log.w(TAG, "Can't read the saved crash report: ${e.javaClass.simpleName}")
            null
        }
    }

    fun clear(context: Context) {
        reportFile(context).delete()
    }

    /**
     * The report text. Plain words first, details after, like StartupFailureReport. Firmware and pen
     * backend sit near the top (Oct 2026), where the shortened GitHub issue keeps them: untested pens
     * (EMR, unknown active pens) are what reports are most needed for. A support link can be
     * public. Keep exception types, call sites and log tags without free-form user content.
     */
    internal fun buildReport(
        threadName: String,
        error: Throwable,
        logLines: List<String>,
        nowMs: Long,
        penBackend: String = OnyxCompat.penBackend
    ): String = redactIdentifiers(
        buildString {
            appendLine("BooxDay stopped unexpectedly.")
            appendLine()
            appendLine("Exception: ${error.javaClass.name}")
            appendLine("Thread: ${if (threadName == "main") "main" else "background"}")
            appendLine("App Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})")
            appendLine("Android: ${Build.VERSION.RELEASE ?: "unknown"} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER ?: "unknown"} ${Build.MODEL ?: "unknown"}")
            appendLine("Firmware: ${Build.DISPLAY ?: "unknown"}")
            appendLine("Pen: $penBackend")
            appendLine("Time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(nowMs))}")
            appendLine()
            appendLine("Stack trace:")
            appendLine(stackTraceOf(error).trimEnd())
            if (logLines.isNotEmpty()) {
                appendLine()
                appendLine("Recent app log (${logLines.size} lines):")
                logLines.mapNotNull { LOG_HEADER.find(it)?.value }.forEach { appendLine(it) }
            }
        }
    )

    // logcat -v threadtime. A message, even from a third-party SDK, can contain a full URI,
    // an encoded query or an email. Share only the timestamp, severity and component.
    private val LOG_HEADER = Regex("""^\d\d-\d\d \d\d:\d\d:\d\d\.\d+\s+(?:\d+\s+\d+\s+)?[VDIWEAF]\s+[\w.-]+(?=\s*:)""")

    // Existing reports and startup warnings can still carry the old partial email mask.
    private val EMAIL = Regex("""[^\s<>@]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+""")
    private val ADDRESS = Regex("""(?i)(?:[a-z][a-z0-9+.-]*:/+|[a-z]:\\|/\S+/|[?&][\w.-]+=|\S*%[0-9a-f]{2})[^\r\n]*""")

    internal fun redactIdentifiers(text: String): String =
        EMAIL.replace(ADDRESS.replace(text, "[address]"), "[email]")

    private fun save(context: Context, text: String) {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val tmp = File(dir, "$FILE.tmp")
        tmp.writeText(text)
        val target = File(dir, FILE)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    private fun reportFile(context: Context) = File(File(context.filesDir, DIR), FILE)

    private fun stackTraceOf(error: Throwable): String = buildString {
        // printStackTrace also writes every cause's raw message. Bound pathological chains.
        var current: Throwable? = error
        repeat(16) {
            val cause = current ?: return@buildString
            if (it > 0) append("Caused by: ")
            appendLine(cause.javaClass.name)
            cause.stackTrace.forEach { frame -> appendLine("    at $frame") }
            current = cause.cause
        }
    }

    /**
     * This process's last log lines. The app can read its own log without READ_LOGS. Runs on a
     * helper thread so a slow logcat can't hold the crash up; whatever it read by then is kept.
     */
    private fun recentLogLines(): List<String> {
        val lines = mutableListOf<String>()
        var logcat: java.lang.Process? = null
        val reader = Thread {
            try {
                logcat = ProcessBuilder(
                    "logcat", "-d", "-v", "threadtime", "-t", LOG_LINES.toString(), "--pid=${Process.myPid()}"
                ).redirectErrorStream(true).start()
                logcat?.inputStream?.bufferedReader()?.useLines { seq ->
                    seq.forEach { line -> synchronized(lines) { lines += line } }
                }
            } catch (_: Throwable) {
            }
        }
        return try {
            reader.isDaemon = true
            reader.start()
            reader.join(LOG_TIMEOUT_MS)
            logcat?.destroy()
            synchronized(lines) { lines.takeLast(LOG_LINES).toList() }
        } catch (_: Throwable) {
            emptyList()
        }
    }
}
