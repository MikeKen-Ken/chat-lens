package com.chatlens.core.ai

import kotlinx.serialization.Serializable

enum class ImageDetailMode(
    val id: String,
    val apiValue: String,
    val maxLongEdge: Int,
    val jpegQuality: Int,
    val label: String,
    val subtitle: String,
) {
    STANDARD(
        id = "standard",
        apiValue = "auto",
        maxLongEdge = 1560,
        jpegQuality = 82,
        label = "标准省流",
        subtitle = "更快更省 Token，配合本地 OCR 文字清晰",
    ),
    HIGH(
        id = "high",
        apiValue = "high",
        maxLongEdge = 1920,
        jpegQuality = 88,
        label = "高清精读",
        subtitle = "适合极小字号、长图表格或纯图片细节",
    ),
    ;

    companion object {
        fun byId(id: String?): ImageDetailMode = entries.firstOrNull { it.id == id } ?: STANDARD
    }
}

enum class RecognitionMode(
    val id: String,
    val label: String,
    val shortLabel: String,
    val subtitle: String,
) {
    OCR_AND_VISION(
        id = "ocr_vision",
        label = "OCR + 识图",
        shortLabel = "OCR+识图",
        subtitle = "本机离线精准提字 + 截图辅助核对头像/表情包（推荐）",
    ),
    OCR_TEXT_ONLY(
        id = "ocr_only",
        label = "仅本地 OCR",
        shortLabel = "仅OCR",
        subtitle = "只发送离线提取的文字记录，极省流量且支持纯文本模型",
    ),
    VISION_ONLY(
        id = "vision_only",
        label = "仅原图识图",
        shortLabel = "仅识图",
        subtitle = "不跑本地 OCR，直接发送高清截图给视觉模型",
    ),
    ;

    val usesLocalOcr: Boolean
        get() = this != VISION_ONLY

    val sendsImages: Boolean
        get() = this != OCR_TEXT_ONLY

    companion object {
        fun byId(id: String?): RecognitionMode = entries.firstOrNull { it.id == id } ?: OCR_AND_VISION
    }
}

data class ProviderPreset(
    val id: String,
    val shortName: String,
    val displayName: String,
    val regionTag: String,
    val baseUrl: String,
    val defaultModel: String,
    val recommendedModels: List<String>,
    val notes: String,
    val requiresManualSetup: Boolean = false,
    val keyHint: String = "sk-...",
    val keyPortalUrl: String = "",
    val supportsModelListing: Boolean = true,
)

object ProviderPresets {
    val all: List<ProviderPreset> = listOf(
        ProviderPreset(
            id = "openai",
            shortName = "OpenAI",
            displayName = "OpenAI 官方",
            regionTag = "国际",
            baseUrl = "https://api.openai.com/v1",
            defaultModel = "gpt-4.1-mini",
            recommendedModels = listOf("gpt-4.1-mini", "gpt-4o-mini", "gpt-4o", "gpt-4.1"),
            notes = "官方视觉主力，gpt-4.1-mini 速度与性价比均衡（需可访问 OpenAI 网络）",
            keyHint = "sk-proj-...",
            keyPortalUrl = "https://platform.openai.com/api-keys",
        ),
        ProviderPreset(
            id = "qwen",
            shortName = "通义千问",
            displayName = "通义千问 · 阿里云百炼",
            regionTag = "国内直连",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModel = "qwen-vl-max",
            recommendedModels = listOf("qwen-vl-max", "qwen-vl-plus", "qwen2.5-vl-72b-instruct"),
            notes = "国内直连稳定，对微信中文聊天截图与左右气泡理解准确",
            keyHint = "sk-...",
            keyPortalUrl = "https://bailian.console.aliyun.com/?apiKey=1",
        ),
        ProviderPreset(
            id = "gemini",
            shortName = "Gemini",
            displayName = "Google Gemini",
            regionTag = "国际",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            defaultModel = "gemini-2.5-flash",
            recommendedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash"),
            notes = "多图理解速度快、上下文窗口大，适合一次看十几屏长对话",
            keyHint = "AIza...",
            keyPortalUrl = "https://aistudio.google.com/apikey",
        ),
        ProviderPreset(
            id = "doubao",
            shortName = "豆包 Ark",
            displayName = "豆包 · 火山方舟",
            regionTag = "国内直连",
            baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
            defaultModel = "doubao-1-5-vision-pro-32k-250115",
            recommendedModels = listOf(
                "doubao-1-5-vision-pro-32k-250115",
                "doubao-1-5-thinking-vision-pro-250428",
            ),
            notes = "国内直连，中文语境自然；如使用专属接入点，可手动填 ep-... ID",
            keyHint = "填写火山方舟 API Key",
            keyPortalUrl = "https://console.volcengine.com/ark/region:ark+cn-beijing/apiKey",
        ),
        ProviderPreset(
            id = "zhipu",
            shortName = "智谱 GLM",
            displayName = "智谱 BigModel",
            regionTag = "国内直连",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModel = "glm-4v-plus",
            recommendedModels = listOf("glm-4v-plus", "glm-4v-flash", "glm-4.1v-thinking-flash"),
            notes = "国内直连，glm-4v-flash 免费额度友好，上手成本低",
            keyHint = "填写智谱 API Key",
            keyPortalUrl = "https://open.bigmodel.cn/usercenter/apikeys",
        ),
        ProviderPreset(
            id = "moonshot",
            shortName = "Kimi",
            displayName = "月之暗面 Kimi",
            regionTag = "国内直连",
            baseUrl = "https://api.moonshot.cn/v1",
            defaultModel = "moonshot-v1-8k-vision-preview",
            recommendedModels = listOf(
                "moonshot-v1-8k-vision-preview",
                "moonshot-v1-32k-vision-preview",
            ),
            notes = "国内直连，中文表达顺滑自然，适合高情商沟通润色",
            keyHint = "sk-...",
            keyPortalUrl = "https://platform.moonshot.cn/console/api-keys",
        ),
        ProviderPreset(
            id = "siliconflow",
            shortName = "硅基流动",
            displayName = "硅基流动 SiliconFlow",
            regionTag = "国内聚合",
            baseUrl = "https://api.siliconflow.cn/v1",
            defaultModel = "Qwen/Qwen2.5-VL-72B-Instruct",
            recommendedModels = listOf(
                "Qwen/Qwen2.5-VL-72B-Instruct",
                "Qwen/Qwen2.5-VL-7B-Instruct",
            ),
            notes = "国内多模型聚合平台，一个 Key 切换主流开源视觉大模型",
            keyHint = "sk-...",
            keyPortalUrl = "https://cloud.siliconflow.cn/account/ak",
        ),
        ProviderPreset(
            id = "openrouter",
            shortName = "OpenRouter",
            displayName = "OpenRouter 国际聚合",
            regionTag = "国际聚合",
            baseUrl = "https://openrouter.ai/api/v1",
            defaultModel = "openai/gpt-4.1-mini",
            recommendedModels = listOf(
                "openai/gpt-4.1-mini",
                "google/gemini-2.5-flash",
                "anthropic/claude-3.7-sonnet",
            ),
            notes = "海外聚合网关，一个 Key 调用 OpenAI / Gemini / Claude 多模态模型",
            keyHint = "sk-or-v1-...",
            keyPortalUrl = "https://openrouter.ai/keys",
        ),
        ProviderPreset(
            id = "custom",
            shortName = "自定义",
            displayName = "自定义 OpenAI 兼容服务",
            regionTag = "中转/自建",
            baseUrl = "",
            defaultModel = "",
            recommendedModels = emptyList(),
            notes = "支持 OneAPI / NewAPI / 任意中转站或本地 Ollama（填完地址和 Key 可直接刷出模型列表）",
            requiresManualSetup = true,
            keyHint = "sk-...（无鉴权的本地服务可填 ollama）",
        ),
    )

    fun byId(id: String): ProviderPreset = all.firstOrNull { it.id == id } ?: all.first()
}

data class ReplyStyleOption(
    val id: String,
    val label: String,
    val promptDesc: String,
)

data class ReplyScenePreset(
    val id: String,
    val label: String,
    val styleIds: List<String>,
    val personaHint: String,
)

object ChatPresets {
    val replyStyleOptions: List<ReplyStyleOption> = listOf(
        ReplyStyleOption("polite", "稳妥礼貌", "稳妥礼貌：得体客气、分寸感好，适合职场与非熟人沟通"),
        ReplyStyleOption("concise", "简洁直接", "简洁直接：直给结论、不啰嗦，一句话说清核心意思"),
        ReplyStyleOption("gentle", "温和委婉", "温和委婉：语气柔和照顾对方情绪，避免生硬冲突"),
        ReplyStyleOption("buffer", "高情商留余地", "高情商留余地：先接住对方诉求，不轻易把话说死或当场承诺死时间"),
        ReplyStyleOption("humorous", "轻松幽默", "轻松幽默：自然带一点机智玩笑或俏皮口语，缓和气氛"),
        ReplyStyleOption("formal", "专业正式", "专业正式：条理清晰、商务感强，适合对接客户或汇报"),
        ReplyStyleOption("decline", "礼貌婉拒", "礼貌婉拒：明确拒绝或不接受条件，但态度友好不伤和气"),
        ReplyStyleOption("warm", "热情积极", "热情积极：表达认可、开心或积极配合的态度，拉近距离"),
    )

    val defaultReplyStyleIds: List<String> = listOf("polite", "concise", "buffer")

    val scenePresets: List<ReplyScenePreset> = listOf(
        ReplyScenePreset(
            id = "workplace",
            label = "职场通用",
            styleIds = listOf("polite", "concise", "buffer"),
            personaHint = "职场沟通，礼貌干练、重点清晰",
        ),
        ReplyScenePreset(
            id = "client",
            label = "甲方客户",
            styleIds = listOf("formal", "buffer", "gentle"),
            personaHint = "对方是客户或合作方，注重专业度与分寸感，不轻易承诺死时间",
        ),
        ReplyScenePreset(
            id = "boss",
            label = "领导汇报",
            styleIds = listOf("concise", "formal", "warm"),
            personaHint = "向领导汇报或对接工作，先给结论再说进度，态度积极稳妥",
        ),
        ReplyScenePreset(
            id = "friend",
            label = "熟人朋友",
            styleIds = listOf("humorous", "warm", "concise"),
            personaHint = "熟人朋友间聊天，自然口语化不端着",
        ),
        ReplyScenePreset(
            id = "decline",
            label = "委婉拒绝",
            styleIds = listOf("decline", "gentle", "buffer"),
            personaHint = "礼貌但有边界地拒绝不合理要求，不伤和气也不留模糊承诺",
        ),
    )

    fun resolveStylePrompts(ids: List<String>): List<String> {
        val byId = replyStyleOptions.associateBy { it.id }
        return ids.distinct().mapNotNull { byId[it]?.promptDesc }
    }

    fun matchScenePresetId(selectedStyleIds: List<String>, personaHint: String): String? {
        val selectedSet = selectedStyleIds.filter { it.isNotBlank() }.toSet()
        val trimmedPersona = personaHint.trim()
        return scenePresets.firstOrNull { preset ->
            preset.styleIds.toSet() == selectedSet && trimmedPersona == preset.personaHint.trim()
        }?.id
    }

    fun formatSelectedStyleSummary(ids: List<String>): String {
        val byId = replyStyleOptions.associateBy { it.id }
        val labels = ids.distinct().mapNotNull { byId[it]?.label }
        return if (labels.isEmpty()) "默认（3 种通用）" else labels.joinToString(" · ")
    }

    val quickRefineOptions: List<Pair<String, String>> = listOf(
        "更简短" to "把回复精简到一句话以内，更干脆口语化",
        "更委婉" to "语气更温和委婉，照顾对方情绪，留足余地",
        "更幽默" to "语气更轻松自然，带一点得体的幽默感",
        "直接婉拒" to "礼貌但明确地婉拒对方，不给模糊承诺",
        "先缓一下" to "先表达收到，不马上答复具体结果，争取缓冲时间",
        "更正式" to "语气更正式专业，适合商务或对接客户",
    )

    val personaStarters: List<Pair<String, String>> = listOf(
        "职场干练" to "职场沟通，礼貌干练、重点清晰",
        "项目负责人" to "我是项目负责人，不轻易承诺死时间",
        "对接客户" to "对方是客户或合作方，注重专业度与分寸感",
        "熟人朋友" to "熟人朋友间聊天，自然口语化不端着",
    )
}

data class AiProviderConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val timeoutSeconds: Long = 90L,
    val imageDetailMode: ImageDetailMode = ImageDetailMode.STANDARD,
) {
    fun normalizedBaseUrl(): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return when {
            trimmed.endsWith("/chat/completions", ignoreCase = true) ->
                trimmed.dropLast("/chat/completions".length)
            trimmed.endsWith("/models", ignoreCase = true) ->
                trimmed.dropLast("/models".length)
            else -> trimmed
        }
    }

    fun normalizedEndpoint(): String {
        val base = normalizedBaseUrl()
        return if (base.isBlank()) "" else "$base/chat/completions"
    }

    fun normalizedModelsEndpoint(): String {
        val base = normalizedBaseUrl()
        return if (base.isBlank()) "" else "$base/models"
    }
}

@Serializable
enum class VisionSupport {
    CONFIRMED,
    LIKELY,
    UNKNOWN,
    UNLIKELY,
}

@Serializable
data class RemoteModelInfo(
    val id: String,
    val ownedBy: String = "",
    val visionSupport: VisionSupport = VisionSupport.UNKNOWN,
    val isChatCandidate: Boolean = true,
) {
    val isVisionCandidate: Boolean
        get() = visionSupport == VisionSupport.CONFIRMED || visionSupport == VisionSupport.LIKELY
}

data class ModelListResult(
    val models: List<RemoteModelInfo>,
    val latencyMs: Long,
    val endpoint: String,
)

data class ConnectionTestResult(
    val latencyMs: Long,
    val modelEcho: String,
    val visionVerified: Boolean = true,
)

data class CapturedFrame(
    val index: Int,
    val timestampMs: Long,
    val jpegBase64: String,
    val width: Int,
    val height: Int,
)

data class AnalysisRequest(
    val frames: List<CapturedFrame>,
    val userInstruction: String = "",
    val personaHint: String = "",
    val preferredStyles: List<String> = emptyList(),
    val replyCount: Int = 3,
    val ocrTranscript: String = "",
    val recognitionMode: RecognitionMode = RecognitionMode.OCR_AND_VISION,
) {
    fun effectiveReplyCount(): Int {
        val nonBlankStyles = preferredStyles.count { it.isNotBlank() }
        return if (nonBlankStyles > 0) nonBlankStyles.coerceIn(1, 5) else replyCount.coerceIn(1, 5)
    }
}

@Serializable
data class ReplySuggestion(
    val style: String,
    val intent: String = "",
    val text: String,
)

@Serializable
data class ChatAnalysisResult(
    val summary: String,
    val keyPoints: List<String> = emptyList(),
    val openQuestions: List<String> = emptyList(),
    val replies: List<ReplySuggestion> = emptyList(),
    val rawText: String = "",
)
