package com.streamtwin.service

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class UnifiedChatService : Service() {

    private val TAG = "UnifiedChatService"

    companion object {
        const val PLATFORM_TWITCH = "TWITCH"
        const val PLATFORM_YOUTUBE = "YOUTUBE"
        const val PLATFORM_KICK = "KICK"
    }

    inner class LocalBinder : Binder() {
        fun startChats(twitchEnabled: Boolean, youtubeEnabled: Boolean, kickEnabled: Boolean) {
            handleStartChat(twitchEnabled, youtubeEnabled, kickEnabled)
        }

        fun stopChats() {
            handleStopChat()
        }
    }

    private val binder = LocalBinder()
    private val boundConnections = mutableMapOf<String, ServiceConnection>()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "START_CHAT" -> {
                handleStartChat(
                    twitchEnabled = intent.getBooleanExtra("TWITCH_ENABLED", false),
                    youtubeEnabled = intent.getBooleanExtra("YOUTUBE_ENABLED", false),
                    kickEnabled = intent.getBooleanExtra("KICK_ENABLED", false)
                )
            }
            "STOP_CHAT" -> {
                handleStopChat()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStartChat(twitchEnabled: Boolean, youtubeEnabled: Boolean, kickEnabled: Boolean) {
        Log.d(TAG, "Starting unified chat services (twitch=$twitchEnabled, youtube=$youtubeEnabled, kick=$kickEnabled)")
        if (twitchEnabled) bindPlatformChat(PLATFORM_TWITCH)
        if (youtubeEnabled) bindPlatformChat(PLATFORM_YOUTUBE)
    }

    private fun handleStopChat() {
        Log.d(TAG, "Stopping all chat services...")
        unbindPlatformChat(PLATFORM_TWITCH)
        unbindPlatformChat(PLATFORM_YOUTUBE)
    }

    private fun bindPlatformChat(platformId: String) {
        if (boundConnections.containsKey(platformId)) return
        val intent = when (platformId) {
            PLATFORM_TWITCH -> Intent(this, TwitchChatService::class.java)
            PLATFORM_YOUTUBE -> Intent(this, YouTubeChatService::class.java)
            else -> null
        } ?: return

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                Log.d(TAG, "Bound chat service for $platformId")
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                boundConnections.remove(platformId)
            }
        }
        if (bindService(intent, conn, Context.BIND_AUTO_CREATE)) {
            boundConnections[platformId] = conn
        }
    }

    private fun unbindPlatformChat(platformId: String) {
        boundConnections.remove(platformId)?.let { conn ->
            runCatching { unbindService(conn) }
            Log.d(TAG, "Unbound chat service for $platformId")
        }
    }

    override fun onDestroy() {
        handleStopChat()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = binder
}
