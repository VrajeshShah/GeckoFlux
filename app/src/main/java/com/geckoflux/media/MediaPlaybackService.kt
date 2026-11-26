package com.geckoflux.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession as AndroidMediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.geckoflux.MusicActivity
import com.geckoflux.R
import com.geckoflux.TubeActivity
import com.geckoflux.diagnostics.DiagnosticsManager
import com.geckoflux.navigation.AppType
import org.mozilla.geckoview.MediaSession as GeckoMediaSession

/**
 * Foreground Service establishing GeckoFlux as an ongoing user-visible media task.
 * Acts as the source of truth for playback state and dynamically manages the WakeLock.
 */
class MediaPlaybackService : Service(), GeckoMediaSessionManager.Callback {

    companion object {
        private const val TAG = "MediaPlaybackService"
        const val NOTIFICATION_ID = 2001
        const val CHANNEL_ID = "geckoflux_media_channel"

        const val ACTION_START = "com.geckoflux.media.START"
        const val ACTION_STOP = "com.geckoflux.media.STOP"
        const val ACTION_PLAY = "com.geckoflux.media.PLAY"
        const val ACTION_PAUSE = "com.geckoflux.media.PAUSE"
        const val ACTION_NEXT = "com.geckoflux.media.NEXT"
        const val ACTION_PREV = "com.geckoflux.media.PREV"

        private const val LOCK_GRACE_PERIOD_MS = 45_000L
        private const val IDLE_TEARDOWN_TIMEOUT_MS = 10 * 60 * 1000L
        private const val WAKELOCK_TIMEOUT_MS = 15 * 60 * 1000L
        private const val WAKELOCK_RENEWAL_INTERVAL_MS = 10 * 60 * 1000L

        @Volatile
        var isServiceActive: Boolean = false
            private set

        fun start(context: Context) {
            if (isServiceActive) {
                return
            }
            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is android.app.ForegroundServiceStartNotAllowedException) {
                    Log.w(TAG, "Foreground service start not allowed from background", e)
                } else {
                    Log.e(TAG, "Failed to start MediaPlaybackService", e)
                }
            }
        }

        fun stop(context: Context) {
            if (!isServiceActive) {
                return
            }
            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to stop MediaPlaybackService", e)
            }
        }
    }

    private var androidMediaSession: AndroidMediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var notificationManager: NotificationManager? = null
    private var isForegroundStarted: Boolean = false
    private var isNoisyReceiverRegistered: Boolean = false
    private var isTornDown: Boolean = false
    private var isResourcesReleased: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val releaseLocksRunnable = Runnable { releaseLocksNow() }
    private val renewWakeLockRunnable = object : Runnable {
        override fun run() {
            if (isPlaying && isServiceActive && !isTornDown) {
                acquireLocks()
            }
        }
    }
    private val idleTeardownRunnable = Runnable {
        Log.d(TAG, "Idle timeout reached without playback. Tearing down service.")
        teardownAndStop()
    }

    private val noisyAudioReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isPlaying) {
                Log.d(TAG, "Audio becoming noisy (headset/Bluetooth disconnected). Pausing playback.")
                GeckoMediaSessionManager.pause()
            }
        }
    }

    private var isPlaying: Boolean = false
    private var currentTitle: String = "Playing Media"
    private var currentArtist: String = "GeckoFlux"
    private var currentFeatures: Long = 0L

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "MediaPlaybackService onCreate")
        DiagnosticsManager.install(this)
        DiagnosticsManager.log(TAG, "onCreate")
        initializeServiceState()
        startForegroundWithNotification()
    }

    private fun initializeServiceState() {
        isServiceActive = true
        isTornDown = false
        isResourcesReleased = false
        if (notificationManager == null) {
            notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        }
        createNotificationChannel()
        if (androidMediaSession == null) {
            setupAndroidMediaSession()
        }
        registerNoisyReceiver()
        GeckoMediaSessionManager.setServiceCallback(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            Log.d(TAG, "Notification Stop action received")
            GeckoMediaSessionManager.stop()
            teardownAndStop()
            return START_NOT_STICKY
        }

        if (isTornDown || !isServiceActive) {
            Log.d(TAG, "Re-initializing MediaPlaybackService after prior teardown")
            initializeServiceState()
        }
        if (!isForegroundStarted) {
            startForegroundWithNotification()
        }

        when (action) {
            ACTION_START -> {
                mainHandler.removeCallbacks(idleTeardownRunnable)
            }
            ACTION_PLAY -> {
                dispatchMediaControlAction("Play") { GeckoMediaSessionManager.play() }
            }
            ACTION_PAUSE -> {
                Log.d(TAG, "Notification Pause action received")
                GeckoMediaSessionManager.pause()
            }
            ACTION_NEXT -> {
                dispatchMediaControlAction("Next") { GeckoMediaSessionManager.nextTrack() }
            }
            ACTION_PREV -> {
                dispatchMediaControlAction("Previous") { GeckoMediaSessionManager.previousTrack() }
            }
        }
        return START_NOT_STICKY
    }

    private fun dispatchMediaControlAction(label: String, dispatch: () -> Unit) {
        Log.d(TAG, "Notification $label action received")
        mainHandler.removeCallbacks(idleTeardownRunnable)
        mainHandler.postDelayed(idleTeardownRunnable, IDLE_TEARDOWN_TIMEOUT_MS)
        if (GeckoMediaSessionManager.hasActiveMediaSession()) {
            acquireLocks()
            scheduleReleaseLocks(LOCK_GRACE_PERIOD_MS)
            dispatch()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.d(TAG, "Task removed from recents. Tearing down service.")
        DiagnosticsManager.log(TAG, "onTaskRemoved")
        teardownAndStop()
    }

    override fun onDestroy() {
        DiagnosticsManager.log(TAG, "onDestroy (isTornDown=$isTornDown)")
        releaseResources()
        super.onDestroy()
    }

    private fun registerNoisyReceiver() {
        if (isNoisyReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                noisyAudioReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isNoisyReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register ACTION_AUDIO_BECOMING_NOISY receiver", e)
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!isNoisyReceiverRegistered) return
        try {
            unregisterReceiver(noisyAudioReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unregister ACTION_AUDIO_BECOMING_NOISY receiver", e)
        } finally {
            isNoisyReceiverRegistered = false
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Media Playback",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Background media playback and controls"
            setShowBadge(false)
        }
        notificationManager?.createNotificationChannel(channel)
    }

    private fun setupAndroidMediaSession() {
        androidMediaSession = AndroidMediaSession(this, "GeckoFluxMediaSession").apply {
            setCallback(object : AndroidMediaSession.Callback() {
                override fun onPlay() {
                    dispatchMediaControlAction("AndroidMediaSession onPlay") {
                        GeckoMediaSessionManager.play()
                    }
                }

                override fun onPause() {
                    Log.d(TAG, "AndroidMediaSession onPause callback")
                    GeckoMediaSessionManager.pause()
                }

                override fun onSkipToNext() {
                    dispatchMediaControlAction("AndroidMediaSession onSkipToNext") {
                        GeckoMediaSessionManager.nextTrack()
                    }
                }

                override fun onSkipToPrevious() {
                    dispatchMediaControlAction("AndroidMediaSession onSkipToPrevious") {
                        GeckoMediaSessionManager.previousTrack()
                    }
                }

                override fun onStop() {
                    Log.d(TAG, "AndroidMediaSession onStop callback")
                    GeckoMediaSessionManager.stop()
                    teardownAndStop()
                }
            })
            setSessionActivity(createContentIntent())
            isActive = true
        }
        updateAndroidPlaybackState()
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isForegroundStarted = true
    }

    // --- Dynamic WakeLock and WifiLock Management ---

    @Synchronized
    private fun acquireLocks() {
        mainHandler.removeCallbacks(releaseLocksRunnable)
        mainHandler.removeCallbacks(renewWakeLockRunnable)

        // 1. Partial WakeLock with safety timeout (renewed while playing, auto-expires if orphaned)
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "GeckoFlux:MediaPlaybackWakeLock"
            ).apply {
                setReferenceCounted(false)
            }
        }
        Log.d(TAG, "Acquiring/renewing dynamic PARTIAL_WAKE_LOCK with safety timeout")
        wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        if (isPlaying) {
            mainHandler.postDelayed(renewWakeLockRunnable, WAKELOCK_RENEWAL_INTERVAL_MS)
        }

        // 2. Legacy WifiLock (only needed below API 29; WIFI_MODE_FULL_HIGH_PERF was deprecated in API 29)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (wifiLock == null) {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                wifiLock = wifiManager?.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "GeckoFlux:MediaPlaybackWifiLock"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) {
                Log.d(TAG, "Acquiring legacy WifiLock")
                wifiLock?.acquire()
            }
        }
    }

    private fun scheduleReleaseLocks(delayMs: Long = LOCK_GRACE_PERIOD_MS) {
        mainHandler.removeCallbacks(renewWakeLockRunnable)
        mainHandler.removeCallbacks(releaseLocksRunnable)
        mainHandler.postDelayed(releaseLocksRunnable, delayMs)
    }

    @Synchronized
    private fun releaseLocksNow() {
        mainHandler.removeCallbacks(renewWakeLockRunnable)
        if (wakeLock?.isHeld == true) {
            Log.d(TAG, "Releasing dynamic PARTIAL_WAKE_LOCK after grace period")
            wakeLock?.release()
        }
        if (wifiLock?.isHeld == true) {
            Log.d(TAG, "Releasing dynamic WifiLock after grace period")
            wifiLock?.release()
        }
    }

    // --- GeckoMediaSessionManager.Callback Implementation ---

    override fun onSessionActivated() {
        mainHandler.removeCallbacks(idleTeardownRunnable)
    }

    override fun onPlaybackStateChanged(playing: Boolean) {
        this.isPlaying = playing
        Log.d(TAG, "onPlaybackStateChanged: isPlaying=$isPlaying")
        DiagnosticsManager.log(TAG, "onPlaybackStateChanged: isPlaying=$isPlaying")

        if (isPlaying) {
            mainHandler.removeCallbacks(idleTeardownRunnable)
            acquireLocks()
        } else {
            scheduleReleaseLocks(LOCK_GRACE_PERIOD_MS)
            mainHandler.removeCallbacks(idleTeardownRunnable)
            mainHandler.postDelayed(idleTeardownRunnable, IDLE_TEARDOWN_TIMEOUT_MS)
        }
        updateAndroidPlaybackState()
        updateNotification()
    }

    override fun onMetadataChanged(title: String?, artist: String?, album: String?) {
        this.currentTitle = title?.ifBlank { "Playing Media" } ?: "Playing Media"
        this.currentArtist = artist?.ifBlank { "GeckoFlux" } ?: "GeckoFlux"

        val metadataBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
        album?.let { metadataBuilder.putString(MediaMetadata.METADATA_KEY_ALBUM, it) }

        androidMediaSession?.setMetadata(metadataBuilder.build())
        updateNotification()
    }

    override fun onFeaturesChanged(features: Long) {
        this.currentFeatures = features
        Log.d(TAG, "onFeaturesChanged: features=$features. Rebuilding notification actions.")

        updateAndroidPlaybackState()
        updateNotification()
    }

    override fun onPlaybackStopped() {
        Log.d(TAG, "onPlaybackStopped received. Retaining service with grace period for track transition.")
        this.isPlaying = false
        scheduleReleaseLocks(LOCK_GRACE_PERIOD_MS)
        mainHandler.removeCallbacks(idleTeardownRunnable)
        mainHandler.postDelayed(idleTeardownRunnable, IDLE_TEARDOWN_TIMEOUT_MS)
        updateAndroidPlaybackState()
        updateNotification()
    }

    private fun updateAndroidPlaybackState() {
        var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP
        if ((currentFeatures and GeckoMediaSession.Feature.NEXT_TRACK) != 0L) {
            actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        }
        if ((currentFeatures and GeckoMediaSession.Feature.PREVIOUS_TRACK) != 0L) {
            actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        }

        val state = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val playbackState = PlaybackState.Builder()
            .setActions(actions)
            .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
            .build()
        androidMediaSession?.setPlaybackState(playbackState)
    }

    private fun updateNotification() {
        val notification = buildNotification()
        notificationManager?.notify(NOTIFICATION_ID, notification)
    }

    private fun createContentIntent(): PendingIntent {
        val targetClass = if (GeckoMediaSessionManager.currentAppType == AppType.MUSIC) {
            MusicActivity::class.java
        } else {
            TubeActivity::class.java
        }
        val intent = Intent(this, targetClass).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            100,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(): Notification {
        val hasPrev = (currentFeatures and GeckoMediaSession.Feature.PREVIOUS_TRACK) != 0L
        val hasNext = (currentFeatures and GeckoMediaSession.Feature.NEXT_TRACK) != 0L

        val isMusic = GeckoMediaSessionManager.currentAppType == AppType.MUSIC
        val smallIcon = if (isMusic) R.mipmap.ic_launcher_music else R.mipmap.ic_launcher_tube
        val contentIntent = createContentIntent()

        androidMediaSession?.setSessionActivity(contentIntent)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIcon)
            .setContentTitle(currentTitle)
            .setContentText(currentArtist)
            .setContentIntent(contentIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(isPlaying)
            .setShowWhen(false)

        val compactActionIndices = mutableListOf<Int>()
        var actionIndex = 0

        // 1. Conditional Previous Track Action
        if (hasPrev) {
            val prevIntent = PendingIntent.getService(
                this,
                203,
                Intent(this, MediaPlaybackService::class.java).apply { action = ACTION_PREV },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_previous, "Previous", prevIntent)
            actionIndex++
        }

        // 2. Play / Pause Action (Unique request code per state ensures distinct PendingIntent)
        val playPauseAction = if (isPlaying) ACTION_PAUSE else ACTION_PLAY
        val playPauseIcon = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseTitle = if (isPlaying) "Pause" else "Play"
        val playPauseRequestCode = if (isPlaying) 201 else 202
        val playPauseIntent = PendingIntent.getService(
            this,
            playPauseRequestCode,
            Intent(this, MediaPlaybackService::class.java).apply { action = playPauseAction },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(playPauseIcon, playPauseTitle, playPauseIntent)
        compactActionIndices.add(actionIndex)
        actionIndex++

        // 3. Conditional Next Track Action
        if (hasNext) {
            val nextIntent = PendingIntent.getService(
                this,
                204,
                Intent(this, MediaPlaybackService::class.java).apply { action = ACTION_NEXT },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_next, "Next", nextIntent)
            compactActionIndices.add(actionIndex)
            actionIndex++
        }

        val deleteIntent = PendingIntent.getService(
            this,
            205,
            Intent(this, MediaPlaybackService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.setDeleteIntent(deleteIntent)

        // Apply AndroidX MediaStyle notification
        val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
        androidMediaSession?.sessionToken?.let { token ->
            mediaStyle.setMediaSession(android.support.v4.media.session.MediaSessionCompat.Token.fromToken(token))
        }
        if (compactActionIndices.isNotEmpty()) {
            mediaStyle.setShowActionsInCompactView(*compactActionIndices.toIntArray())
        }
        builder.setStyle(mediaStyle)

        return builder.build()
    }

    private fun releaseResources() {
        if (isResourcesReleased) return
        isResourcesReleased = true

        mainHandler.removeCallbacks(releaseLocksRunnable)
        mainHandler.removeCallbacks(idleTeardownRunnable)
        mainHandler.removeCallbacks(renewWakeLockRunnable)
        unregisterNoisyReceiver()
        releaseLocksNow()
        isPlaying = false
        currentTitle = "Playing Media"
        currentArtist = "GeckoFlux"
        currentFeatures = 0L
        isServiceActive = false
        isForegroundStarted = false

        androidMediaSession?.isActive = false
        androidMediaSession?.release()
        androidMediaSession = null

        GeckoMediaSessionManager.onServiceStopped()
    }

    private fun teardownAndStop() {
        if (isTornDown) return
        isTornDown = true
        Log.d(TAG, "Stopping foreground mode and releasing resources")
        DiagnosticsManager.log(TAG, "teardownAndStop")
        releaseResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}
