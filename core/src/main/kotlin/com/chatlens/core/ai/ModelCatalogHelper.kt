package com.chatlens.core.ai

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Parses OpenAI-compatible `/models` responses, classifies vision capabilities,
 * prioritizes recommended/multimodal chat models, and handles local cache serialization.
 */
object ModelCatalogHelper {

    const val MAX_MODELS = 2000
    const val MAX_FIELD_LENGTH = 128
    private const val MAX_RAW_RESPONSE_CHARS = 2 * 1024 * 1024
    private const val MAX_RAW_ITEMS_SCANNED = 5000

    private val json = Json { ignoreUnknownKeys = true }

    private val nonChatTokens = listOf(
        "embedding",
        "embed-",
        "-embed",
        "bge-",
        "rerank",
        "whisper",
        "tts-",
        "-tts",
        "dall-e",
        "moderation",
        "transcribe",
        "speech",
        "realtime",
        "audio-preview",
        "-audio",
        "sora",
        "veo",
        "imagen",
        "flux",
        "stable-diffusion",
        "sdxl",
        "kolors",
        "cogvideo",
        "wanx",
        "midjourney",
        "text-davinci",
        "text-curie",
        "text-babbage",
        "text-ada",
        "code-davinci",
        "omni-moderation",
    )

    private val likelyVisionPatterns = listOf(
        Regex("""(^|[-_/])vl($|[-_/0-9])"""),
        Regex("""vision"""),
        Regex("""multimodal"""),
        Regex("""(chat)?gpt[-_.]?4o"""),
        Regex("""gpt[-_.]?4\.[15]"""),
        Regex("""gpt[-_.]?([5-9]|\d{2})"""),
        Regex("""(^|[^a-z0-9])o[3-9]($|[^a-z0-9])"""),
        Regex("""gemini"""),
        Regex("""claude[-_.]?[3-9]"""),
        Regex("""claude[-_.]?(sonnet|opus|haiku)[-_.]?[3-9]"""),
        Regex("""glm[-_.]?[4-9](\.\d+)?v"""),
        Regex("""pixtral"""),
        Regex("""internvl"""),
        Regex("""minicpm[-_.]?v"""),
        Regex("""llama[-_.]?3\.2[-_.]?(11|90)b"""),
        Regex("""llama[-_.]?[4-9]"""),
        Regex("""grok[-_.]?2[-_.]?vision"""),
        Regex("""grok[-_.]?[3-9]"""),
        Regex("""step[-_.]?[1-9][vo]"""),
        Regex("""kimi[-_.]?latest"""),
        Regex("""kimi[-_.]?k2\.5"""),
        Regex("""qvq"""),
        Regex("""qwen[\d.]*[-_.]?(omni|vl)"""),
    )

    private val doubaoSeedVisionPattern = Regex("""seed[-_.]?(1[-_.]?[6-9]|[2-9])""")

    private val unlikelyVisionPatterns = listOf(
        Regex("""gpt-3\.5"""),
        Regex("""deepseek-(chat|reasoner|coder|r1|v2|v3)"""),
        Regex("""qwen[\d.]*-(turbo|plus|max|long|coder|math)"""),
        Regex("""glm-4-(air|flash|plus|long)"""),
        Regex("""moonshot-v1-(8k|32k|128k)$"""),
        Regex("""(^|[-_/])text-"""),
    )

    fun parseModelsResponse(
        responseBody: String,
        recommendedModelIds: List<String> = emptyList(),
        verifiedVisionModelIds: Set<String> = emptySet(),
    ): List<RemoteModelInfo> {
        if (responseBody.length > MAX_RAW_RESPONSE_CHARS) {
            throw IllegalArgumentException("模型列表响应体积超过安全上限。")
        }
        val root = runCatching { json.parseToJsonElement(responseBody) }.getOrNull()
            ?: throw IllegalArgumentException("模型列表响应不是合法 JSON。")

        val array: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> {
                root["data"] as? JsonArray
                    ?: root["models"] as? JsonArray
                    ?: throw IllegalArgumentException("模型列表响应缺少 data 或 models 数组。")
            }
            else -> throw IllegalArgumentException("无法识别的模型列表响应格式。")
        }

        val deduped = LinkedHashMap<String, RemoteModelInfo>()
        val limit = minOf(array.size, MAX_RAW_ITEMS_SCANNED)
        for (i in 0 until limit) {
            val parsed = parseSingleModel(array[i]) ?: continue
            val existing = deduped[parsed.id]
            if (existing == null) {
                if (deduped.size >= MAX_MODELS) break
                deduped[parsed.id] = parsed
            } else if (parsed.visionSupport.ordinal < existing.visionSupport.ordinal) {
                deduped[parsed.id] = parsed
            }
        }
        val enriched = applyVerifiedVisionModels(deduped.values.toList(), verifiedVisionModelIds)
        return sortModels(enriched, recommendedModelIds, verifiedVisionModelIds)
    }

    fun classifyModelId(
        modelId: String,
        recommendedModelIds: List<String> = emptyList(),
        verifiedVisionModelIds: Set<String> = emptySet(),
    ): RemoteModelInfo {
        val normalizedId = normalizeModelId(modelId)
        val isVerified = verifiedVisionModelIds.any { it.equals(normalizedId, ignoreCase = true) }
        val isChat = isVerified || isLikelyChatModel(normalizedId)
        val vision = when {
            isVerified -> VisionSupport.CONFIRMED
            !isChat -> VisionSupport.UNLIKELY
            recommendedModelIds.any { it.equals(normalizedId, ignoreCase = true) } -> VisionSupport.CONFIRMED
            else -> inferVisionFromId(normalizedId)
        }
        return RemoteModelInfo(
            id = normalizedId,
            visionSupport = vision,
            isChatCandidate = isChat,
        )
    }

    /**
     * Re-evaluates cached models against updated vision heuristics (promoting previously UNKNOWN
     * entries when newer patterns recognize them) and overlays locally probe-verified models.
     */
    fun applyVerifiedAndUpdatedRules(
        models: List<RemoteModelInfo>,
        verifiedVisionModelIds: Set<String> = emptySet(),
    ): List<RemoteModelInfo> {
        val verifiedSet = verifiedVisionModelIds.map { normalizeModelId(it).lowercase() }.toSet()
        return models.map { item ->
            val key = normalizeModelId(item.id).lowercase()
            when {
                key in verifiedSet -> item.copy(
                    visionSupport = VisionSupport.CONFIRMED,
                    isChatCandidate = true,
                )
                item.isChatCandidate && item.visionSupport == VisionSupport.UNKNOWN -> {
                    val inferred = inferVisionFromId(item.id)
                    if (inferred != VisionSupport.UNKNOWN) {
                        item.copy(visionSupport = inferred)
                    } else {
                        item
                    }
                }
                else -> item
            }
        }
    }

    fun applyVerifiedVisionModels(
        models: List<RemoteModelInfo>,
        verifiedVisionModelIds: Set<String>,
    ): List<RemoteModelInfo> {
        if (verifiedVisionModelIds.isEmpty()) return models
        val verifiedSet = verifiedVisionModelIds.map { normalizeModelId(it).lowercase() }.toSet()
        return models.map { item ->
            if (normalizeModelId(item.id).lowercase() in verifiedSet) {
                item.copy(visionSupport = VisionSupport.CONFIRMED, isChatCandidate = true)
            } else {
                item
            }
        }
    }

    fun sortModels(
        models: List<RemoteModelInfo>,
        recommendedModelIds: List<String> = emptyList(),
        verifiedVisionModelIds: Set<String> = emptySet(),
    ): List<RemoteModelInfo> {
        val recIndexMap = recommendedModelIds
            .mapIndexed { idx, id -> id.lowercase() to idx }
            .toMap()
        val verifiedSet = verifiedVisionModelIds.map { normalizeModelId(it).lowercase() }.toSet()

        return models.sortedWith(
            compareBy<RemoteModelInfo>(
                { normalizeModelId(it.id).lowercase() !in verifiedSet },
                { recIndexMap[it.id.lowercase()] ?: Int.MAX_VALUE },
                { !it.isChatCandidate },
                { it.visionSupport.ordinal },
                { it.id.lowercase() },
            ),
        )
    }

    fun pickBestDefaultModel(
        models: List<RemoteModelInfo>,
        recommendedModelIds: List<String> = emptyList(),
        verifiedVisionModelIds: Set<String> = emptySet(),
    ): String? {
        val sorted = sortModels(models, recommendedModelIds, verifiedVisionModelIds)
        return sorted.firstOrNull { it.isChatCandidate && it.isVisionCandidate }?.id
            ?: sorted.firstOrNull { it.isChatCandidate }?.id
            ?: sorted.firstOrNull()?.id
    }

    fun encodeCache(models: List<RemoteModelInfo>): String {
        val sanitized = models.asSequence()
            .mapNotNull(::sanitizeModelEntry)
            .take(MAX_MODELS)
            .toList()
        return runCatching { json.encodeToString(sanitized) }.getOrDefault("[]")
    }

    fun decodeCache(raw: String?): List<RemoteModelInfo> {
        if (raw.isNullOrBlank() || raw.length > MAX_RAW_RESPONSE_CHARS) return emptyList()
        return runCatching {
            json.decodeFromString<List<RemoteModelInfo>>(raw)
                .asSequence()
                .mapNotNull(::sanitizeModelEntry)
                .take(MAX_MODELS)
                .toList()
        }.getOrDefault(emptyList())
    }

    private fun sanitizeModelEntry(entry: RemoteModelInfo): RemoteModelInfo? {
        val cleanId = sanitizeTextControlAndBidi(normalizeModelId(entry.id), MAX_FIELD_LENGTH)
        if (cleanId.isBlank()) return null
        val cleanOwner = sanitizeTextControlAndBidi(entry.ownedBy, MAX_FIELD_LENGTH)
        return entry.copy(id = cleanId, ownedBy = cleanOwner)
    }

    private fun parseSingleModel(element: JsonElement): RemoteModelInfo? {
        val rawId = when (element) {
            is JsonPrimitive -> element.contentOrNull
            is JsonObject -> (element["id"] as? JsonPrimitive)?.contentOrNull
                ?: (element["name"] as? JsonPrimitive)?.contentOrNull
                ?: (element["model"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }.orEmpty()

        val normalizedId = normalizeModelId(rawId)
        if (normalizedId.isBlank()) return null
        val obj = element as? JsonObject
        val ownedBy = (obj?.get("owned_by") as? JsonPrimitive)?.contentOrNull
            ?: (obj?.get("owner") as? JsonPrimitive)?.contentOrNull
            ?: ""

        val isChat = isLikelyChatModel(normalizedId)
        val metadataVision = obj?.let { extractVisionFromMetadata(it) }
        val visionSupport = when {
            !isChat -> VisionSupport.UNLIKELY
            metadataVision != null -> metadataVision
            else -> inferVisionFromId(normalizedId)
        }

        return RemoteModelInfo(
            id = normalizedId,
            ownedBy = sanitizeTextControlAndBidi(ownedBy, MAX_FIELD_LENGTH),
            visionSupport = visionSupport,
            isChatCandidate = isChat,
        )
    }

    private fun normalizeModelId(raw: String): String {
        val cleaned = sanitizeTextControlAndBidi(raw, MAX_FIELD_LENGTH + "models/".length)
        // Google Gemini OpenAI-compatible /models often returns "models/gemini-2.5-flash".
        val stripped = if (cleaned.startsWith("models/", ignoreCase = true) && cleaned.length > "models/".length) {
            cleaned.substring("models/".length)
        } else {
            cleaned
        }
        return stripped.take(MAX_FIELD_LENGTH).trim()
    }

    private fun extractVisionFromMetadata(obj: JsonObject): VisionSupport? {
        // OpenRouter style: architecture.input_modalities or architecture.modality
        val arch = obj["architecture"] as? JsonObject
        if (arch != null) {
            val inputModalities = arch["input_modalities"] as? JsonArray
            if (inputModalities != null) {
                val hasImage = inputModalities.any {
                    (it as? JsonPrimitive)?.contentOrNull.equals("image", ignoreCase = true)
                }
                return if (hasImage) VisionSupport.CONFIRMED else VisionSupport.UNLIKELY
            }
            val modality = (arch["modality"] as? JsonPrimitive)?.contentOrNull
            if (!modality.isNullOrBlank()) {
                val inputSide = modality.substringBefore("->").lowercase()
                return if ("image" in inputSide || "vision" in inputSide) {
                    VisionSupport.CONFIRMED
                } else {
                    VisionSupport.UNLIKELY
                }
            }
        }

        // SiliconFlow / LiteLLM / custom metadata styles
        val capabilities = obj["capabilities"] as? JsonObject
        val capVision = (capabilities?.get("vision") as? JsonPrimitive)?.booleanOrNull
        if (capVision != null) {
            return if (capVision) VisionSupport.CONFIRMED else VisionSupport.UNLIKELY
        }

        val modalities = obj["modalities"] as? JsonArray ?: obj["input_modalities"] as? JsonArray
        if (modalities != null && modalities.isNotEmpty()) {
            val hasImage = modalities.any {
                val v = (it as? JsonPrimitive)?.contentOrNull.orEmpty()
                v.equals("image", ignoreCase = true) || v.equals("vision", ignoreCase = true)
            }
            return if (hasImage) VisionSupport.CONFIRMED else VisionSupport.UNLIKELY
        }

        val directVision = (obj["vision"] as? JsonPrimitive)?.booleanOrNull
            ?: (obj["supports_vision"] as? JsonPrimitive)?.booleanOrNull
        if (directVision != null) {
            return if (directVision) VisionSupport.CONFIRMED else VisionSupport.UNLIKELY
        }

        return null
    }

    private fun isLikelyChatModel(modelId: String): Boolean {
        val lower = modelId.lowercase()
        return nonChatTokens.none { lower.contains(it) }
    }

    private fun inferVisionFromId(modelId: String): VisionSupport {
        val lower = modelId.lowercase().take(MAX_FIELD_LENGTH)
        if (isDoubaoVisionModel(lower) || likelyVisionPatterns.any { it.containsMatchIn(lower) }) {
            return VisionSupport.LIKELY
        }
        if (unlikelyVisionPatterns.any { it.containsMatchIn(lower) }) {
            return VisionSupport.UNLIKELY
        }
        return VisionSupport.UNKNOWN
    }

    private fun isDoubaoVisionModel(lower: String): Boolean {
        val idx = lower.indexOf("doubao")
        if (idx < 0) return false
        val tail = lower.substring(idx + "doubao".length)
        return tail.contains("vision") || doubaoSeedVisionPattern.containsMatchIn(tail)
    }
}
