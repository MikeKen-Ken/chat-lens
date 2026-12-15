package com.chatlens.app.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.chatlens.core.ai.AiProviderConfig
import com.chatlens.core.ai.ProviderPresets
import com.chatlens.core.capture.ScrollSamplerConfig
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AppSettings(
    val presetId: String = ProviderPresets.all.first().id,
    val baseUrl: String = ProviderPresets.all.first().baseUrl,
    val apiKey: String = "",
    val model: String = ProviderPresets.all.first().defaultModel,
    val personaHint: String = "",
    val maxFrames: Int = ScrollSamplerConfig().maxFramesPerSession,
) {
    fun toAiProviderConfig(): AiProviderConfig = AiProviderConfig(
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
    )
}

/**
 * Local settings store. API keys are encrypted with an Android Keystore AES-GCM key
 * before persisting into private SharedPreferences.
 */
class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val defaultPreset = ProviderPresets.all.first()
        val encryptedKey = prefs.getString(KEY_API_KEY_ENC, null)
        val decryptedKey = encryptedKey?.let { decrypt(it) }.orEmpty()
        return AppSettings(
            presetId = prefs.getString(KEY_PRESET_ID, defaultPreset.id) ?: defaultPreset.id,
            baseUrl = prefs.getString(KEY_BASE_URL, defaultPreset.baseUrl) ?: defaultPreset.baseUrl,
            apiKey = decryptedKey,
            model = prefs.getString(KEY_MODEL, defaultPreset.defaultModel) ?: defaultPreset.defaultModel,
            personaHint = prefs.getString(KEY_PERSONA, "").orEmpty(),
            maxFrames = prefs.getInt(KEY_MAX_FRAMES, 12).coerceIn(4, 20),
        )
    }

    fun save(settings: AppSettings) {
        val editor = prefs.edit()
            .putString(KEY_PRESET_ID, settings.presetId)
            .putString(KEY_BASE_URL, settings.baseUrl.trim())
            .putString(KEY_MODEL, settings.model.trim())
            .putString(KEY_PERSONA, settings.personaHint.trim())
            .putInt(KEY_MAX_FRAMES, settings.maxFrames.coerceIn(4, 20))

        if (settings.apiKey.isBlank()) {
            editor.remove(KEY_API_KEY_ENC)
        } else {
            editor.putString(KEY_API_KEY_ENC, encrypt(settings.apiKey.trim()))
        }
        editor.apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + cipherBytes.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String = runCatching {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val ivLen = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val cipherBytes = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }.getOrDefault("")

    companion object {
        private const val PREFS_NAME = "chatlens_settings"
        private const val KEY_PRESET_ID = "preset_id"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_API_KEY_ENC = "api_key_enc"
        private const val KEY_MODEL = "model"
        private const val KEY_PERSONA = "persona_hint"
        private const val KEY_MAX_FRAMES = "max_frames"

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "chatlens_api_key_aes"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
