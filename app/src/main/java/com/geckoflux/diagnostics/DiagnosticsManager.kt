package com.geckoflux.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.geckoflux.BuildConfig
import java.io.File
import java.io.Reader
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

/**
 * On-device diagnostics and crash/ANR logger so background kills, ANRs,
 * uncaught exceptions, and native Gecko crashes can be inspected and shared
 * directly from the phone without ADB.
 */
object DiagnosticsManager {

    private const val TAG = "DiagnosticsManager"
    private const val DIR_NAME = "diagnostics"
    private const val EVENTS_LOG_FILE = "events.log"
    private const val GECKO_CRASH_LOG_FILE = "gecko-crashes.log"
    private const val PENDING_NOTICE_FILE = "pending-notice.txt"
    private const val MAX_LOG_BYTES = 200 * 1024L
    private const val MAX_TRACE_CHARS = 4000

    private const val PREFS_NAME = "geckoflux_diagnostics_prefs"
    private const val KEY_LAST_EXIT_TS = "last_exit_ts"

    private val timestampFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fileLock = Any()

    @Volatile
    private var initialized = false
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var pendingNoticeListener: ((String) -> Unit)? = null
    private var previousUncaughtHandler: Thread.UncaughtExceptionHandler? = null

    fun install(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            initialized = true

            installUncaughtExceptionHandler(ctx)
            log(TAG, "Diagnostics installed (v${BuildConfig.VERSION_NAME}, flavor=${BuildConfig.FLAVOR}, sdk=${Build.VERSION.SDK_INT})")

            executor.execute {
                captureHistoricalExitReasons(ctx)
            }
        }
    }

    fun setPendingNoticeListener(listener: ((String) -> Unit)?) {
        pendingNoticeListener = listener
    }

    private fun installUncaughtExceptionHandler(ctx: Context) {
        val existing = Thread.getDefaultUncaughtExceptionHandler()
        previousUncaughtHandler = existing
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val trace = Log.getStackTraceString(throwable)
                val line = formatLogLine("UNCAUGHT", "Thread=${thread.name}: ${throwable.javaClass.simpleName}: ${throwable.message}\n$trace")
                val dir = getDiagnosticsDir(ctx)
                appendToFileSync(File(dir, EVENTS_LOG_FILE), line)
                writePendingNoticeSync(
                    dir,
                    "Uncaught exception: ${throwable.javaClass.simpleName}: ${throwable.message ?: "unknown"}",
                    overwrite = true
                )
            } catch (_: Throwable) {
            } finally {
                previousUncaughtHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    fun log(tag: String, message: String) {
        val ctx = appContext ?: return
        val formatted = formatLogLine(tag, message)
        executor.execute {
            appendToFileSync(File(getDiagnosticsDir(ctx), EVENTS_LOG_FILE), formatted)
        }
    }

    /**
     * Appends a native Gecko crash entry from the isolated :crashhandler process
     * into a dedicated file and marks a file-based pending notice (safe across processes).
     */
    fun recordGeckoCrashSync(context: Context, summary: String, details: String) {
        val dir = getDiagnosticsDir(context.applicationContext)
        val line = formatLogLine("GECKO_CRASH", "$summary\n$details")
        appendToFileSync(File(dir, GECKO_CRASH_LOG_FILE), line)
        writePendingNoticeSync(dir, summary, overwrite = true)
    }

    fun consumePendingNotice(context: Context): String? {
        return consumePendingNoticeFromDir(getDiagnosticsDir(context.applicationContext))
    }

    internal fun consumePendingNoticeFromDir(dir: File): String? {
        synchronized(fileLock) {
            val file = File(dir, PENDING_NOTICE_FILE)
            if (!file.exists()) return null
            return try {
                val text = file.readText().trim().ifEmpty { null }
                file.delete()
                text
            } catch (_: Exception) {
                null
            }
        }
    }

    internal fun writePendingNoticeSync(dir: File, summary: String, overwrite: Boolean) {
        synchronized(fileLock) {
            try {
                val file = File(dir, PENDING_NOTICE_FILE)
                if (!overwrite && file.exists() && file.length() > 0) return
                file.writeText(summary)
            } catch (e: Exception) {
                Log.w(TAG, "Failed writing pending notice file", e)
            }
        }
    }

    fun clearLogs(context: Context) {
        val dir = getDiagnosticsDir(context.applicationContext)
        synchronized(fileLock) {
            File(dir, EVENTS_LOG_FILE).delete()
            File(dir, GECKO_CRASH_LOG_FILE).delete()
            File(dir, PENDING_NOTICE_FILE).delete()
        }
    }

    fun buildReport(context: Context): String {
        val ctx = context.applicationContext
        val dir = getDiagnosticsDir(ctx)
        val sb = StringBuilder()
        sb.appendLine("=== GeckoFlux Diagnostics Report ===")
        sb.appendLine("App: ${BuildConfig.APPLICATION_ID} (${BuildConfig.FLAVOR}) v${BuildConfig.VERSION_NAME}")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        sb.appendLine("Generated: ${formatTimestamp(System.currentTimeMillis())}")
        sb.appendLine()

        val crashLog = synchronized(fileLock) {
            readTail(File(dir, GECKO_CRASH_LOG_FILE), 64 * 1024)
        }
        if (crashLog.isNotBlank()) {
            sb.appendLine("--- Native Gecko Crashes ---")
            sb.appendLine(crashLog.trimEnd())
            sb.appendLine()
        }

        val eventsLog = synchronized(fileLock) {
            readTail(File(dir, EVENTS_LOG_FILE), 128 * 1024)
        }
        sb.appendLine("--- App & Service Events / Exit Reasons ---")
        sb.appendLine(if (eventsLog.isNotBlank()) eventsLog.trimEnd() else "(no events recorded yet)")
        return sb.toString()
    }

    private fun captureHistoricalExitReasons(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val exits = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 10)
            if (exits.isEmpty()) return

            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastSeenTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
            var newestTs = lastSeenTs
            var latestNoticeSummary: String? = null
            val dir = getDiagnosticsDir(ctx)

            val newExits = exits.filter { it.timestamp > lastSeenTs }.sortedBy { it.timestamp }
            for (info in newExits) {
                if (info.timestamp > newestTs) {
                    newestTs = info.timestamp
                }
                val reasonName = exitReasonName(info.reason)
                val pssMb = info.pss / 1024L
                val rssMb = info.rss / 1024L
                val traceSnippet = readExitTraceSnippet(info)
                val details = buildString {
                    append("Exit[${formatTimestamp(info.timestamp)}] proc=${info.processName} ")
                    append("reason=$reasonName(${info.reason}) status=${info.status} ")
                    append("importance=${info.importance} pss=${pssMb}MB rss=${rssMb}MB")
                    if (!info.description.isNullOrBlank()) {
                        append(" desc=${info.description}")
                    }
                    if (!traceSnippet.isNullOrBlank()) {
                        append("\nTrace:\n$traceSnippet")
                    }
                }
                appendToFileSync(File(dir, EVENTS_LOG_FILE), formatLogLine("EXIT_INFO", details))

                if (isNoticeWorthyExit(info.processName, ctx.packageName, info.reason)) {
                    latestNoticeSummary = "Process ${info.processName} exited with $reasonName" +
                        (info.description?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")
                }
            }

            if (newestTs > lastSeenTs) {
                prefs.edit().putLong(KEY_LAST_EXIT_TS, newestTs).apply()
            }

            if (latestNoticeSummary != null) {
                writePendingNoticeSync(dir, latestNoticeSummary, overwrite = false)
                mainHandler.post {
                    val listener = pendingNoticeListener ?: return@post
                    val notice = consumePendingNotice(ctx) ?: return@post
                    listener.invoke(notice)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read historical process exit reasons", e)
        }
    }

    internal fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        else -> "UNKNOWN_$reason"
    }

    internal fun isAbnormalExitReason(reason: Int): Boolean = when (reason) {
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
        ApplicationExitInfo.REASON_FREEZER,
        ApplicationExitInfo.REASON_SIGNALED -> true
        else -> false
    }

    /**
     * Only alert the user in-app for abnormal main-process exits or genuine crashes/ANRs,
     * avoiding false-positive modals when Android routinely trims or freezes Gecko child processes.
     */
    internal fun isNoticeWorthyExit(processName: String, packageName: String, reason: Int): Boolean {
        if (reason == ApplicationExitInfo.REASON_CRASH ||
            reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            reason == ApplicationExitInfo.REASON_ANR
        ) {
            return true
        }
        return processName == packageName && isAbnormalExitReason(reason)
    }

    internal fun readBoundedChars(reader: Reader, maxChars: Int): String {
        val buf = CharArray(1024)
        val sb = StringBuilder()
        var remaining = maxChars
        var truncated = false
        while (remaining > 0) {
            val toRead = minOf(buf.size, remaining)
            val read = reader.read(buf, 0, toRead)
            if (read == -1) break
            sb.append(buf, 0, read)
            remaining -= read
            if (remaining == 0 && reader.read() != -1) {
                truncated = true
            }
        }
        if (truncated) {
            sb.append("\n...(truncated)")
        }
        return sb.toString()
    }

    private fun readExitTraceSnippet(info: ApplicationExitInfo): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            info.traceInputStream?.use { stream ->
                stream.bufferedReader().use { reader ->
                    readBoundedChars(reader, MAX_TRACE_CHARS)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getDiagnosticsDir(ctx: Context): File {
        return File(ctx.filesDir, DIR_NAME).apply {
            if (!exists()) mkdirs()
        }
    }

    internal fun appendToFileSync(file: File, text: String, maxBytes: Long = MAX_LOG_BYTES) {
        synchronized(fileLock) {
            try {
                if (file.exists() && file.length() > maxBytes) {
                    val tail = readTail(file, maxBytes / 2)
                    file.writeText("--- rotated ---\n$tail")
                }
                file.appendText(text + "\n")
            } catch (e: Exception) {
                Log.w(TAG, "Failed writing diagnostics log", e)
            }
        }
    }

    internal fun readTail(file: File, maxBytes: Long): String {
        if (!file.exists()) return ""
        return try {
            val len = file.length()
            if (len <= maxBytes) {
                file.readText()
            } else {
                file.inputStream().use { fis ->
                    fis.channel.position(len - maxBytes)
                    val raw = fis.bufferedReader().readText()
                    val firstNewline = raw.indexOf('\n')
                    val cleanTail = if (firstNewline >= 0) raw.substring(firstNewline + 1) else raw
                    "...\n$cleanTail"
                }
            }
        } catch (e: Exception) {
            "Error reading ${file.name}: ${e.message}"
        }
    }

    private fun formatLogLine(tag: String, message: String): String {
        return "[${formatTimestamp(System.currentTimeMillis())}] [$tag] $message"
    }

    private fun formatTimestamp(ms: Long): String {
        return timestampFormatter.format(
            Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
        )
    }
}
