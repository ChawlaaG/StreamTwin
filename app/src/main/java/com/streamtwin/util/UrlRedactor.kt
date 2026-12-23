package com.streamtwin.util

import java.net.URI

/**
 * Redacts sensitive RTMP stream keys and secrets from diagnostic logs.
 */
object UrlRedactor {

    /**
     * Returns only scheme and host/port (e.g. `rtmps://live.twitch.tv:443/<redacted>`),
     * stripping path segments and stream keys.
     */
    fun redactRtmpUrl(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return "<empty>"
        return try {
            val uri = URI(rawUrl.trim())
            val scheme = uri.scheme
            val authority = uri.rawAuthority
            if (!scheme.isNullOrBlank() && !authority.isNullOrBlank()) {
                "$scheme://$authority/***"
            } else {
                "<redacted-url>"
            }
        } catch (_: Exception) {
            "<redacted-url>"
        }
    }

    /**
     * Masks a token or key without exposing any prefix or suffix characters.
     */
    fun maskSecret(secret: String?): String {
        if (secret.isNullOrBlank()) return "<empty>"
        return "***(${secret.length} chars)"
    }
}
