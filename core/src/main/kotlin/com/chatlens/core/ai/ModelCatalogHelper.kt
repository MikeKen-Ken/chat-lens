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
        Regex("""gpt-4o"""),
        Regex("""gpt-4\.1"""),
        Regex("""gpt-4\.5"""),
        Regex("""gpt-5"""),
        Regex("""(^|/)o[34]($|[-.])"""),
        Regex("""gemini"""),
        Regex("""claude-3"""),
        Regex("""claude-4"""),
        Regex("""claude-(sonnet|opus|haiku)-4"""),
        Regex("""glm-4(\.\d+)?v"""),
        Regex("""doubao.*(vision|seed-1-6|seed-1\.6)"""),
        Regex("""pixtral"""),
        Regex("""internvl"""),
        Regex("""minicpm-v"""),
        Regex("""llama-3\.2-(11|90)b"""),
        Regex("""llama-4"""),
        Regex("""grok-2-vision"""),
        Regex("""grok-4"""),
        Regex("""step-1[vo]"""),
        Regex("""kimi-latest"""),
        Regex("""kimi-k2\.5"""),
        Regex("""qvq"""),
        Regex("""qwen[\d.]*-omni"""),
    )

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
    ): List<RemoteModelInfo> {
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
        for (item in array) {
            val parsed = parseSingleModel(item) ?: continue
            val existing = deduped[parsed.id]
            if (existing == null || parsed.visionSupport.ordinal < existing.visionSupport.ordinal) {
                deduped[parsed.id] = parsed
            }
        }
        return sortModels(deduped.values.toList(), recommendedModelIds)
    }

    fun classifyModelId(
        modelId: String,
        recommendedModelIds: List<String> = emptyList(),
    ): RemoteModelInfo {
        val normalizedId = normalizeModelId(modelId)
        val isChat = isLikelyChatModel(normalizedId)
        val vision = when {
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

    fun sortModels(
        models: List<RemoteModelInfo>,
        recommendedModelIds: List<String> = emptyList(),
    ): List<RemoteModelInfo> {
        val recIndexMap = recommendedModelIds
            .mapIndexed { idx, id -> id.lowercase() to idx }
            .toMap()

        return models.sortedWith(
            compareBy<RemoteModelInfo>(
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
    ): String? {
        val sorted = sortModels(models, recommendedModelIds)
        return sorted.firstOrNull { it.isChatCandidate && it.isVisionCandidate }?.id
            ?: sorted.firstOrNull { it.isChatCandidate }?.id
            ?: sorted.firstOrNull()?.id
    }

    fun encodeCache(models: List<RemoteModelInfo>): String =
        runCatching { json.encodeToString(models) }.getOrDefault("[]")

    fun decodeCache(raw: String?): List<RemoteModelInfo> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<RemoteModelInfo>>(raw) }
            .getOrDefault(emptyList())
    }

    private fun parseSingleModel(element: JsonElement): RemoteModelInfo? {
        val rawId = when (element) {
            is JsonPrimitive -> element.contentOrNull
            is JsonObject -> (element["id"] as? JsonPrimitive)?.contentOrNull
                ?: (element["name"] as? JsonPrimitive)?.contentOrNull
                ?: (element["model"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }?.trim().orEmpty()

        if (rawId.isBlank()) return null
        val normalizedId = normalizeModelId(rawId)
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
            ownedBy = ownedBy.trim(),
            visionSupport = visionSupport,
            isChatCandidate = isChat,
        )
    }

    private fun normalizeModelId(raw: String): String {
        val trimmed = raw.trim()
        // Google Gemini OpenAI-compatible /models often returns "models/gemini-2.5-flash".
        return if (trimmed.startsWith("models/", ignoreCase = true) && trimmed.length > "models/".length) {
            trimmed.substring("models/".length)
        } else {
            trimmed
        }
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
        val lower = modelId.lowercase()
        if (likelyVisionPatterns.any { it.containsMatchIn(lower) }) {
            return VisionSupport.LIKELY
        }
        if (unlikelyVisionPatterns.any { it.containsMatchIn(lower) }) {
            return VisionSupport.UNLIKELY
        }
        return VisionSupport.UNKNOWN
    }
}
