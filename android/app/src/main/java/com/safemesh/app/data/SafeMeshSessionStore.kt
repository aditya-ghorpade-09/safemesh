package com.safemesh.app.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

data class AuthenticatedSession(
    val userId: String,
    val accessToken: String,
)

data class AuthSession(
    val userId: String,
    val email: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochSec: Long,
) {
    fun toAuthenticatedSession(): AuthenticatedSession =
        AuthenticatedSession(userId = userId, accessToken = accessToken)

    fun isExpiringSoon(nowEpochSec: Long, skewSeconds: Long = 60L): Boolean =
        nowEpochSec >= (expiresAtEpochSec - skewSeconds)
}

interface SecretCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(encoded: String): String?
}

/**
 * Encrypts sensitive session payloads at rest using an AES-256-GCM key stored
 * inside the Android Keystore (`AndroidKeyStore`).
 */
class AndroidKeystoreSecretCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : SecretCipher {

    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val dataB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        return "$VERSION_PREFIX:$ivB64:$dataB64"
    }

    override fun decrypt(encoded: String): String? {
        val parts = encoded.split(":")
        if (parts.size != 3 || parts[0] != VERSION_PREFIX) return null
        return runCatching {
            val iv = Base64.decode(parts[1], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[2], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "safemesh_session_aes_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val VERSION_PREFIX = "v1"
    }
}

interface DeviceStateStore {
    fun getAuthenticatedSession(): AuthenticatedSession?
    fun getAuthSession(): AuthSession? = null
    fun setAuthSession(session: AuthSession) {}
    fun savePendingFcmToken(token: String)
    fun getPendingFcmToken(): String?
    fun saveRegisteredDevice(deviceId: String, token: String)
    fun getRegisteredDeviceId(): String?
    fun getRegisteredFcmToken(): String?
    fun clearDeviceRegistration()
    fun clearSession()
}

/**
 * Stores Keystore-encrypted Supabase Auth session tokens (never passwords) alongside
 * device FCM registration metadata in private SharedPreferences.
 */
class SharedPrefsDeviceStateStore(
    context: Context,
    private val secretCipher: SecretCipher = AndroidKeystoreSecretCipher(),
) : DeviceStateStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getAuthenticatedSession(): AuthenticatedSession? =
        getAuthSession()?.toAuthenticatedSession()

    override fun getAuthSession(): AuthSession? {
        val encrypted = prefs.getString(KEY_ENCRYPTED_SESSION, null)?.trim().orEmpty()
        if (encrypted.isEmpty()) return null
        val decryptedJson = secretCipher.decrypt(encrypted) ?: run {
            clearSession()
            return null
        }
        return runCatching {
            val obj = JSONObject(decryptedJson)
            val userId = obj.optString("user_id", "").trim()
            val email = obj.optString("email", "").trim()
            val accessToken = obj.optString("access_token", "").trim()
            val refreshToken = obj.optString("refresh_token", "").trim()
            val expiresAt = obj.optLong("expires_at_epoch_sec", 0L)
            if (userId.isEmpty() || accessToken.isEmpty() || refreshToken.isEmpty()) {
                null
            } else {
                AuthSession(
                    userId = userId,
                    email = email,
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    expiresAtEpochSec = expiresAt,
                )
            }
        }.getOrNull()
    }

    override fun setAuthSession(session: AuthSession) {
        val payload = JSONObject().apply {
            put("user_id", session.userId.trim())
            put("email", session.email.trim())
            put("access_token", session.accessToken.trim())
            put("refresh_token", session.refreshToken.trim())
            put("expires_at_epoch_sec", session.expiresAtEpochSec)
        }.toString()

        val encrypted = secretCipher.encrypt(payload)
        prefs.edit()
            .putString(KEY_ENCRYPTED_SESSION, encrypted)
            .apply()
    }

    override fun savePendingFcmToken(token: String) {
        prefs.edit().putString(KEY_PENDING_TOKEN, token.trim()).apply()
    }

    override fun getPendingFcmToken(): String? =
        prefs.getString(KEY_PENDING_TOKEN, null)?.trim()?.takeIf { it.isNotEmpty() }

    override fun saveRegisteredDevice(deviceId: String, token: String) {
        prefs.edit()
            .putString(KEY_REGISTERED_DEVICE_ID, deviceId.trim())
            .putString(KEY_REGISTERED_FCM_TOKEN, token.trim())
            .putString(KEY_PENDING_TOKEN, token.trim())
            .apply()
    }

    override fun getRegisteredDeviceId(): String? =
        prefs.getString(KEY_REGISTERED_DEVICE_ID, null)?.trim()?.takeIf { it.isNotEmpty() }

    override fun getRegisteredFcmToken(): String? =
        prefs.getString(KEY_REGISTERED_FCM_TOKEN, null)?.trim()?.takeIf { it.isNotEmpty() }

    override fun clearDeviceRegistration() {
        prefs.edit()
            .remove(KEY_REGISTERED_DEVICE_ID)
            .remove(KEY_REGISTERED_FCM_TOKEN)
            .apply()
    }

    override fun clearSession() {
        prefs.edit()
            .remove(KEY_ENCRYPTED_SESSION)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "safemesh_device_state"
        const val KEY_ENCRYPTED_SESSION = "encrypted_auth_session"
        const val KEY_PENDING_TOKEN = "pending_fcm_token"
        const val KEY_REGISTERED_DEVICE_ID = "registered_device_id"
        const val KEY_REGISTERED_FCM_TOKEN = "registered_fcm_token"
    }
}
