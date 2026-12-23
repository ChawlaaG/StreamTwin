package com.streamtwin.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioPlaybackCaptureConfiguration
import android.media.MediaCodec
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.pedro.common.AudioCodec
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.encoder.audio.AudioEncoder
import com.pedro.encoder.input.audio.MicrophoneManager
import com.pedro.encoder.input.gl.render.filters.BlackFilterRender
import com.pedro.encoder.input.gl.render.filters.`object`.ImageObjectFilterRender
import com.pedro.encoder.utils.gl.TranslateTo
import com.pedro.library.base.DisplayBase
import com.pedro.library.util.streamclient.RtmpStreamClient
import com.pedro.library.util.streamclient.StreamClientListener
import com.pedro.rtmp.rtmp.RtmpClient
import com.streamtwin.util.UrlRedactor
import java.nio.ByteBuffer

/**
 * A custom DisplayBase subclass that sends encoded H.264 video and AAC audio
 * to a primary RTMP destination AND forwards the same packets to zero or more
 * secondary [RtmpClient] instances (e.g. YouTube, Kick).
 *
 * Also supports independent live mic/game volume scaling (Mode.MIX) and
 * OpenGL Privacy Mode (blacked-out + branded pause frame with muted audio).
 */
@RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
class MultiRtmpDisplay(
    context: Context,
    connectChecker: ConnectChecker
) : DisplayBase(context, true) {

    companion object {
        private const val TAG = "MultiRtmpDisplay"
    }

    // ── Primary destination ─────────────────────────────────────────
    private val streamClientListener = object : StreamClientListener {
        override fun onRequestKeyframe() {
            requestKeyFrame()
        }
    }
    private val primaryClient = RtmpClient(connectChecker)
    private val streamClient = RtmpStreamClient(primaryClient, streamClientListener)

    // ── Secondary destinations (YouTube, Kick, etc.) ────────────────
    private val secondaryClients = mutableMapOf<String, RtmpClient>()

    // ── Cached SPS/PPS/VPS for secondary reconnects ─────────────────
    private var cachedSps: ByteBuffer? = null
    private var cachedPps: ByteBuffer? = null
    private var cachedVps: ByteBuffer? = null
    private var cachedSampleRate: Int = 0
    private var cachedIsStereo: Boolean = false

    // ── Live Audio Mixing & Privacy State ───────────────────────────
    private var isMixMode = false
    private var currentMicVolume = 1f
    private var currentInternalVolume = 1f
    private var userMicMuted = false
    private var privacyMuted = false

    private fun getMicrophoneManagerReflect(): MicrophoneManager? = runCatching {
        val field = DisplayBase::class.java.getDeclaredField("microphoneManager")
        field.isAccessible = true
        field.get(this) as? MicrophoneManager
    }.getOrNull()

    private fun setMediaProjectionReflect(projection: MediaProjection) {
        runCatching {
            val field = DisplayBase::class.java.getDeclaredField("mediaProjection")
            field.isAccessible = true
            if (field.get(this) == null) {
                field.set(this, projection)
            }
        }
    }

    private fun setAudioInitializedReflect(encoder: AudioEncoder?, initialized: Boolean) {
        runCatching {
            val field = DisplayBase::class.java.getDeclaredField("audioInitialized")
            field.isAccessible = true
            field.setBoolean(this, initialized)
        }
    }

    private fun getAudioEncoderReflect(): AudioEncoder? = runCatching {
        val field = DisplayBase::class.java.getDeclaredField("audioEncoder")
        field.isAccessible = true
        field.get(this) as? AudioEncoder
    }.getOrNull()

    /**
     * Prepares mixed Microphone + Internal Game Audio (API 29+) so both volumes can
     * be scaled independently in real time. Falls back cleanly to internal-only or mic-only.
     */
    fun prepareMixAudio(
        existingProjection: MediaProjection?,
        bitrate: Int,
        sampleRate: Int,
        isStereo: Boolean,
        echoCanceler: Boolean,
        noiseSuppressor: Boolean
    ): Boolean {
        if (existingProjection != null) {
            setMediaProjectionReflect(existingProjection)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && existingProjection != null) {
            val micMgr = getMicrophoneManagerReflect()
            val audioEnc = getAudioEncoderReflect()
            if (micMgr != null && audioEnc != null) {
                val mixReady = runCatching {
                    val config = AudioPlaybackCaptureConfiguration.Builder(existingProjection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                    micMgr.createMixMicrophone(
                        MediaRecorder.AudioSource.MIC,
                        config,
                        sampleRate,
                        isStereo,
                        echoCanceler,
                        noiseSuppressor
                    )
                }.getOrDefault(false)

                if (mixReady) {
                    onAudioInfoImp(isStereo, sampleRate)
                    val encReady = audioEnc.prepareAudioEncoder(bitrate, sampleRate, isStereo)
                    setAudioInitializedReflect(audioEnc, encReady)
                    if (encReady) {
                        isMixMode = true
                        applyEffectiveAudioVolumes()
                        Log.d(TAG, "Audio prepared in Mode.MIX (Mic + Game Audio)")
                        return true
                    }
                }
            }

            // Fallback: Internal audio only
            val internalReady = runCatching {
                prepareInternalAudio(bitrate, sampleRate, isStereo, echoCanceler, noiseSuppressor)
            }.getOrDefault(false)
            if (internalReady) {
                isMixMode = false
                applyEffectiveAudioVolumes()
                Log.d(TAG, "Audio prepared in Internal-Only fallback")
                return true
            }
        }

        // Fallback: Microphone only
        isMixMode = false
        val micOnlyReady = prepareAudio(
            MediaRecorder.AudioSource.MIC,
            bitrate,
            sampleRate,
            isStereo,
            echoCanceler,
            noiseSuppressor
        )
        applyEffectiveAudioVolumes()
        Log.d(TAG, "Audio prepared in Mic-Only fallback: $micOnlyReady")
        return micOnlyReady
    }

    fun setMicVolume(volume: Float) {
        currentMicVolume = volume.coerceIn(0f, 1f)
        applyEffectiveAudioVolumes()
    }

    fun setInternalVolume(volume: Float) {
        currentInternalVolume = volume.coerceIn(0f, 1f)
        applyEffectiveAudioVolumes()
    }

    fun setMicMuted(muted: Boolean) {
        userMicMuted = muted
        applyEffectiveAudioVolumes()
    }

    private fun applyEffectiveAudioVolumes() {
        val micMgr = getMicrophoneManagerReflect()
        val effectiveMic = if (userMicMuted || privacyMuted) 0f else currentMicVolume
        val effectiveInternal = if (privacyMuted) 0f else currentInternalVolume

        micMgr?.setMicrophoneVolume(effectiveMic)
        micMgr?.setInternalVolume(effectiveInternal)

        if (privacyMuted) {
            disableAudio()
        } else if (isMixMode) {
            // Keep audio encoder running in MIX mode even if mic is muted so game audio stays live
            enableAudio()
        } else {
            if (userMicMuted || currentMicVolume == 0f) {
                disableAudio()
            } else {
                enableAudio()
            }
        }
    }

    fun setPrivacyMode(enabled: Boolean, width: Int, height: Int) {
        privacyMuted = enabled
        applyEffectiveAudioVolumes()
        runCatching {
            val gl = glInterface
            if (enabled) {
                val safeW = width.coerceAtLeast(720)
                val safeH = height.coerceAtLeast(720)
                val privacyBitmap = createPrivacyBitmap(safeW, safeH)
                val imageFilter = ImageObjectFilterRender().apply {
                    setImage(privacyBitmap)
                    setScale(100f, 100f)
                    setPosition(TranslateTo.CENTER)
                }
                gl.setFilter(BlackFilterRender())
                gl.addFilter(imageFilter)
            } else {
                gl.clearFilters()
            }
            requestKeyFrame()
        }.onFailure { e ->
            Log.e(TAG, "Failed to toggle privacy filter", e)
        }
    }

    private fun createPrivacyBitmap(width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.parseColor("#0D0E14"))

        val cx = width / 2f
        val cy = height / 2f
        val minDim = minOf(width, height).toFloat()

        // Card container
        val cardW = minDim * 0.72f
        val cardH = minDim * 0.34f
        val cardRect = RectF(cx - cardW / 2f, cy - cardH / 2f, cx + cardW / 2f, cy + cardH / 2f)
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#181A24")
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFB300")
            style = Paint.Style.STROKE
            strokeWidth = (minDim * 0.005f).coerceAtLeast(3f)
        }
        val radius = minDim * 0.04f
        canvas.drawRoundRect(cardRect, radius, radius, cardPaint)
        canvas.drawRoundRect(cardRect, radius, radius, borderPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = (minDim * 0.052f).coerceIn(24f, 64f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B5B8C9")
            textAlign = Paint.Align.CENTER
            textSize = (minDim * 0.032f).coerceIn(16f, 40f)
        }
        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFB300")
            textAlign = Paint.Align.CENTER
            textSize = (minDim * 0.028f).coerceIn(14f, 34f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        canvas.drawText("PRIVACY MODE ACTIVE", cx, cy - cardH * 0.18f, badgePaint)
        canvas.drawText("Stream Paused — Privacy Mode", cx, cy + titlePaint.textSize * 0.35f, titlePaint)
        canvas.drawText("Screen video and audio are temporarily hidden", cx, cy + cardH * 0.28f, subPaint)
        return bmp
    }

    /**
     * Register a secondary RTMP destination.
     * Call this BEFORE [startStream].
     */
    fun addSecondaryClient(name: String, client: RtmpClient) {
        secondaryClients[name] = client
        Log.d(TAG, "Added secondary client: $name")
    }

    fun removeSecondaryClient(name: String) {
        secondaryClients.remove(name)?.disconnect()
        Log.d(TAG, "Removed secondary client: $name")
    }

    fun connectSecondary(name: String, url: String) {
        val client = secondaryClients[name] ?: return
        if (videoEncoder.rotation == 90 || videoEncoder.rotation == 270) {
            client.setVideoResolution(videoEncoder.height, videoEncoder.width)
        } else {
            client.setVideoResolution(videoEncoder.width, videoEncoder.height)
        }
        client.setFps(videoEncoder.fps)

        if (cachedSampleRate > 0) {
            client.setAudioInfo(cachedSampleRate, cachedIsStereo)
        }
        cachedSps?.let { sps ->
            client.setVideoInfo(sps.duplicate(), cachedPps?.duplicate(), cachedVps?.duplicate())
            Log.d(TAG, "$name: Re-sent cached SPS/PPS on reconnect")
        }

        client.connect(url)
        Log.d(TAG, "Connecting secondary client $name to ${UrlRedactor.redactRtmpUrl(url)}")
    }

    fun syncSecondary(name: String) {
        val client = secondaryClients[name] ?: return
        Log.d(TAG, "syncSecondary: Resending headers to $name")
        if (cachedSampleRate > 0) {
            client.setAudioInfo(cachedSampleRate, cachedIsStereo)
        }
        cachedSps?.let { sps ->
            client.setVideoInfo(sps.duplicate(), cachedPps?.duplicate(), cachedVps?.duplicate())
        }
    }

    fun disconnectSecondary(name: String) {
        secondaryClients[name]?.disconnect()
    }

    // ── DisplayBase / StreamBase overrides ───────────────────────────

    override fun setVideoCodecImp(codec: VideoCodec) {
        primaryClient.setVideoCodec(codec)
        secondaryClients.values.forEach { it.setVideoCodec(codec) }
    }

    override fun setAudioCodecImp(codec: AudioCodec) {
        primaryClient.setAudioCodec(codec)
        secondaryClients.values.forEach { it.setAudioCodec(codec) }
    }

    override fun getStreamClient(): RtmpStreamClient = streamClient

    override fun onAudioInfoImp(isStereo: Boolean, sampleRate: Int) {
        Log.d(TAG, "onAudioInfoImp: sampleRate=$sampleRate, stereo=$isStereo")
        cachedSampleRate = sampleRate
        cachedIsStereo = isStereo

        primaryClient.setAudioInfo(sampleRate, isStereo)
        secondaryClients.values.forEach { it.setAudioInfo(sampleRate, isStereo) }
    }

    override fun startStreamImp(url: String) {
        Log.d(TAG, "startStreamImp: ${UrlRedactor.redactRtmpUrl(url)}")
        if (videoEncoder.rotation == 90 || videoEncoder.rotation == 270) {
            primaryClient.setVideoResolution(videoEncoder.height, videoEncoder.width)
        } else {
            primaryClient.setVideoResolution(videoEncoder.width, videoEncoder.height)
        }
        primaryClient.setFps(videoEncoder.fps)
        primaryClient.connect(url)
    }

    fun syncPrimary() {
        Log.d(TAG, "syncPrimary: Resending headers to primary client")
        cachedSps?.let { sps ->
            primaryClient.setVideoInfo(sps.duplicate(), cachedPps?.duplicate(), cachedVps?.duplicate())
        }
        if (cachedSampleRate > 0) {
            primaryClient.setAudioInfo(cachedSampleRate, cachedIsStereo)
        }
    }

    fun isSecondaryStreaming(name: String): Boolean {
        return secondaryClients[name]?.isStreaming == true
    }

    override fun stopStreamImp() {
        primaryClient.disconnect()
        secondaryClients.values.forEach { runCatching { it.disconnect() } }
    }

    // ── The crucial data forwarding hooks ────────────────────────────

    override fun onVideoInfoImp(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
        Log.d(TAG, "onVideoInfoImp: SPS size=${sps.remaining()}, PPS size=${pps?.remaining() ?: 0}")
        cachedSps = deepCopy(sps)
        cachedPps = pps?.let { deepCopy(it) }
        cachedVps = vps?.let { deepCopy(it) }

        primaryClient.setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
        secondaryClients.values.forEach { client ->
            runCatching {
                client.setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
            }
        }
    }

    override fun getVideoDataImp(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        val savedPos = videoBuffer.position()
        primaryClient.sendVideo(videoBuffer, info)

        secondaryClients.forEach { (_, client) ->
            if (client.isStreaming) {
                videoBuffer.position(savedPos)
                runCatching { client.sendVideo(videoBuffer, info) }
            }
        }
    }

    override fun getAudioDataImp(audioBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        val savedPos = audioBuffer.position()
        primaryClient.sendAudio(audioBuffer, info)

        secondaryClients.forEach { (_, client) ->
            if (client.isStreaming) {
                audioBuffer.position(savedPos)
                runCatching { client.sendAudio(audioBuffer, info) }
            }
        }
    }

    private fun deepCopy(src: ByteBuffer): ByteBuffer {
        val copy = ByteBuffer.allocateDirect(src.remaining())
        val pos = src.position()
        copy.put(src)
        copy.flip()
        src.position(pos)
        return copy
    }
}
