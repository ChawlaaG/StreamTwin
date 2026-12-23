package com.streamtwin.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class UrlRedactorTest {

    @Test
    fun `redactRtmpUrl strips twitch stream key and preserves scheme and host`() {
        val redacted = UrlRedactor.redactRtmpUrl("rtmps://live.twitch.tv:443/app/live_123456_secretkey")
        assertEquals("rtmps://live.twitch.tv:443/***", redacted)
        assertFalse(redacted.contains("live_123456"))
        assertFalse(redacted.contains("secretkey"))
    }

    @Test
    fun `redactRtmpUrl strips youtube and kick stream keys`() {
        val yt = UrlRedactor.redactRtmpUrl("rtmp://a.rtmp.youtube.com/live2/abcd-efgh-ijkl-mnop")
        val kick = UrlRedactor.redactRtmpUrl("rtmps://fa723fc1b171.global-contribute.live-video.net/app/sk_us_west_12345")
        assertEquals("rtmp://a.rtmp.youtube.com/***", yt)
        assertEquals("rtmps://fa723fc1b171.global-contribute.live-video.net/***", kick)
    }

    @Test
    fun `maskSecret hides prefix and suffix completely`() {
        assertEquals("<empty>", UrlRedactor.maskSecret(null))
        assertEquals("<empty>", UrlRedactor.maskSecret("   "))
        val masked = UrlRedactor.maskSecret("live_secret_999")
        assertEquals("***(15 chars)", masked)
        assertFalse(masked.contains("live"))
        assertFalse(masked.contains("999"))
    }
}
