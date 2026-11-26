package com.geckoflux.diagnostics

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import org.mozilla.geckoview.GeckoRuntime
import java.io.File

/**
 * Isolated crash handler service invoked by GeckoView when any Gecko process
 * (parent, content tab, GPU, media, or utility) crashes natively.
 */
class GeckoCrashHandlerService : Service() {

    companion object {
        private const val TAG = "GeckoCrashHandler"
        private const val MAX_EXTRAS_CHARS = 3000
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == GeckoRuntime.ACTION_CRASHED) {
            val processType = intent.getStringExtra(GeckoRuntime.EXTRA_CRASH_PROCESS_TYPE) ?: "unknown"
            val visibility = intent.getStringExtra(GeckoRuntime.EXTRA_CRASH_PROCESS_VISIBILITY) ?: "unknown"
            val remoteType = intent.getStringExtra(GeckoRuntime.EXTRA_CRASH_REMOTE_TYPE) ?: "none"
            val extrasPath = intent.getStringExtra(GeckoRuntime.EXTRA_EXTRAS_PATH)
            val minidumpPath = intent.getStringExtra(GeckoRuntime.EXTRA_MINIDUMP_PATH)

            val extrasSnippet = extrasPath?.let { path ->
                try {
                    File(path).bufferedReader().use { reader ->
                        DiagnosticsManager.readBoundedChars(reader, MAX_EXTRAS_CHARS)
                    }
                } catch (e: Exception) {
                    "Could not read extras ($path): ${e.message}"
                }
            } ?: "(no extras)"

            val summary = "Gecko crash: type=$processType visibility=$visibility remote=$remoteType"
            val details = "minidump=$minidumpPath\nextras:\n$extrasSnippet"
            Log.e(TAG, "$summary\n$details")
            DiagnosticsManager.recordGeckoCrashSync(this, summary, details)
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
