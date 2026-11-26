package com.geckoflux

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.geckoflux.databinding.ActivityMainBinding
import com.geckoflux.diagnostics.DiagnosticsManager
import com.geckoflux.extensions.UblockManager
import com.geckoflux.features.Feature
import com.geckoflux.features.FeatureManager
import com.geckoflux.media.GeckoMediaSessionManager
import com.geckoflux.navigation.AppType
import com.geckoflux.navigation.NavigationRouter
import com.geckoflux.navigation.RouteAction
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Common base activity hosting a GeckoSession on the shared GeckoRuntime.
 */
abstract class BaseGeckoActivity : AppCompatActivity() {

    abstract val appType: AppType
    abstract val defaultTargetUrl: String
    open val enableSwipeDownExitFullscreen: Boolean = false

    companion object {
        private const val KEY_SESSION_STATE_FILE = "gecko_session_state_file"
        private const val ACTION_SHOW_DIAGNOSTICS = "com.geckoflux.action.SHOW_DIAGNOSTICS"
        private const val SHORTCUT_ID_DIAGNOSTICS = "diagnostics_log"
        private val stateIoExecutor = Executors.newSingleThreadExecutor()
    }

    protected lateinit var binding: ActivityMainBinding
    protected var geckoSession: GeckoSession? = null
    private var currentSessionState: GeckoSession.SessionState? = null
    private var pendingSavedStateFile: String? = null
    private var isSessionStateDirty: Boolean = false
    private var hasExplicitNavigation: Boolean = false
    private var canGoBack: Boolean = false
    private var pageLoaded: Boolean = false
    private var isFullScreen: Boolean = false
    private var isActivityStarted: Boolean = false
    private var pendingReloadOnResume: Boolean = false
    private var lastInsets: Insets = Insets.NONE
    private var isImeVisible: Boolean = false

    private var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null
    private val activePromptDialogs = mutableSetOf<androidx.appcompat.app.AlertDialog>()
    private val pendingDialogResults = mutableListOf<Pair<GeckoResult<GeckoSession.PromptDelegate.PromptResponse>, GeckoSession.PromptDelegate.PromptResponse>>()
    private var diagnosticsDialog: androidx.appcompat.app.AlertDialog? = null

    private val filePickerLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val prompt = pendingFilePrompt
        val geckoResult = pendingFileResult
        pendingFilePrompt = null
        pendingFileResult = null

        if (prompt != null && geckoResult != null) {
            try {
                val data = result.data
                if (result.resultCode == RESULT_OK && data != null) {
                    val clipData = data.clipData
                    if (clipData != null && clipData.itemCount > 0) {
                        val uris = Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
                        geckoResult.complete(prompt.confirm(this, uris))
                    } else if (data.data != null) {
                        geckoResult.complete(prompt.confirm(this, data.data!!))
                    } else {
                        geckoResult.complete(prompt.dismiss())
                    }
                } else {
                    geckoResult.complete(prompt.dismiss())
                }
            } catch (e: Exception) {
                Log.w("BaseGeckoActivity", "Failed to confirm file picker result", e)
                geckoResult.complete(prompt.dismiss())
            }
        }
    }

    private val ublockListener = object : UblockManager.InstallListener {
        override fun onDownloadStarted() {
            if (pageLoaded) return
            binding.setupOverlay.visibility = View.VISIBLE
            binding.setupProgressBar.visibility = View.VISIBLE
            binding.setupProgressBar.isIndeterminate = false
            binding.setupProgressBar.progress = 0
            binding.setupStatusText.setText(R.string.setup_ublock_downloading)
            binding.setupProgressDetail.visibility = View.VISIBLE
            binding.setupProgressDetail.text = getString(R.string.zero_percent)
        }

        override fun onDownloadProgress(percent: Int, bytesRead: Long, totalBytes: Long) {
            if (pageLoaded) return
            binding.setupOverlay.visibility = View.VISIBLE
            if (percent >= 0) {
                binding.setupProgressBar.isIndeterminate = false
                binding.setupProgressBar.progress = percent
                val mbRead = bytesRead / (1024.0 * 1024.0)
                val mbTotal = totalBytes / (1024.0 * 1024.0)
                binding.setupProgressDetail.text = String.format(
                    Locale.US,
                    "%.1f MB / %.1f MB (%d%%)",
                    mbRead,
                    mbTotal,
                    percent
                )
            } else {
                binding.setupProgressBar.isIndeterminate = true
                val mbRead = bytesRead / (1024.0 * 1024.0)
                binding.setupProgressDetail.text = String.format(
                    Locale.US,
                    "%.1f MB",
                    mbRead
                )
            }
        }

        override fun onInstalling() {
            if (pageLoaded) return
            binding.setupStatusText.setText(R.string.setup_ublock_installing)
            binding.setupProgressBar.isIndeterminate = true
            binding.setupProgressDetail.visibility = View.GONE
        }

        override fun onReady() {
            binding.setupOverlay.visibility = View.GONE
            loadTargetUrl()
        }

        override fun onError(error: Throwable) {
            // Non-blocking offline fallback: dismiss overlay, proceed to load target URL and retry silently later
            binding.setupOverlay.visibility = View.GONE
            loadTargetUrl()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticsManager.install(this)
        DiagnosticsManager.log("BaseGeckoActivity", "onCreate (${appType.name})")

        // Enable edge-to-edge drawing and notch cutout support
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWindowInsets()
        setupBackNavigation()
        setupOverlayActions()
        registerDiagnosticsShortcut()
        initGeckoView(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        startAppFlow()

        if (intent?.action == ACTION_SHOW_DIAGNOSTICS) {
            intent.action = null
            showDiagnosticsDialog()
        }
    }

    private fun sessionStateFileName(): String =
        "gecko_session_state_${appType.name.lowercase(Locale.US)}.json"

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val state = currentSessionState
        if (state != null) {
            // Persist large GeckoSession.SessionState (often >1-4 MB on SPAs) to noBackupFilesDir
            // instead of Binder outState Bundle to prevent TransactionTooLargeException on onStop().
            val fileName = sessionStateFileName()
            outState.putString(KEY_SESSION_STATE_FILE, fileName)
            if (isSessionStateDirty) {
                isSessionStateDirty = false
                persistSessionStateAsync(fileName, state)
            }
        } else if (pendingSavedStateFile != null) {
            outState.putString(KEY_SESSION_STATE_FILE, pendingSavedStateFile)
        }
    }

    private fun persistSessionStateAsync(fileName: String, state: GeckoSession.SessionState) {
        val serialized = try {
            state.toString()
        } catch (e: Exception) {
            Log.w("BaseGeckoActivity", "Failed to serialize GeckoSession state", e)
            return
        }
        val stateDir = applicationContext.noBackupFilesDir
        stateIoExecutor.execute {
            try {
                val target = File(stateDir, fileName)
                val tmp = File(stateDir, "$fileName.tmp")
                tmp.writeText(serialized)
                if (!tmp.renameTo(target)) {
                    target.writeText(serialized)
                    tmp.delete()
                }
            } catch (e: Exception) {
                Log.w("BaseGeckoActivity", "Failed to persist GeckoSession state", e)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        DiagnosticsManager.log("BaseGeckoActivity", "onStart (${appType.name})")
        DiagnosticsManager.setPendingNoticeListener { notice ->
            if (isActivityStarted) {
                showPendingNoticeDialog(notice)
            }
        }
        GeckoRuntimeManager.registerListener(ublockListener)
        if (pendingReloadOnResume) {
            pendingReloadOnResume = false
            geckoSession?.reload()
        }
        checkPendingDiagnosticsNotice()
    }

    override fun onStop() {
        isActivityStarted = false
        DiagnosticsManager.setPendingNoticeListener(null)
        DiagnosticsManager.log("BaseGeckoActivity", "onStop (${appType.name})")
        GeckoRuntimeManager.unregisterListener(ublockListener)
        super.onStop()
        if (isFullScreen) {
            geckoSession?.exitFullScreen()
        }
    }

    override fun onDestroy() {
        DiagnosticsManager.log("BaseGeckoActivity", "onDestroy (${appType.name})")
        if (isFinishing) {
            val stateDir = applicationContext.noBackupFilesDir
            val fileName = sessionStateFileName()
            stateIoExecutor.execute {
                try {
                    File(stateDir, fileName).delete()
                    File(stateDir, "$fileName.tmp").delete()
                } catch (_: Exception) {}
            }
        }
        try {
            if (diagnosticsDialog?.isShowing == true) diagnosticsDialog?.dismiss()
        } catch (_: Exception) {}
        diagnosticsDialog = null
        pendingFileResult?.complete(pendingFilePrompt?.dismiss())
        pendingFileResult = null
        pendingFilePrompt = null
        activePromptDialogs.toList().forEach { dialog ->
            try {
                if (dialog.isShowing) dialog.dismiss()
            } catch (_: Exception) {}
        }
        activePromptDialogs.clear()
        pendingDialogResults.toList().forEach { (result, dismissResponse) ->
            result.complete(dismissResponse)
        }
        pendingDialogResults.clear()
        geckoSession?.let {
            GeckoMediaSessionManager.detachFromSession(it)
            it.close()
        }
        super.onDestroy()
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime()) || imeInsets.bottom > 0

            lastInsets = insets
            isImeVisible = imeVisible
            updateLayoutInsets()
            windowInsets
        }
    }

    private fun updateLayoutInsets() {
        if (isFullScreen) {
            binding.geckoContainer.setPadding(0, 0, 0, 0)
        } else {
            // When IME (virtual keyboard) is visible, adjustResize handles the layout
            // so we don't add navigation bar padding to avoid double padding above the keyboard.
            // When IME is not visible, apply navigation bar bottom padding so 3-button navigation
            // or gesture bar doesn't overlap the web content (e.g. YouTube / YouTube Music bottom bars).
            val bottomPadding = if (isImeVisible) 0 else lastInsets.bottom
            binding.geckoContainer.setPadding(
                lastInsets.left,
                lastInsets.top,
                lastInsets.right,
                bottomPadding
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_SHOW_DIAGNOSTICS) {
            intent.action = null
            showDiagnosticsDialog()
            return
        }
        intent.dataString?.let { uri ->
            hasExplicitNavigation = true
            loadUriWithPreferences(uri)
        }
    }

    private fun setupOverlayActions() {
        val appName = getString(R.string.app_name)
        binding.setupTitleText.text = getString(R.string.setup_title, appName)
    }

    private fun initGeckoView(savedInstanceState: Bundle?) {
        val runtime = GeckoRuntimeManager.getRuntime(this)

        val sessionSettings = GeckoSessionSettings.Builder()
            .userAgentMode(FeatureManager.getUserAgentMode())
            .usePrivateMode(false)
            .suspendMediaWhenInactive(false)
            .build()
        val session = GeckoSession(sessionSettings)
        geckoSession = session

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                binding.loadingProgress.visibility = View.VISIBLE
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                binding.loadingProgress.visibility = View.GONE
            }

            override fun onSessionStateChange(
                session: GeckoSession,
                sessionState: GeckoSession.SessionState
            ) {
                currentSessionState = sessionState
                isSessionStateDirty = true
            }
        }

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                this@BaseGeckoActivity.canGoBack = canGoBack
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny>? {
                val action = NavigationRouter.resolve(appType, request.uri)
                return when (action) {
                    RouteAction.LOAD_IN_SESSION -> {
                        GeckoResult.fromValue(AllowOrDeny.ALLOW)
                    }
                    RouteAction.ROUTE_TO_TUBE -> {
                        navigateToTube(request.uri)
                        GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    RouteAction.ROUTE_TO_MUSIC -> {
                        navigateToMusic(request.uri)
                        GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    RouteAction.OPEN_EXTERNAL_BROWSER -> {
                        if (request.target != GeckoSession.NavigationDelegate.TARGET_WINDOW_NONE &&
                            (request.hasUserGesture || request.isDirectNavigation || request.isRedirect)
                        ) {
                            openExternalBrowser(request.uri)
                        }
                        GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                }
            }
        }

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                handleFullScreen(fullScreen)
            }

            override fun onCrash(session: GeckoSession) {
                Log.w("BaseGeckoActivity", "GeckoSession content process crashed (started=$isActivityStarted)")
                DiagnosticsManager.log("BaseGeckoActivity", "GeckoSession onCrash (started=$isActivityStarted)")
                GeckoMediaSessionManager.notifySessionProcessEnded(session)
                if (isActivityStarted) {
                    session.reload()
                } else {
                    pendingReloadOnResume = true
                }
            }

            override fun onKill(session: GeckoSession) {
                Log.w("BaseGeckoActivity", "GeckoSession content process killed (started=$isActivityStarted)")
                DiagnosticsManager.log("BaseGeckoActivity", "GeckoSession onKill (started=$isActivityStarted)")
                GeckoMediaSessionManager.notifySessionProcessEnded(session)
                if (isActivityStarted) {
                    session.reload()
                } else {
                    pendingReloadOnResume = true
                }
            }
        }

        session.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission
            ): GeckoResult<Int>? {
                return if (perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE ||
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE ||
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS
                ) {
                    GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW)
                } else {
                    GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_PROMPT)
                }
            }
        }

        session.promptDelegate = object : GeckoSession.PromptDelegate {
            override fun onAlertPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.AlertPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                val dismissResponse = prompt.dismiss()
                if (isFinishing || isDestroyed) {
                    return GeckoResult.fromValue(dismissResponse)
                }
                val geckoResult = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val builder = androidx.appcompat.app.AlertDialog.Builder(this@BaseGeckoActivity)
                    .setTitle(prompt.title ?: getString(R.string.app_name))
                    .setMessage(prompt.message)
                    .setPositiveButton(android.R.string.ok) { dialog, _ ->
                        dialog.dismiss()
                        geckoResult.complete(dismissResponse)
                    }
                showTrackedPromptDialog(builder, geckoResult, dismissResponse)
                return geckoResult
            }

            override fun onButtonPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.ButtonPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                val dismissResponse = prompt.dismiss()
                if (isFinishing || isDestroyed) {
                    return GeckoResult.fromValue(dismissResponse)
                }
                val geckoResult = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val builder = androidx.appcompat.app.AlertDialog.Builder(this@BaseGeckoActivity)
                    .setTitle(prompt.title ?: getString(R.string.app_name))
                    .setMessage(prompt.message)
                    .setPositiveButton(android.R.string.ok) { dialog, _ ->
                        dialog.dismiss()
                        geckoResult.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE))
                    }
                    .setNegativeButton(android.R.string.cancel) { dialog, _ ->
                        dialog.dismiss()
                        geckoResult.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                    }
                showTrackedPromptDialog(builder, geckoResult, dismissResponse)
                return geckoResult
            }

            override fun onTextPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.TextPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                val dismissResponse = prompt.dismiss()
                if (isFinishing || isDestroyed) {
                    return GeckoResult.fromValue(dismissResponse)
                }
                val geckoResult = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val input = android.widget.EditText(this@BaseGeckoActivity).apply {
                    setText(prompt.defaultValue)
                }
                val container = android.widget.FrameLayout(this@BaseGeckoActivity).apply {
                    val padding = (16 * resources.displayMetrics.density).toInt()
                    setPadding(padding, 0, padding, 0)
                    addView(input)
                }
                val builder = androidx.appcompat.app.AlertDialog.Builder(this@BaseGeckoActivity)
                    .setTitle(prompt.title ?: getString(R.string.app_name))
                    .setMessage(prompt.message)
                    .setView(container)
                    .setPositiveButton(android.R.string.ok) { dialog, _ ->
                        dialog.dismiss()
                        geckoResult.complete(prompt.confirm(input.text.toString()))
                    }
                    .setNegativeButton(android.R.string.cancel) { dialog, _ ->
                        dialog.dismiss()
                        geckoResult.complete(dismissResponse)
                    }
                showTrackedPromptDialog(builder, geckoResult, dismissResponse)
                return geckoResult
            }

            override fun onFilePrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.FilePrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                pendingFileResult?.complete(pendingFilePrompt?.dismiss())
                pendingFilePrompt = prompt
                val geckoResult = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                pendingFileResult = geckoResult

                val mimes = prompt.mimeTypes
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    if (!mimes.isNullOrEmpty()) {
                        type = if (mimes.size == 1) mimes[0] else "*/*"
                        if (mimes.size > 1) {
                            putExtra(Intent.EXTRA_MIME_TYPES, mimes)
                        }
                    } else {
                        type = "*/*"
                    }
                    putExtra(
                        Intent.EXTRA_ALLOW_MULTIPLE,
                        prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE
                    )
                }

                try {
                    filePickerLauncher.launch(Intent.createChooser(intent, "Select File"))
                } catch (e: Exception) {
                    Log.e("BaseGeckoActivity", "Failed to launch file picker", e)
                    pendingFilePrompt = null
                    pendingFileResult = null
                    geckoResult.complete(prompt.dismiss())
                }
                return geckoResult
            }
        }

        session.open(runtime)
        binding.geckoView.setSession(session)
        com.geckoflux.media.GeckoMediaSessionManager.attachToSession(session, applicationContext, appType)

        // Store prior browsing state file if activity was recreated from process death
        pendingSavedStateFile = savedInstanceState?.getString(KEY_SESSION_STATE_FILE)
    }

    private fun showTrackedPromptDialog(
        builder: androidx.appcompat.app.AlertDialog.Builder,
        geckoResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>,
        dismissResponse: GeckoSession.PromptDelegate.PromptResponse
    ) {
        val entry = geckoResult to dismissResponse
        pendingDialogResults.add(entry)
        try {
            var shownDialog: androidx.appcompat.app.AlertDialog? = null
            builder.setOnCancelListener {
                geckoResult.complete(dismissResponse)
            }
            builder.setOnDismissListener {
                shownDialog?.let { activePromptDialogs.remove(it) }
                pendingDialogResults.remove(entry)
            }
            val dialog = builder.create()
            shownDialog = dialog
            activePromptDialogs.add(dialog)
            dialog.show()
        } catch (e: Exception) {
            Log.w("BaseGeckoActivity", "Failed to show prompt dialog", e)
            pendingDialogResults.remove(entry)
            geckoResult.complete(dismissResponse)
        }
    }

    private fun startAppFlow() {
        if (FeatureManager.isEnabled(Feature.UBLOCK_ORIGIN)) {
            val state = GeckoRuntimeManager.currentState
            if (state == GeckoRuntimeManager.SetupState.ERROR) {
                binding.setupOverlay.visibility = View.GONE
                loadTargetUrl()
                return
            }
            if (state != GeckoRuntimeManager.SetupState.READY) {
                binding.setupOverlay.visibility = View.VISIBLE
                binding.setupProgressBar.visibility = View.VISIBLE
                binding.setupProgressBar.isIndeterminate = true
                binding.setupStatusText.setText(R.string.setup_checking)
                binding.setupProgressDetail.visibility = View.GONE
            }
            GeckoRuntimeManager.ensureExtensions(this, ublockListener)
        } else {
            GeckoRuntimeManager.ensureExtensions(this, ublockListener)
            loadTargetUrl()
        }
    }

    protected fun loadTargetUrl() {
        if (pageLoaded) return
        pageLoaded = true

        val stateFileName = pendingSavedStateFile
        if (stateFileName != null) {
            pendingSavedStateFile = null
            val stateDir = applicationContext.noBackupFilesDir
            val fallbackUrl = intent?.dataString ?: defaultTargetUrl
            stateIoExecutor.execute {
                val restored = try {
                    val file = File(stateDir, stateFileName)
                    if (file.exists()) {
                        val content = file.readText()
                        if (content.isNotBlank()) GeckoSession.SessionState.fromString(content) else null
                    } else {
                        null
                    }
                } catch (e: Exception) {
                    Log.w("BaseGeckoActivity", "Failed to restore GeckoSession state", e)
                    null
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed || hasExplicitNavigation) return@runOnUiThread
                    if (restored != null) {
                        currentSessionState = restored
                        isSessionStateDirty = false
                        geckoSession?.restoreState(restored)
                    } else {
                        loadUriWithPreferences(fallbackUrl)
                    }
                }
            }
            return
        }

        if (hasExplicitNavigation) return
        val targetUrl = intent?.dataString ?: defaultTargetUrl
        loadUriWithPreferences(targetUrl)
    }

    fun loadUriWithPreferences(uri: String) {
        geckoSession?.loadUri(uri)
    }

    private fun handleFullScreen(fullScreen: Boolean) {
        if (isFullScreen == fullScreen) return
        isFullScreen = fullScreen

        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        if (fullScreen) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            insetsController.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER
        }
        updateLayoutInsets()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isFullScreen) {
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isFullScreen) {
                    geckoSession?.exitFullScreen()
                } else if (canGoBack && geckoSession != null) {
                    geckoSession?.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private var fsDownX = 0f
    private var fsDownY = 0f
    private var fsDownTime = 0L

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isFullScreen && enableSwipeDownExitFullscreen) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    fsDownX = ev.rawX
                    fsDownY = ev.rawY
                    fsDownTime = System.currentTimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    val deltaX = ev.rawX - fsDownX
                    val deltaY = ev.rawY - fsDownY
                    val duration = System.currentTimeMillis() - fsDownTime
                    val minSwipePx = TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP,
                        100f,
                        resources.displayMetrics
                    )
                    if (deltaY > minSwipePx && Math.abs(deltaY) > Math.abs(deltaX) * 1.5 && duration < 500) {
                        val cancelEvent = MotionEvent.obtain(ev).apply {
                            action = MotionEvent.ACTION_CANCEL
                        }
                        super.dispatchTouchEvent(cancelEvent)
                        cancelEvent.recycle()
                        geckoSession?.exitFullScreen()
                        return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    protected open fun navigateToTube(uri: String) {
        navigateToApp(uri, TubeActivity::class.java, "com.geckoflux.tube")
    }

    protected open fun navigateToMusic(uri: String) {
        navigateToApp(uri, MusicActivity::class.java, "com.geckoflux.music")
    }

    private fun navigateToApp(
        uri: String,
        targetActivity: Class<out BaseGeckoActivity>,
        companionPackage: String
    ) {
        val intent = Intent(this, targetActivity).apply {
            data = Uri.parse(uri)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        if (isActivityResolvable(intent)) {
            startActivity(intent)
        } else {
            val companionIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                setPackage(companionPackage)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            if (isActivityResolvable(companionIntent)) {
                startActivity(companionIntent)
            } else {
                openExternalBrowser(uri)
            }
        }
    }

    protected fun openExternalBrowser(uri: String) {
        try {
            val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(browserIntent)
        } catch (e: Exception) {
            Log.e("BaseGeckoActivity", "Could not open external link: $uri", e)
        }
    }

    private fun isActivityResolvable(intent: Intent): Boolean {
        return try {
            val resolveInfo = packageManager.resolveActivity(intent, 0)
            resolveInfo != null && resolveInfo.activityInfo != null && resolveInfo.activityInfo.isEnabled
        } catch (e: Exception) {
            false
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                    101
                )
            }
        }
    }

    private fun registerDiagnosticsShortcut() {
        try {
            val shortcutManager = getSystemService(ShortcutManager::class.java) ?: return
            val shortcutIntent = Intent(this, javaClass).apply {
                action = ACTION_SHOW_DIAGNOSTICS
            }
            val shortcutId = "${SHORTCUT_ID_DIAGNOSTICS}_${appType.name.lowercase()}"
            val shortcut = ShortcutInfo.Builder(this, shortcutId)
                .setActivity(componentName)
                .setShortLabel("Diagnostics Log")
                .setLongLabel("View Crash & Playback Diagnostics")
                .setIcon(Icon.createWithResource(this, android.R.drawable.ic_menu_info_details))
                .setIntent(shortcutIntent)
                .build()
            shortcutManager.addDynamicShortcuts(listOf(shortcut))
        } catch (e: Exception) {
            Log.w("BaseGeckoActivity", "Failed to register diagnostics shortcut", e)
        }
    }

    private fun checkPendingDiagnosticsNotice() {
        if (isFinishing || isDestroyed) return
        if (diagnosticsDialog?.isShowing == true || intent?.action == ACTION_SHOW_DIAGNOSTICS) return
        val notice = DiagnosticsManager.consumePendingNotice(this) ?: return
        showPendingNoticeDialog(notice)
    }

    private fun showPendingNoticeDialog(notice: String) {
        if (isFinishing || isDestroyed) return
        if (diagnosticsDialog?.isShowing == true || intent?.action == ACTION_SHOW_DIAGNOSTICS) return
        try {
            diagnosticsDialog?.dismiss()
            diagnosticsDialog = androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Previous session ended unexpectedly")
                .setMessage("$notice\n\nOpen the diagnostics log to copy or share the crash/ANR report.")
                .setPositiveButton("View / Share Log") { dialog, _ ->
                    dialog.dismiss()
                    showDiagnosticsDialog()
                }
                .setNegativeButton("Dismiss", null)
                .show()
        } catch (e: Exception) {
            Log.w("BaseGeckoActivity", "Failed to show diagnostics notice dialog", e)
        }
    }

    private fun showDiagnosticsDialog() {
        if (isFinishing || isDestroyed) return
        var loadedReport = "Loading diagnostics..."
        val pad = (16 * resources.displayMetrics.density).toInt()
        val textView = TextView(this).apply {
            text = loadedReport
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val scrollView = ScrollView(this).apply {
            addView(textView)
        }

        try {
            diagnosticsDialog?.dismiss()
            diagnosticsDialog = androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Diagnostics Log")
                .setView(scrollView)
                .setPositiveButton("Share") { _, _ ->
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "${getString(R.string.app_name)} Diagnostics Log")
                        putExtra(Intent.EXTRA_TEXT, loadedReport)
                    }
                    try {
                        startActivity(Intent.createChooser(shareIntent, "Share Diagnostics Log"))
                    } catch (e: Exception) {
                        Log.w("BaseGeckoActivity", "No share handler available", e)
                        Toast.makeText(this, "No app available to share diagnostics", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNeutralButton("Copy") { _, _ ->
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("GeckoFlux Diagnostics", loadedReport))
                    Toast.makeText(this, "Diagnostics copied to clipboard", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Clear") { _, _ ->
                    DiagnosticsManager.clearLogs(this)
                    Toast.makeText(this, "Diagnostics log cleared", Toast.LENGTH_SHORT).show()
                }
                .show()

            val appCtx = applicationContext
            Thread {
                val report = DiagnosticsManager.buildReport(appCtx)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        loadedReport = report
                        textView.text = report
                    }
                }
            }.start()
        } catch (e: Exception) {
            Log.w("BaseGeckoActivity", "Failed to show diagnostics dialog", e)
        }
    }
}
