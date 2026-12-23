package com.streamtwin.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pedro.common.ConnectChecker
import com.pedro.rtmp.rtmp.RtmpClient
import com.streamtwin.MainActivity
import com.streamtwin.R
import com.streamtwin.data.local.SecureStorageManager
import com.streamtwin.data.local.StreamDataStore
import com.streamtwin.data.remote.YouTubeApiManager
import com.streamtwin.data.repository.TwitchRepository
import com.streamtwin.util.AppConfig
import com.streamtwin.util.UrlRedactor
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@AndroidEntryPoint
class StreamingService : Service() {

    @Inject lateinit var repository: TwitchRepository
    @Inject lateinit var secureStorageManager: SecureStorageManager
    @Inject lateinit var streamDataStore: StreamDataStore
    @Inject lateinit var youtubeApiManager: YouTubeApiManager

    private val TAG = "StreamingService"
    private val CHANNEL_ID = "StreamTwinChannel"

    // ── Single encoder / display instance ───────────────────────────
    private var masterDisplay: MultiRtmpDisplay? = null
    private var intentData: Pair<Int, Intent>? = null
    private var activeVideoWidth: Int = 1280
    private var activeVideoHeight: Int = 720

    // ── Retry state per platform ────────────────────────────────────
    private var twitchRetryCount = 0
    private var youtubeRetryCount = 0
    private val MAX_RETRIES = 3

    // ── YouTube URL & Broadcast ID ──────────────────────────────────
    private var youtubeRtmpUrl: String = ""
    private var youtubeStreamKeyDynamic: String = ""
    private var youtubeBroadcastId: String? = null

    private var serviceScope: CoroutineScope? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var currentStreamKey: String = ""
    private var shouldSaveVod = false
    private var clipManager: ClipManager? = null

    // ── Dynamic Master/Secondary logic ──
    private var primaryPlatform: String = "TWITCH"
    private val secondaryPlatforms = mutableListOf<String>()

    // Hold the established MediaProjection so the intent token does not expire on Android 14+
    private var activeMediaProjection: MediaProjection? = null

    // Bound chat service connection to elevate chat lifecycle to active FGS priority
    private var chatServiceConnection: ServiceConnection? = null
    private var unifiedChatBinder: UnifiedChatService.LocalBinder? = null

    // ── Lifecycle ───────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        serviceScope = CoroutineScope(Dispatchers.Default + Job())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY

        // ── CRITICAL GUARD: Reject ALL streaming commands while Clip Mode is active ──
        if (ClipModeService.isRunning && intent.action != "STOP_STREAM") {
            Log.w(TAG, "Ignoring intent '${intent.action}' because ClipModeService is active.")
            stopSelf()
            return START_NOT_STICKY
        }

        // ── Handle actions that do NOT need foreground or already have it ──
        when (intent.action) {
            "STOP_STREAM" -> {
                stopStreaming()
                return START_NOT_STICKY
            }
            "START_STREAM_NOW" -> {
                if (ClipModeService.isRunning) {
                    Toast.makeText(this, "Stop Clip Mode before starting stream", Toast.LENGTH_SHORT).show()
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (intentData == null) {
                    Log.w(TAG, "START_STREAM_NOW: No MediaProjection data. Cannot start stream.")
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(applicationContext, "Please start stream from the app.", Toast.LENGTH_SHORT).show()
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (masterDisplay != null) {
                    Log.d(TAG, "START_STREAM_NOW ignored: Stream is already active or reconnecting.")
                    return START_NOT_STICKY
                }
                Log.d(TAG, "START_STREAM_NOW: Starting destinations.")
                startDestinations()
                return START_NOT_STICKY
            }
            "MUTE_AUDIO" -> {
                StreamStateManager.updateMicMuted(true)
                masterDisplay?.setMicMuted(true)
                return START_NOT_STICKY
            }
            "UNMUTE_AUDIO" -> {
                StreamStateManager.updateMicMuted(false)
                masterDisplay?.setMicMuted(false)
                return START_NOT_STICKY
            }
            "ENABLE_PRIVACY" -> {
                StreamStateManager.updatePrivacyMode(true)
                masterDisplay?.setPrivacyMode(true, activeVideoWidth, activeVideoHeight)
                return START_NOT_STICKY
            }
            "DISABLE_PRIVACY" -> {
                StreamStateManager.updatePrivacyMode(false)
                masterDisplay?.setPrivacyMode(false, activeVideoWidth, activeVideoHeight)
                return START_NOT_STICKY
            }
            "CREATE_CLIP" -> {
                clipManager?.saveClip()
                return START_NOT_STICKY
            }
            "SET_MIC_VOLUME" -> {
                val vol = intent.getFloatExtra("VOLUME", 1f).coerceIn(0f, 1f)
                StreamStateManager.updateMicVolume(vol)
                masterDisplay?.setMicVolume(vol)
                return START_NOT_STICKY
            }
            "SET_INTERNAL_VOLUME" -> {
                val vol = intent.getFloatExtra("VOLUME", 1f).coerceIn(0f, 1f)
                StreamStateManager.updateGameVolume(vol)
                masterDisplay?.setInternalVolume(vol)
                return START_NOT_STICKY
            }
        }

        // ── Below is the initial start with MediaProjection data from LiveScreen ──
        if (!startForegroundNotification()) {
            Log.e(TAG, "Unable to enter foreground with mediaProjection type; stopping service.")
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra("RESULT_CODE", Int.MIN_VALUE)
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Intent>("DATA")
        }
        val streamKey = intent.getStringExtra("STREAM_KEY") ?: repository.getStreamKey()
        val saveVod = intent.getBooleanExtra("SAVE_VOD", false)

        Log.d(TAG, "onStartCommand: resultCode=$resultCode, data=${data != null}, streamKey=${UrlRedactor.maskSecret(streamKey)}")

        if (resultCode != Int.MIN_VALUE && data != null) {
            currentStreamKey = streamKey ?: ""
            shouldSaveVod = saveVod
            intentData = resultCode to data

            Log.d(TAG, "Starting Overlay services and Destinations")

            if (!Settings.canDrawOverlays(this)) {
                Log.e(TAG, "Overlay Permission is MISSING! Cannot show floating icon.")
                Toast.makeText(this, "OVERLAY PERMISSION MISSING: Enable 'Display over other apps' in Settings.", Toast.LENGTH_LONG).show()
            }

            try {
                val overlayIntent = Intent(this, FloatingOverlayService::class.java).apply {
                    action = "SHOW_OVERLAY"
                    putExtra("OVERLAY_MODE", "STREAM")
                }
                ContextCompat.startForegroundService(this, overlayIntent)

                val projectionManager = getSystemService(MediaProjectionManager::class.java)
                activeMediaProjection = projectionManager.getMediaProjection(resultCode, data)
                activeMediaProjection?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        stopStreaming()
                    }
                }, Handler(Looper.getMainLooper()))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start Overlay Service or initialize MediaProjection", e)
            }

            Log.d(TAG, "Overlay launched. Waiting for user to tap icon to start stream.")
        } else if (resultCode != Int.MIN_VALUE || data != null) {
            Log.e(TAG, "StreamingService: Started with partial data (resultCode=$resultCode, data=${data != null}).")
            stopStreaming()
        } else if (intent.action == null) {
            Log.e(TAG, "StreamingService: Started with no data and no action.")
            stopStreaming()
        }

        return START_NOT_STICKY
    }

    // ── Core streaming logic ────────────────────────────────────────

    private fun startDestinations() {
        val intentPair = intentData
        if (intentPair == null) {
            Log.e(TAG, "startDestinations: intentData is NULL — MediaProjection result was never stored. Cannot start stream.")
            Toast.makeText(applicationContext, "Error: Screen capture permission missing. Please restart stream.", Toast.LENGTH_LONG).show()
            return
        }
        val (resCode, resData) = intentPair

        serviceScope?.launch {
            val quality = streamDataStore.streamQualityFlow.first()
            val fps = streamDataStore.streamFpsFlow.first()
            val bitrate = streamDataStore.streamBitrateFlow.first()
            val youtubeEnabled = streamDataStore.youtubeEnabledFlow.first()

            var youtubeKey = ""
            if (youtubeEnabled) {
                var token = secureStorageManager.youtubeAccessToken
                val email = secureStorageManager.googleAccountEmail

                if (email.isNotEmpty()) {
                    try {
                        val freshToken = withContext(Dispatchers.IO) {
                            com.google.android.gms.auth.GoogleAuthUtil.getToken(
                                applicationContext,
                                android.accounts.Account(email, "com.google"),
                                "oauth2:https://www.googleapis.com/auth/youtube.force-ssl"
                            )
                        }
                        if (!freshToken.isNullOrBlank()) {
                            token = freshToken
                            secureStorageManager.youtubeAccessToken = freshToken
                            Log.d(TAG, "Refreshed YouTube access token via GoogleAuthUtil")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Token refresh via GoogleAuthUtil skipped/failed: ${e.message}")
                    }
                }

                var fetchedFromApi = false
                if (token.isNotEmpty()) {
                    Log.d(TAG, "Fetching YouTube Stream Key and Creating Broadcast...")
                    val streamData = youtubeApiManager.fetchStreamKey(token)
                    if (streamData != null) {
                        val streamId = streamData.first
                        youtubeRtmpUrl = streamData.second.first
                        youtubeKey = streamData.second.second
                        youtubeStreamKeyDynamic = youtubeKey

                        val title = streamDataStore.streamTitleFlow.first().ifBlank { "StreamTwin Live Stream" }
                        val categoryField = streamDataStore.selectedGameNameFlow.first()
                        val category = if (categoryField.isEmpty()) "Gaming" else categoryField

                        youtubeBroadcastId = youtubeApiManager.createAndBindBroadcast(token, title, category, streamId)
                        Log.d(TAG, "YouTube Broadcast ID: $youtubeBroadcastId")
                        fetchedFromApi = true
                    } else {
                        Log.e(TAG, "Failed to fetch YouTube stream data from API")
                    }
                }

                if (!fetchedFromApi && youtubeKey.isEmpty()) {
                    val manualKey = secureStorageManager.youtubeStreamKey
                    if (manualKey.isNotEmpty()) {
                        youtubeKey = manualKey
                        youtubeRtmpUrl = secureStorageManager.youtubeRtmpUrl.ifEmpty { "rtmp://a.rtmp.youtube.com/live2" }
                        youtubeStreamKeyDynamic = youtubeKey
                        Log.d(TAG, "Using manual YouTube stream key fallback.")
                    }
                }

                if (youtubeKey.isEmpty()) {
                    Log.e(TAG, "YouTube is enabled but neither API broadcast nor manual stream key is available")
                    StreamStateManager.updateDestinationStatus("YOUTUBE", StreamStateManager.ConnectionStatus.FAILED)
                }
            }

            val aspectRatio = streamDataStore.aspectRatioFlow.first()
            val twitchKey = currentStreamKey

            val twitchEnabled = streamDataStore.twitchEnabledFlow.first()
            val kickEnabled = streamDataStore.kickEnabledFlow.first()
            val kickKey = secureStorageManager.kickStreamKey
            val kickUrl = secureStorageManager.kickRtmpUrl

            Log.d(TAG, "Platforms: twitch=$twitchEnabled(${UrlRedactor.maskSecret(twitchKey)}), youtube=$youtubeEnabled(${UrlRedactor.maskSecret(youtubeKey)}), kick=$kickEnabled(${UrlRedactor.maskSecret(kickKey)})")

            val (baseWidth, baseHeight) = when (quality) {
                "1080p" -> 1920 to 1080
                "720p" -> 1280 to 720
                "480p" -> 854 to 480
                else -> 1280 to 720
            }

            val (width, height) = if (aspectRatio == "portrait") {
                baseHeight to baseWidth
            } else {
                baseWidth to baseHeight
            }
            activeVideoWidth = width
            activeVideoHeight = height

            withContext(Dispatchers.Main) {
                try {
                    secondaryPlatforms.clear()
                    when {
                        twitchEnabled && twitchKey.isNotEmpty() -> {
                            primaryPlatform = "TWITCH"
                            if (youtubeEnabled && youtubeKey.isNotEmpty()) secondaryPlatforms.add("YOUTUBE")
                            if (kickEnabled && kickKey.isNotEmpty() && kickUrl.isNotEmpty()) secondaryPlatforms.add("KICK")
                        }
                        youtubeEnabled && youtubeKey.isNotEmpty() -> {
                            primaryPlatform = "YOUTUBE"
                            if (kickEnabled && kickKey.isNotEmpty() && kickUrl.isNotEmpty()) secondaryPlatforms.add("KICK")
                        }
                        kickEnabled && kickKey.isNotEmpty() && kickUrl.isNotEmpty() -> {
                            primaryPlatform = "KICK"
                        }
                        else -> {
                            Log.e(TAG, "No destinations enabled or keys missing.")
                            Handler(Looper.getMainLooper()).post {
                                Toast.makeText(applicationContext, "Stream failed: No platform is configured. Check Settings.", Toast.LENGTH_LONG).show()
                            }
                            StreamStateManager.updateDestinationStatus(primaryPlatform, StreamStateManager.ConnectionStatus.FAILED)
                            return@withContext
                        }
                    }

                    if (masterDisplay == null) {
                        val display = MultiRtmpDisplay(
                            applicationContext,
                            createConnectChecker(primaryPlatform)
                        )
                        val vPrep = display.prepareVideo(
                            width, height, fps, bitrate, 0, AppConfig.KEYFRAME_INTERVAL
                        )
                        val aPrep = display.prepareMixAudio(
                            existingProjection = activeMediaProjection,
                            bitrate = AppConfig.AUDIO_BITRATE,
                            sampleRate = AppConfig.AUDIO_SAMPLE_RATE,
                            isStereo = true,
                            echoCanceler = true,
                            noiseSuppressor = true
                        )
                        Log.d(TAG, "Master Prep ($primaryPlatform): video=$vPrep, audio=$aPrep")
                        if (!vPrep || !aPrep) {
                            Log.e(TAG, "Master ($primaryPlatform): Preparation failed")
                            StreamStateManager.updateDestinationStatus(primaryPlatform, StreamStateManager.ConnectionStatus.FAILED)
                            return@withContext
                        }

                        // Apply current audio/privacy states before streaming starts
                        display.setMicVolume(StreamStateManager.micVolume.value)
                        display.setInternalVolume(StreamStateManager.gameVolume.value)
                        display.setMicMuted(StreamStateManager.isMicMuted.value)
                        if (StreamStateManager.isPrivacyMode.value) {
                            display.setPrivacyMode(true, width, height)
                        }

                        try {
                            display.setIntentResult(resCode, resData)
                            masterDisplay = display
                        } catch (e: SecurityException) {
                            Log.e(TAG, "MediaProjection token rejected by Pedro SDK", e)
                            StreamStateManager.updateDestinationStatus(primaryPlatform, StreamStateManager.ConnectionStatus.FAILED)
                            return@withContext
                        }
                    }

                    val ytBaseUrl = youtubeRtmpUrl.ifEmpty { "rtmp://a.rtmp.youtube.com/live2" }
                    secondaryPlatforms.forEach { platform ->
                        val url = when (platform) {
                            "YOUTUBE" -> if (youtubeKey.isNotEmpty()) "$ytBaseUrl/$youtubeKey" else ""
                            "KICK" -> if (kickKey.isNotEmpty() && kickUrl.isNotEmpty()) "$kickUrl/$kickKey" else ""
                            else -> ""
                        }
                        if (url.isNotEmpty()) {
                            val client = RtmpClient(createConnectChecker(platform))
                            masterDisplay?.addSecondaryClient(platform, client)
                            Log.d(TAG, "$platform registered as secondary client")
                        }
                    }

                    val masterUrl = when (primaryPlatform) {
                        "TWITCH" -> if (twitchKey.isNotEmpty()) "${AppConfig.RTMP_BASE_URL}$twitchKey" else ""
                        "YOUTUBE" -> if (youtubeKey.isNotEmpty()) "$ytBaseUrl/$youtubeKey" else ""
                        "KICK" -> if (kickKey.isNotEmpty() && kickUrl.isNotEmpty()) "$kickUrl/$kickKey" else ""
                        else -> ""
                    }
                    if (masterUrl.isEmpty()) {
                        Log.e(TAG, "Master URL is empty for primary platform $primaryPlatform")
                        StreamStateManager.updateDestinationStatus(primaryPlatform, StreamStateManager.ConnectionStatus.FAILED)
                        return@withContext
                    }
                    Log.d(TAG, "Master URL for $primaryPlatform: ${UrlRedactor.redactRtmpUrl(masterUrl)}")
                    masterDisplay?.startStream(masterUrl)
                    StreamStateManager.updateDestinationStatus(primaryPlatform, StreamStateManager.ConnectionStatus.CONNECTING)

                    acquireWakeLock()
                } catch (e: Exception) {
                    Log.e(TAG, "Error starting streams", e)
                    StreamStateManager.updateDestinationStatus("TWITCH", StreamStateManager.ConnectionStatus.FAILED)
                }
            }
        }
    }

    private fun connectSecondaries() {
        val youtubeKey = youtubeStreamKeyDynamic
        val kickKey = secureStorageManager.kickStreamKey
        val kickUrl = secureStorageManager.kickRtmpUrl

        val ytBaseUrl = youtubeRtmpUrl.ifEmpty { "rtmp://a.rtmp.youtube.com/live2" }
        secondaryPlatforms.forEach { platform ->
            val url = when (platform) {
                "YOUTUBE" -> if (youtubeKey.isNotEmpty()) "$ytBaseUrl/$youtubeKey" else ""
                "KICK" -> if (kickKey.isNotEmpty() && kickUrl.isNotEmpty()) "$kickUrl/$kickKey" else ""
                else -> ""
            }
            if (url.isNotEmpty()) {
                Log.d(TAG, "Connecting $platform to: ${UrlRedactor.redactRtmpUrl(url)}")
                StreamStateManager.updateDestinationStatus(platform, StreamStateManager.ConnectionStatus.CONNECTING)
                masterDisplay?.connectSecondary(platform, url)
            }
        }
    }

    private fun retryYouTube() {
        youtubeRetryCount++
        if (youtubeRetryCount > MAX_RETRIES) {
            Log.e(TAG, "YouTube: Max retries ($MAX_RETRIES) exceeded. Giving up.")
            StreamStateManager.updateDestinationStatus("YOUTUBE", StreamStateManager.ConnectionStatus.FAILED)
            return
        }
        StreamStateManager.updateDestinationStatus("YOUTUBE", StreamStateManager.ConnectionStatus.RETRYING)
        val backoffTime = (Math.pow(2.0, youtubeRetryCount.toDouble()) * 1000).toLong()
        Log.d(TAG, "YouTube: Retry #$youtubeRetryCount/$MAX_RETRIES in ${backoffTime}ms")

        Handler(Looper.getMainLooper()).postDelayed({
            if (StreamStateManager._isLive.value) {
                if (primaryPlatform == "YOUTUBE") {
                    Log.d(TAG, "YouTube: Retrying as Primary")
                    if (youtubeStreamKeyDynamic.isNotEmpty()) {
                        val ytBaseUrl = youtubeRtmpUrl.ifEmpty { "rtmp://a.rtmp.youtube.com/live2" }
                        val url = "$ytBaseUrl/$youtubeStreamKeyDynamic"
                        masterDisplay?.startStream(url)
                    }
                } else {
                    Log.d(TAG, "YouTube: Retrying as Secondary")
                    masterDisplay?.disconnectSecondary("YOUTUBE")
                    connectSecondaries()
                }
            }
        }, backoffTime)
    }

    private fun retryTwitch() {
        twitchRetryCount++
        if (twitchRetryCount > MAX_RETRIES) {
            Log.e(TAG, "Twitch: Max retries ($MAX_RETRIES) exceeded. Marking failed.")
            StreamStateManager.updateDestinationStatus("TWITCH", StreamStateManager.ConnectionStatus.FAILED)
            StreamStateManager._isLive.value = false
            val anySecondaryAlive = secondaryPlatforms.any { masterDisplay?.isSecondaryStreaming(it) == true }
            if (!anySecondaryAlive) {
                Log.d(TAG, "No platforms alive. Stopping service.")
                stopStreaming()
            }
            return
        }
        StreamStateManager.updateDestinationStatus("TWITCH", StreamStateManager.ConnectionStatus.RETRYING)
        val backoffTime = (Math.pow(2.0, twitchRetryCount.toDouble()) * 1000).toLong()
        Log.d(TAG, "Twitch: Retry #$twitchRetryCount/$MAX_RETRIES in ${backoffTime}ms")

        Handler(Looper.getMainLooper()).postDelayed({
            if (currentStreamKey.isNotEmpty() && (primaryPlatform == "TWITCH" || secondaryPlatforms.contains("TWITCH"))) {
                val twitchUrl = "${AppConfig.RTMP_BASE_URL}$currentStreamKey"
                masterDisplay?.startStream(twitchUrl)
                StreamStateManager.updateDestinationStatus("TWITCH", StreamStateManager.ConnectionStatus.CONNECTING)
            }
        }, backoffTime)
    }

    // ── ConnectChecker and Handlers ────────────────────────────────

    private fun createConnectChecker(name: String): ConnectChecker {
        return object : ConnectChecker {
            override fun onConnectionStarted(url: String) {
                Log.d(TAG, "CHECKER: $name connection started (${UrlRedactor.redactRtmpUrl(url)})")
            }

            override fun onConnectionSuccess() {
                Log.d(TAG, "CHECKER: $name connection success")
                this@StreamingService.onConnectionSuccess(name)
            }

            override fun onConnectionFailed(reason: String) {
                Log.e(TAG, "CHECKER: $name connection failed: $reason")
                this@StreamingService.onConnectionFailed(name, reason)
            }

            override fun onNewBitrate(bitrate: Long) {
                if (name == primaryPlatform) {
                    StreamStateManager.updateBitrate((bitrate / 1024).toInt())
                }
            }

            override fun onDisconnect() {
                Log.d(TAG, "CHECKER: $name disconnect")
                this@StreamingService.onDisconnect(name)
            }

            override fun onAuthError() {
                Log.e(TAG, "CHECKER: $name auth error")
            }

            override fun onAuthSuccess() {
                Log.d(TAG, "CHECKER: $name auth success")
            }
        }
    }

    private fun onConnectionSuccess(name: String) {
        Log.d(TAG, "onConnectionSuccess: $name connected successfully")
        StreamStateManager.updateDestinationStatus(name, StreamStateManager.ConnectionStatus.CONNECTED)

        if (name == primaryPlatform) {
            StreamStateManager._isLive.value = true
            twitchRetryCount = 0
            startDurationTimer()
            try {
                val overlayIntent = Intent(applicationContext, FloatingOverlayService::class.java).apply {
                    action = "SHOW_OVERLAY"
                    putExtra("OVERLAY_MODE", "STREAM")
                }
                ContextCompat.startForegroundService(applicationContext, overlayIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update Overlay Service", e)
            }

            bindUnifiedChat()
            acquireWakeLock()

            serviceScope?.let { scope ->
                clipManager = ClipManager(applicationContext, scope)
                masterDisplay?.let { display ->
                    clipManager?.startContinuousRecording(display)
                }
            }

            if (shouldSaveVod && masterDisplay?.isRecording == false) {
                try {
                    val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "StreamTwin")
                    folder.mkdirs()
                    val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
                    val file = File(folder, "VOD_${sdf.format(Date())}.mp4")
                    masterDisplay?.startRecord(file.absolutePath) { status ->
                        Log.d(TAG, "Recording status: $status")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "VOD Recording failed", e)
                }
            }

            connectSecondaries()
            masterDisplay?.syncPrimary()
        } else {
            Log.d(TAG, "$name connected successfully as secondary")
            masterDisplay?.syncSecondary(name)
        }

        if (name == "YOUTUBE" && youtubeBroadcastId != null) {
            serviceScope?.launch {
                Log.d(TAG, "Transitioning YouTube stream to LIVE")
                youtubeApiManager.transitionToLive(secureStorageManager.youtubeAccessToken, youtubeBroadcastId!!)
            }
        }
    }

    private fun bindUnifiedChat() {
        val twitchOn = primaryPlatform == "TWITCH" || secondaryPlatforms.contains("TWITCH")
        val youtubeOn = primaryPlatform == "YOUTUBE" || secondaryPlatforms.contains("YOUTUBE")
        val kickOn = primaryPlatform == "KICK" || secondaryPlatforms.contains("KICK")

        if (unifiedChatBinder != null) {
            unifiedChatBinder?.startChats(twitchOn, youtubeOn, kickOn)
            return
        }

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val binder = service as? UnifiedChatService.LocalBinder ?: return
                unifiedChatBinder = binder
                binder.startChats(twitchOn, youtubeOn, kickOn)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                unifiedChatBinder = null
                chatServiceConnection = null
            }
        }
        val intent = Intent(this, UnifiedChatService::class.java)
        if (bindService(intent, conn, Context.BIND_AUTO_CREATE)) {
            chatServiceConnection = conn
        }
    }

    private fun unbindUnifiedChat() {
        unifiedChatBinder?.stopChats()
        unifiedChatBinder = null
        chatServiceConnection?.let { conn ->
            runCatching { unbindService(conn) }
        }
        chatServiceConnection = null
    }

    private fun onConnectionFailed(name: String, reason: String) {
        Log.e(TAG, "onConnectionFailed: $name failed. Reason: $reason")
        StreamStateManager.updateDestinationStatus(name, StreamStateManager.ConnectionStatus.FAILED)

        when (name) {
            "TWITCH" -> retryTwitch()
            "YOUTUBE" -> retryYouTube()
        }
    }

    private fun onDisconnect(name: String) {
        Log.d(TAG, "onDisconnect: $name disconnected")
        StreamStateManager.updateDestinationStatus(name, StreamStateManager.ConnectionStatus.DISCONNECTED)

        when (name) {
            "TWITCH" -> if (StreamStateManager._isLive.value) retryTwitch()
            "YOUTUBE" -> if (StreamStateManager._isLive.value) retryYouTube()
        }
    }

    // ── Duration timer ──────────────────────────────────────────────

    private fun startDurationTimer() {
        serviceScope?.launch {
            var seconds = 0L
            while (isActive && StreamStateManager._isLive.value) {
                delay(1000)
                seconds++
                StreamStateManager._streamDuration.value = seconds
            }
        }
    }

    // ── Stop everything ─────────────────────────────────────────────

    private fun stopStreaming() {
        if (youtubeBroadcastId != null) {
            val token = secureStorageManager.youtubeAccessToken
            val bId = youtubeBroadcastId!!
            serviceScope?.launch {
                Log.d(TAG, "Transitioning YouTube stream to COMPLETE")
                youtubeApiManager.transitionToComplete(token, bId)
            }
        }
        youtubeBroadcastId = null

        masterDisplay?.stopStream()
        masterDisplay = null
        activeMediaProjection?.stop()
        activeMediaProjection = null
        clipManager?.stopContinuousRecording()
        clipManager = null
        StreamStateManager.resetData()
        twitchRetryCount = 0
        youtubeRetryCount = 0
        youtubeRtmpUrl = ""
        youtubeStreamKeyDynamic = ""
        serviceScope?.cancel()
        releaseWakeLock()
        FloatingOverlayService.stop(this)
        unbindUnifiedChat()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ── Notification ────────────────────────────────────────────────

    private fun startForegroundNotification(): Boolean {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, StreamingService::class.java).apply { action = "STOP_STREAM" },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("StreamTwin is streaming")
            .setContentText("Broadcasting live")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .addAction(0, "End Stream", stopPendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        return try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            ServiceCompat.startForeground(this, 1, notification, fgsType)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground with mediaProjection type: ${e.message}", e)
            false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Stream Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        stopStreaming()
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreamTwin:StreamingWakeLock")
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(24 * 60 * 60 * 1000L)
            Log.d(TAG, "WakeLock acquired (Partial)")
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
    }
}
