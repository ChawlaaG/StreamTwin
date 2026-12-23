package com.streamtwin.data.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class StreamTwinSecurePrefs @Inject constructor(
    @ApplicationContext context: Context
) {
    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val sharedPrefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "streamtwin_secure_prefs",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    private val secureRandom = SecureRandom()

    fun saveAccessToken(token: String) {
        sharedPrefs.edit().putString("ACCESS_TOKEN", token).apply()
    }

    fun getAccessToken(): String? {
        return sharedPrefs.getString("ACCESS_TOKEN", null)
    }

    fun saveStreamKey(key: String) {
        sharedPrefs.edit().putString("STREAM_KEY", key).apply()
    }

    fun getStreamKey(): String? {
        return sharedPrefs.getString("STREAM_KEY", null)
    }

    /**
     * Generates a 32-byte CSPRNG anti-CSRF OAuth `state` token and persists it
     * for single-use verification when the OAuth callback arrives.
     */
    fun generateAndSaveOAuthState(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        val state = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        sharedPrefs.edit().putString("OAUTH_STATE", state).apply()
        return state
    }

    /**
     * Validates an incoming OAuth `state` parameter against the stored CSPRNG state
     * using constant-time comparison and clears the stored state immediately.
     */
    fun consumeAndVerifyOAuthState(incomingState: String?): Boolean {
        val expected = sharedPrefs.getString("OAUTH_STATE", null)
        sharedPrefs.edit().remove("OAUTH_STATE").apply()
        if (expected.isNullOrBlank() || incomingState.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            incomingState.toByteArray(Charsets.UTF_8)
        )
    }

    fun clearAll() {
        sharedPrefs.edit().clear().apply()
    }
}
