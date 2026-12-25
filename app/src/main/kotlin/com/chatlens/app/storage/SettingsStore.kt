package com.chatlens.app.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.chatlens.core.ai.AiProviderConfig
import com.chatlens.core.ai.ChatPresets
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.ai.ModelCatalogHelper
import com.chatlens.core.ai.ProviderPresets
import com.chatlens.core.ai.RemoteModelInfo
import com.chatlens.core.capture.CaptureMode
import com.chatlens.core.capture.ScrollDirection
import com.chatlens.core.capture.ScrollSamplerConfig
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class ProviderProfile(
    val presetId: String,
    val baseUrl: String,
    val model: String,
    val apiKey: String,
    val apiKeyDecryptFailed: Boolean = false,
    val cachedModels: List<RemoteModelInfo> = emptyList(),
    val modelsFetchedAtMs: Long = 0L,
    val verifiedVisionModels: Set<String> = emptySet(),
)

data class BubbleAnchor(
    val snapRight: Boolean = false,
    val yFraction: Float = 0.28f,
)

sealed interface SettingsSaveResult {
    data object Saved : SettingsSaveResult
    data class EncryptFailed(val message: String) : SettingsSaveResult
}

data class AppSettings(
    val presetId: String = ProviderPresets.all.first().id,
    val baseUrl: String = ProviderPresets.all.first().baseUrl,
    val apiKey: String = "",
    val apiKeyDecryptFailed: Boolean = false,
    val model: String = ProviderPresets.all.first().defaultModel,
    val relationId: String = ChatPresets.defaultRelationId,
    val goalId: String = ChatPresets.defaultGoalId,
    val personaHint: String = "",
    val selectedReplyStyleIds: List<String> = ChatPresets.defaultReplyStyleIds,
    val repliesPerStyle: Int = ChatPresets.defaultRepliesPerStyle,
    val maxFrames: Int = ScrollSamplerConfig().maxFramesPerSession,
    val imageDetailMode: ImageDetailMode = ImageDetailMode.STANDARD,
    val autoSaveArchive: Boolean = true,
    val captureMode: CaptureMode = CaptureMode.MANUAL,
    val autoScrollDirection: ScrollDirection = ScrollDirection.DOWN,
    val timeoutSeconds: Long = 90L,
    val cropSensitiveBars: Boolean = true,
    val autoStopBubbleOnScreenOff: Boolean = true,
    val autoStopBubbleIdleMinutes: Int = 5,
    val autoCollapseAfterCopy: Boolean = false,
    val textOnlyRefine: Boolean = false,
) {
    fun toAiProviderConfig(): AiProviderConfig = AiProviderConfig(
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
        timeoutSeconds = timeoutSeconds,
        imageDetailMode = imageDetailMode,
    )
}

/**
 * Local settings store. API keys are encrypted with an Android Keystore AES-256-GCM key
 * (versioned `v1:` format with storage-key AAD) before persisting into private SharedPreferences,
 * isolated per provider preset. Seamlessly reads legacy unprefixed ciphertexts without AAD.
 */
class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private sealed interface DecryptResult {
        data class Success(val plainText: String) : DecryptResult
        data class Failed(val reason: String) : DecryptResult
    }

    fun load(): AppSettings {
        ensureTaxonomyMigratedV3()
        ensureCaptureModeMigratedV4()
        val defaultPreset = ProviderPresets.all.first()
        val activePresetId = prefs.getString(KEY_PRESET_ID, defaultPreset.id) ?: defaultPreset.id
        val profile = loadProviderProfile(activePresetId, allowLegacyFallback = true)
        return AppSettings(
            presetId = activePresetId,
            baseUrl = profile.baseUrl,
            apiKey = profile.apiKey,
            apiKeyDecryptFailed = profile.apiKeyDecryptFailed,
            model = profile.model,
            relationId = ChatPresets.relationById(prefs.getString(KEY_RELATION_ID, null)).id,
            goalId = ChatPresets.goalById(prefs.getString(KEY_GOAL_ID, null)).id,
            personaHint = prefs.getString(KEY_PERSONA, "").orEmpty(),
            selectedReplyStyleIds = loadReplyStyleIds(),
            repliesPerStyle = ChatPresets.normalizeRepliesPerStyle(
                prefs.getInt(KEY_REPLIES_PER_STYLE, ChatPresets.defaultRepliesPerStyle),
            ),
            maxFrames = prefs.getInt(KEY_MAX_FRAMES, 12).coerceIn(4, 20),
            imageDetailMode = ImageDetailMode.byId(prefs.getString(KEY_IMAGE_DETAIL_MODE, null)),
            autoSaveArchive = prefs.getBoolean(KEY_AUTO_SAVE_ARCHIVE, true),
            captureMode = CaptureMode.byId(prefs.getString(KEY_CAPTURE_MODE, null)),
            autoScrollDirection = ScrollDirection.byId(prefs.getString(KEY_AUTO_SCROLL_DIRECTION, null)),
            timeoutSeconds = prefs.getLong(KEY_TIMEOUT_SECONDS, 90L).coerceIn(30L, 180L),
            cropSensitiveBars = prefs.getBoolean(KEY_CROP_SENSITIVE_BARS, true),
            autoStopBubbleOnScreenOff = prefs.getBoolean(KEY_AUTO_STOP_BUBBLE_SCREEN_OFF, true),
            autoStopBubbleIdleMinutes = normalizeIdleStopMinutes(
                prefs.getInt(KEY_AUTO_STOP_BUBBLE_IDLE_MINUTES, DEFAULT_IDLE_STOP_MINUTES),
            ),
            autoCollapseAfterCopy = prefs.getBoolean(KEY_AUTO_COLLAPSE_AFTER_COPY, false),
            textOnlyRefine = prefs.getBoolean(KEY_TEXT_ONLY_REFINE, false),
        )
    }

    fun loadProviderProfile(
        presetId: String,
        allowLegacyFallback: Boolean = false,
    ): ProviderProfile {
        val preset = ProviderPresets.byId(presetId)
        val savedPresetId = prefs.getString(KEY_PRESET_ID, null)
        val canUseLegacy = allowLegacyFallback || savedPresetId == presetId

        val baseUrl = prefs.getString(providerBaseUrlKey(presetId), null)
            ?: (if (canUseLegacy) prefs.getString(KEY_BASE_URL, null) else null)
            ?: preset.baseUrl

        val model = prefs.getString(providerModelKey(presetId), null)
            ?: (if (canUseLegacy) prefs.getString(KEY_MODEL, null) else null)
            ?: preset.defaultModel

        val providerKeyName = providerApiKeyKey(presetId)
        val perProviderEnc = prefs.getString(providerKeyName, null)?.takeIf { it.isNotBlank() }
        val legacyEnc = if (canUseLegacy) {
            prefs.getString(KEY_API_KEY_ENC, null)?.takeIf { it.isNotBlank() }
        } else {
            null
        }

        val decryptResult = when {
            perProviderEnc != null -> decrypt(perProviderEnc, providerKeyName)
            legacyEnc != null -> decrypt(legacyEnc, KEY_API_KEY_ENC)
            else -> null
        }

        val decryptedKey = (decryptResult as? DecryptResult.Success)?.plainText.orEmpty()
        val apiKeyDecryptFailed = decryptResult is DecryptResult.Failed

        val cachedModels = ModelCatalogHelper.decodeCache(prefs.getString(providerModelsCacheKey(presetId), null))
        val fetchedAtMs = prefs.getLong(providerModelsFetchedAtKey(presetId), 0L)
        val verifiedVisionModels = loadVerifiedVisionModels(presetId)

        return ProviderProfile(
            presetId = presetId,
            baseUrl = baseUrl,
            model = model,
            apiKey = decryptedKey,
            apiKeyDecryptFailed = apiKeyDecryptFailed,
            cachedModels = cachedModels,
            modelsFetchedAtMs = fetchedAtMs,
            verifiedVisionModels = verifiedVisionModels,
        )
    }

    fun loadCachedConfiguredProviderIdsOrNull(): Set<String>? = synchronized(providerCacheLock) {
        cachedConfiguredProviderIds
    }

    fun invalidateProviderStatusCache() {
        synchronized(providerCacheLock) {
            cachedConfiguredProviderIds = null
            cachedFailedProviderIds = null
        }
    }

    fun configuredProviderIds(): Set<String> {
        synchronized(providerCacheLock) {
            cachedConfiguredProviderIds?.let { return it }
        }
        val savedActiveId = prefs.getString(KEY_PRESET_ID, null)
        val legacyEnc = prefs.getString(KEY_API_KEY_ENC, null)?.takeIf { it.isNotBlank() }
        val configured = LinkedHashSet<String>()
        val failed = LinkedHashSet<String>()
        for (preset in ProviderPresets.all) {
            val providerKeyName = providerApiKeyKey(preset.id)
            val perProviderEnc = prefs.getString(providerKeyName, null)?.takeIf { it.isNotBlank() }
            val result = when {
                perProviderEnc != null -> decrypt(perProviderEnc, providerKeyName)
                legacyEnc != null && savedActiveId == preset.id -> decrypt(legacyEnc, KEY_API_KEY_ENC)
                else -> null
            }
            when {
                result is DecryptResult.Success && result.plainText.isNotBlank() -> configured.add(preset.id)
                result is DecryptResult.Failed -> failed.add(preset.id)
            }
        }
        synchronized(providerCacheLock) {
            cachedConfiguredProviderIds = configured
            cachedFailedProviderIds = failed
        }
        return configured
    }

    fun failedProviderIds(): Set<String> {
        synchronized(providerCacheLock) {
            cachedFailedProviderIds?.let { return it }
        }
        configuredProviderIds()
        return synchronized(providerCacheLock) { cachedFailedProviderIds.orEmpty() }
    }

    /**
     * Persists settings. Never removes an existing encrypted API key when the caller marks
     * [preserveExistingKey], when [settings.apiKeyDecryptFailed] is true, or when the stored
     * ciphertext cannot currently be decrypted — unless [clearApiKeyExplicitly] is true.
     * Never falls back to plaintext storage if Keystore encryption fails.
     */
    fun save(
        settings: AppSettings,
        clearApiKeyExplicitly: Boolean = false,
        preserveExistingKey: Boolean = settings.apiKeyDecryptFailed,
    ): SettingsSaveResult {
        val trimmedBaseUrl = settings.baseUrl.trim()
        val trimmedModel = settings.model.trim()
        val trimmedKey = settings.apiKey.trim()
        val providerKeyName = providerApiKeyKey(settings.presetId)
        val previousActiveId = prefs.getString(KEY_PRESET_ID, null)

        val editor = prefs.edit()
            .putString(KEY_PRESET_ID, settings.presetId)
            .putString(KEY_BASE_URL, trimmedBaseUrl)
            .putString(KEY_MODEL, trimmedModel)
            .putString(providerBaseUrlKey(settings.presetId), trimmedBaseUrl)
            .putString(providerModelKey(settings.presetId), trimmedModel)
            .putString(KEY_RELATION_ID, ChatPresets.relationById(settings.relationId).id)
            .putString(KEY_GOAL_ID, ChatPresets.goalById(settings.goalId).id)
            .putString(KEY_PERSONA, settings.personaHint.trim())
            .putString(KEY_REPLY_STYLE_IDS, settings.selectedReplyStyleIds.distinct().joinToString(","))
            .putBoolean(KEY_TAXONOMY_MIGRATED_V3, true)
            .putInt(KEY_REPLIES_PER_STYLE, ChatPresets.normalizeRepliesPerStyle(settings.repliesPerStyle))
            .putInt(KEY_MAX_FRAMES, settings.maxFrames.coerceIn(4, 20))
            .putString(KEY_IMAGE_DETAIL_MODE, settings.imageDetailMode.id)
            .putBoolean(KEY_AUTO_SAVE_ARCHIVE, settings.autoSaveArchive)
            .putString(KEY_CAPTURE_MODE, settings.captureMode.id)
            .putString(KEY_AUTO_SCROLL_DIRECTION, settings.autoScrollDirection.id)
            .putLong(KEY_TIMEOUT_SECONDS, settings.timeoutSeconds.coerceIn(30L, 180L))
            .putBoolean(KEY_CROP_SENSITIVE_BARS, settings.cropSensitiveBars)
            .putBoolean(KEY_AUTO_STOP_BUBBLE_SCREEN_OFF, settings.autoStopBubbleOnScreenOff)
            .putInt(KEY_AUTO_STOP_BUBBLE_IDLE_MINUTES, normalizeIdleStopMinutes(settings.autoStopBubbleIdleMinutes))
            .putBoolean(KEY_CAPTURE_MODE_MANUAL_MIGRATED_V4, true)

        if (trimmedKey.isNotEmpty()) {
            val encryptedResult = runCatching {
                val perProviderCipher = encrypt(trimmedKey, providerKeyName)
                val legacyCipher = encrypt(trimmedKey, KEY_API_KEY_ENC)
                perProviderCipher to legacyCipher
            }
            val encryptedPair = encryptedResult.getOrNull()
            if (encryptedPair == null) {
                // Persist non-sensitive fields without touching existing ciphertext or storing plaintext.
                editor.apply()
                return SettingsSaveResult.EncryptFailed("本机密钥库加密失败，已保留原有 API Key 密文，未明文保存。")
            }
            editor.putString(providerKeyName, encryptedPair.first)
            editor.putString(KEY_API_KEY_ENC, encryptedPair.second)
        } else if (clearApiKeyExplicitly) {
            editor.remove(providerKeyName)
            if (previousActiveId == null || previousActiveId == settings.presetId) {
                editor.remove(KEY_API_KEY_ENC)
            }
        } else if (preserveExistingKey || hasUndecryptableStoredKey(settings.presetId, previousActiveId)) {
            // Defense in depth: never erase existing ciphertext if decryption failed or caller requested preservation.
        } else {
            editor.remove(providerKeyName)
            if (previousActiveId == null || previousActiveId == settings.presetId) {
                editor.remove(KEY_API_KEY_ENC)
            }
        }

        editor.apply()
        invalidateProviderStatusCache()
        return SettingsSaveResult.Saved
    }

    private fun hasUndecryptableStoredKey(presetId: String, savedActiveId: String?): Boolean {
        val providerKeyName = providerApiKeyKey(presetId)
        val perProviderEnc = prefs.getString(providerKeyName, null)?.takeIf { it.isNotBlank() }
        if (perProviderEnc != null) {
            return decrypt(perProviderEnc, providerKeyName) is DecryptResult.Failed
        }
        if (savedActiveId == presetId) {
            val legacyEnc = prefs.getString(KEY_API_KEY_ENC, null)?.takeIf { it.isNotBlank() }
            if (legacyEnc != null) {
                return decrypt(legacyEnc, KEY_API_KEY_ENC) is DecryptResult.Failed
            }
        }
        return false
    }

    fun saveCachedModels(
        presetId: String,
        models: List<RemoteModelInfo>,
        fetchedAtMs: Long = System.currentTimeMillis(),
    ) {
        prefs.edit()
            .putString(providerModelsCacheKey(presetId), ModelCatalogHelper.encodeCache(models))
            .putLong(providerModelsFetchedAtKey(presetId), fetchedAtMs)
            .apply()
    }

    fun clearCachedModels(presetId: String) {
        prefs.edit()
            .remove(providerModelsCacheKey(presetId))
            .remove(providerModelsFetchedAtKey(presetId))
            .apply()
    }

    fun loadVerifiedVisionModels(presetId: String): Set<String> {
        val raw = prefs.getStringSet(providerVerifiedVisionKey(presetId), emptySet()).orEmpty()
        return raw.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun markVisionModelVerified(presetId: String, modelId: String): Set<String> {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return loadVerifiedVisionModels(presetId)
        val existing = loadVerifiedVisionModels(presetId)
        val updated = LinkedHashSet<String>()
        for (item in existing) {
            if (!item.equals(trimmed, ignoreCase = true)) {
                updated.add(item)
            }
        }
        updated.add(trimmed)
        prefs.edit()
            .putStringSet(providerVerifiedVisionKey(presetId), updated)
            .apply()
        return updated
    }

    fun saveRelationId(id: String) {
        prefs.edit()
            .putString(KEY_RELATION_ID, ChatPresets.relationById(id).id)
            .putBoolean(KEY_TAXONOMY_MIGRATED_V3, true)
            .apply()
    }

    fun saveGoalId(id: String) {
        prefs.edit()
            .putString(KEY_GOAL_ID, ChatPresets.goalById(id).id)
            .putBoolean(KEY_TAXONOMY_MIGRATED_V3, true)
            .apply()
    }

    fun savePersonaHint(personaHint: String) {
        prefs.edit().putString(KEY_PERSONA, personaHint.trim()).apply()
    }

    fun loadReplyStyleIds(): List<String> {
        ensureTaxonomyMigratedV3()
        val migrated = prefs.getBoolean(KEY_STYLE_DEFAULT_MIGRATED_V2, false)
        if (!prefs.contains(KEY_REPLY_STYLE_IDS)) {
            if (!migrated) {
                prefs.edit().putBoolean(KEY_STYLE_DEFAULT_MIGRATED_V2, true).apply()
            }
            return ChatPresets.defaultReplyStyleIds
        }
        val raw = prefs.getString(KEY_REPLY_STYLE_IDS, "").orEmpty()
        val loaded = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (!migrated) {
            val loadedSet = loaded.toSet()
            val legacyDefaults = setOf(
                setOf("polite", "concise", "buffer"),
                setOf("chill", "concise", "buffer"),
            )
            if (loadedSet in legacyDefaults) {
                prefs.edit()
                    .putString(KEY_REPLY_STYLE_IDS, ChatPresets.defaultReplyStyleIds.joinToString(","))
                    .putBoolean(KEY_STYLE_DEFAULT_MIGRATED_V2, true)
                    .apply()
                return ChatPresets.defaultReplyStyleIds
            }
            prefs.edit().putBoolean(KEY_STYLE_DEFAULT_MIGRATED_V2, true).apply()
        }
        return loaded
    }

    private fun ensureTaxonomyMigratedV3() {
        if (prefs.getBoolean(KEY_TAXONOMY_MIGRATED_V3, false)) return
        val editor = prefs.edit()
        if (prefs.contains(KEY_REPLY_STYLE_IDS)) {
            val raw = prefs.getString(KEY_REPLY_STYLE_IDS, "").orEmpty()
            val savedStyles = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val savedGoal = prefs.getString(KEY_GOAL_ID, null)
            val (migratedStyles, migratedGoal) = ChatPresets.migrateLegacyStyleIds(savedStyles, savedGoal)
            editor.putString(KEY_REPLY_STYLE_IDS, migratedStyles.joinToString(","))
            editor.putString(KEY_GOAL_ID, migratedGoal)
        }
        editor.putBoolean(KEY_TAXONOMY_MIGRATED_V3, true).apply()
    }

    fun saveReplyStyleIds(ids: List<String>) {
        prefs.edit()
            .putString(KEY_REPLY_STYLE_IDS, ids.distinct().joinToString(","))
            .putBoolean(KEY_STYLE_DEFAULT_MIGRATED_V2, true)
            .putBoolean(KEY_TAXONOMY_MIGRATED_V3, true)
            .apply()
    }

    fun saveRepliesPerStyle(n: Int) {
        prefs.edit()
            .putInt(KEY_REPLIES_PER_STYLE, ChatPresets.normalizeRepliesPerStyle(n))
            .apply()
    }

    fun loadLastUpdateCheckAtMs(): Long = prefs.getLong(KEY_LAST_UPDATE_CHECK_AT, 0L)

    fun saveLastUpdateCheckAtMs(timestampMs: Long) {
        prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_AT, timestampMs).apply()
    }

    fun saveCapturePrefs(maxFrames: Int, imageDetailMode: ImageDetailMode) {
        prefs.edit()
            .putInt(KEY_MAX_FRAMES, maxFrames.coerceIn(4, 20))
            .putString(KEY_IMAGE_DETAIL_MODE, imageDetailMode.id)
            .apply()
    }

    fun saveAutoSaveArchive(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_AUTO_SAVE_ARCHIVE, enabled)
            .apply()
    }

    fun saveCropSensitiveBars(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_CROP_SENSITIVE_BARS, enabled)
            .apply()
    }

    private fun ensureCaptureModeMigratedV4() {
        if (prefs.getBoolean(KEY_CAPTURE_MODE_MANUAL_MIGRATED_V4, false)) return
        prefs.edit()
            .putString(KEY_CAPTURE_MODE, CaptureMode.MANUAL.id)
            .putBoolean(KEY_CAPTURE_MODE_MANUAL_MIGRATED_V4, true)
            .apply()
    }

    private fun normalizeIdleStopMinutes(minutes: Int): Int =
        if (minutes in ALLOWED_IDLE_STOP_MINUTES) minutes else DEFAULT_IDLE_STOP_MINUTES

    fun saveCaptureMode(mode: CaptureMode) {
        prefs.edit()
            .putString(KEY_CAPTURE_MODE, mode.id)
            .putBoolean(KEY_CAPTURE_MODE_MANUAL_MIGRATED_V4, true)
            .apply()
    }

    fun saveAutoStopBubbleOnScreenOff(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_AUTO_STOP_BUBBLE_SCREEN_OFF, enabled)
            .apply()
    }

    fun saveAutoStopBubbleIdleMinutes(minutes: Int) {
        prefs.edit()
            .putInt(KEY_AUTO_STOP_BUBBLE_IDLE_MINUTES, normalizeIdleStopMinutes(minutes))
            .apply()
    }

    fun saveAutoCollapseAfterCopy(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_AUTO_COLLAPSE_AFTER_COPY, enabled)
            .apply()
    }

    fun saveTextOnlyRefine(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_TEXT_ONLY_REFINE, enabled)
            .apply()
    }

    fun saveAutoScrollDirection(direction: ScrollDirection) {
        prefs.edit()
            .putString(KEY_AUTO_SCROLL_DIRECTION, direction.id)
            .apply()
    }

    fun saveTimeoutSeconds(timeoutSeconds: Long) {
        prefs.edit()
            .putLong(KEY_TIMEOUT_SECONDS, timeoutSeconds.coerceIn(30L, 180L))
            .apply()
    }

    fun loadBubbleAnchor(): BubbleAnchor = BubbleAnchor(
        snapRight = prefs.getBoolean(KEY_BUBBLE_SNAP_RIGHT, false),
        yFraction = prefs.getFloat(KEY_BUBBLE_Y_FRACTION, 0.28f).coerceIn(0.05f, 0.85f),
    )

    fun saveBubbleAnchor(anchor: BubbleAnchor) {
        prefs.edit()
            .putBoolean(KEY_BUBBLE_SNAP_RIGHT, anchor.snapRight)
            .putFloat(KEY_BUBBLE_Y_FRACTION, anchor.yFraction.coerceIn(0.05f, 0.85f))
            .apply()
    }

    private fun providerBaseUrlKey(presetId: String) = "${KEY_PROVIDER_BASE_URL_PREFIX}$presetId"
    private fun providerModelKey(presetId: String) = "${KEY_PROVIDER_MODEL_PREFIX}$presetId"
    private fun providerApiKeyKey(presetId: String) = "${KEY_PROVIDER_API_KEY_ENC_PREFIX}$presetId"
    private fun providerModelsCacheKey(presetId: String) = "${KEY_PROVIDER_MODELS_CACHE_PREFIX}$presetId"
    private fun providerModelsFetchedAtKey(presetId: String) = "${KEY_PROVIDER_MODELS_FETCHED_AT_PREFIX}$presetId"
    private fun providerVerifiedVisionKey(presetId: String) = "${KEY_PROVIDER_VERIFIED_VISION_PREFIX}$presetId"

    private fun getOrCreateKey(): SecretKey = synchronized(keystoreLock) {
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

    private fun encrypt(plainText: String, aadKey: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(aadKey.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + cipherBytes.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
        return CIPHERTEXT_PREFIX_V1 + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String, aadKey: String): DecryptResult {
        if (encoded.isBlank()) return DecryptResult.Failed("empty")
        val useV1 = encoded.startsWith(CIPHERTEXT_PREFIX_V1)
        val payload = if (useV1) encoded.substring(CIPHERTEXT_PREFIX_V1.length) else encoded
        if (payload.isBlank()) return DecryptResult.Failed("empty_payload")

        return runCatching {
            val combined = Base64.decode(payload, Base64.NO_WRAP)
            if (combined.size < 1 + MIN_IV_BYTES + GCM_TAG_BYTES) {
                return DecryptResult.Failed("truncated")
            }
            val ivLen = combined[0].toInt() and 0xFF
            if (ivLen !in MIN_IV_BYTES..MAX_IV_BYTES) {
                return DecryptResult.Failed("invalid_iv_length")
            }
            val cipherStart = 1 + ivLen
            if (combined.size < cipherStart + GCM_TAG_BYTES) {
                return DecryptResult.Failed("truncated_ciphertext")
            }
            val iv = combined.copyOfRange(1, cipherStart)
            val cipherBytes = combined.copyOfRange(cipherStart, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            if (useV1) {
                cipher.updateAAD(aadKey.toByteArray(Charsets.UTF_8))
            }
            val plainText = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
            DecryptResult.Success(plainText)
        }.getOrElse { err ->
            DecryptResult.Failed(err.javaClass.simpleName)
        }
    }

    companion object {
        private const val PREFS_NAME = "chatlens_settings"
        private const val KEY_PRESET_ID = "preset_id"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_API_KEY_ENC = "api_key_enc"
        private const val KEY_MODEL = "model"
        private const val KEY_RELATION_ID = "relation_id"
        private const val KEY_GOAL_ID = "goal_id"
        private const val KEY_PERSONA = "persona_hint"
        private const val KEY_REPLY_STYLE_IDS = "reply_style_ids"
        private const val KEY_REPLIES_PER_STYLE = "replies_per_style"
        private const val KEY_STYLE_DEFAULT_MIGRATED_V2 = "style_default_migrated_v2"
        private const val KEY_TAXONOMY_MIGRATED_V3 = "taxonomy_migrated_v3"
        private const val KEY_CAPTURE_MODE_MANUAL_MIGRATED_V4 = "capture_mode_manual_migrated_v4"
        private const val KEY_MAX_FRAMES = "max_frames"
        private const val KEY_IMAGE_DETAIL_MODE = "image_detail_mode"
        private const val KEY_AUTO_SAVE_ARCHIVE = "auto_save_archive"
        private const val KEY_CROP_SENSITIVE_BARS = "crop_sensitive_bars"
        private const val KEY_CAPTURE_MODE = "capture_mode"
        private const val KEY_AUTO_SCROLL_DIRECTION = "auto_scroll_direction"
        private const val KEY_AUTO_STOP_BUBBLE_SCREEN_OFF = "auto_stop_bubble_screen_off"
        private const val KEY_AUTO_STOP_BUBBLE_IDLE_MINUTES = "auto_stop_bubble_idle_minutes"
        private const val KEY_AUTO_COLLAPSE_AFTER_COPY = "auto_collapse_after_copy"
        private const val KEY_TEXT_ONLY_REFINE = "text_only_refine"
        private const val DEFAULT_IDLE_STOP_MINUTES = 5
        val ALLOWED_IDLE_STOP_MINUTES = listOf(3, 5, 10, 0)
        private const val KEY_TIMEOUT_SECONDS = "timeout_seconds"
        private const val KEY_LAST_UPDATE_CHECK_AT = "last_update_check_at"

        private const val KEY_PROVIDER_BASE_URL_PREFIX = "provider_base_url_"
        private const val KEY_PROVIDER_MODEL_PREFIX = "provider_model_"
        private const val KEY_PROVIDER_API_KEY_ENC_PREFIX = "provider_api_key_enc_"
        private const val KEY_PROVIDER_MODELS_CACHE_PREFIX = "provider_models_cache_"
        private const val KEY_PROVIDER_MODELS_FETCHED_AT_PREFIX = "provider_models_fetched_at_"
        private const val KEY_PROVIDER_VERIFIED_VISION_PREFIX = "provider_verified_vision_"

        private const val KEY_BUBBLE_SNAP_RIGHT = "bubble_snap_right"
        private const val KEY_BUBBLE_Y_FRACTION = "bubble_y_fraction"

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "chatlens_api_key_aes"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val CIPHERTEXT_PREFIX_V1 = "v1:"
        private const val MIN_IV_BYTES = 12
        private const val MAX_IV_BYTES = 16
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16

        private val keystoreLock = Any()
        private val providerCacheLock = Any()
        private var cachedConfiguredProviderIds: Set<String>? = null
        private var cachedFailedProviderIds: Set<String>? = null
    }
}
