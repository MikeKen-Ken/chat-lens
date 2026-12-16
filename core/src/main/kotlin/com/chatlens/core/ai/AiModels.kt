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
    val group: String,
)

data class PersonaChipGroup(
    val title: String,
    val chips: List<Pair<String, String>>,
)

data class ReplyScenePreset(
    val id: String,
    val label: String,
    val styleIds: List<String>,
    val personaHint: String,
)

object ChatPresets {
    val replyStyleGroups: List<String> = listOf("日常闲聊", "职场办事", "情感关系")

    val replyStyleOptions: List<ReplyStyleOption> = listOf(
        // 日常闲聊
        ReplyStyleOption("chill", "自然随和", "自然随和：像平时跟熟人发微信一样随口回，口语化、不端着", "日常闲聊"),
        ReplyStyleOption("concise", "简洁直接", "简洁直接：直给结论不绕弯，一两句说清", "日常闲聊"),
        ReplyStyleOption("short", "秒回短句", "秒回短句：像秒回一样极短，3~10 个字，比如「行」「好嘞」「哈哈哈可以」", "日常闲聊"),
        ReplyStyleOption("humorous", "轻松幽默", "轻松幽默：要真的好笑、让人看了想笑出声的 Funny 回复，可以玩梗、夸张、自嘲、反转、谐音、神比喻、一本正经地胡说八道，接住对方的话再抖个包袱，拒绝温吞的「哈哈好的」式假幽默，别尬也别冒犯人", "日常闲聊"),
        ReplyStyleOption("warm", "热情积极", "热情积极：开心积极有热情，让对方感受到认可和配合", "日常闲聊"),
        ReplyStyleOption("emoji", "表情包风", "表情包风：多用 emoji、颜文字或微信表情如 [旺柴][捂脸]，语气活泼", "日常闲聊"),
        ReplyStyleOption("curious", "好奇追问", "好奇追问：顺着话题追问或抛个新话题，把天聊下去", "日常闲聊"),
        ReplyStyleOption("teasing", "损友互怼", "损友互怼：熟人之间互损吐槽，嘴上不饶人但透着亲近", "日常闲聊"),
        // 职场办事
        ReplyStyleOption("polite", "稳妥礼貌", "稳妥礼貌：客气有分寸但不官方，像靠谱同事说话", "职场办事"),
        ReplyStyleOption("formal", "专业正式", "专业正式：条理清晰、措辞专业，适合对接客户或正式汇报（这一种可以书面一些）", "职场办事"),
        ReplyStyleOption("buffer", "高情商留余地", "高情商留余地：先接住对方，不把话说死，不当场承诺具体时间或结果", "职场办事"),
        ReplyStyleOption("push", "温和推进", "温和推进：客气但明确地推动对方给答复或推进下一步", "职场办事"),
        ReplyStyleOption("decline", "礼貌婉拒", "礼貌婉拒：明确拒绝但态度友好，不找烂借口也不伤和气", "职场办事"),
        ReplyStyleOption("firm", "不卑不亢", "不卑不亢：立场坚定、有理有据地把自己的道理说清楚，不被带节奏", "职场办事"),
        // 情感关系
        ReplyStyleOption("gentle", "温和委婉", "温和委婉：语气柔和，照顾对方情绪，避免硬碰硬", "情感关系"),
        ReplyStyleOption("empathetic", "共情安慰", "共情安慰：先接住对方情绪再给点实际的安慰或支持，别讲大道理", "情感关系"),
        ReplyStyleOption("praise", "夸夸捧场", "夸夸捧场：真诚地夸和捧场，夸到点子上不浮夸", "情感关系"),
        ReplyStyleOption("apology", "真诚道歉", "真诚道歉：真诚认错并说清怎么补救，不找借口也不卑微", "情感关系"),
        ReplyStyleOption("sweet", "撒娇亲昵", "撒娇亲昵：亲昵撒娇的语气，适合对象或很亲近的人", "情感关系"),
        ReplyStyleOption("flirty", "暧昧拉扯", "暧昧拉扯：有点小心机的暧昧感，留点想象空间，不油腻", "情感关系"),
        ReplyStyleOption("sarcastic", "阴阳怪气", "阴阳怪气：表面客气实则带刺的反讽，点到为止", "情感关系"),
    )

    val defaultReplyStyleIds: List<String> = listOf("humorous")
    val repliesPerStyleOptions: List<Int> = listOf(3, 4, 5)
    val defaultRepliesPerStyle: Int = 4

    fun normalizeRepliesPerStyle(n: Int): Int = n.coerceIn(3, 5)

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
            styleIds = listOf("chill", "humorous", "teasing"),
            personaHint = "熟人朋友间聊天，自然口语化不端着",
        ),
        ReplyScenePreset(
            id = "decline",
            label = "委婉拒绝",
            styleIds = listOf("decline", "gentle", "buffer"),
            personaHint = "礼貌但有边界地拒绝不合理要求，不伤和气也不留模糊承诺",
        ),
        ReplyScenePreset(
            id = "crush",
            label = "暧昧恋爱",
            styleIds = listOf("flirty", "humorous", "warm"),
            personaHint = "对方是我有好感或暧昧中的人，自然有温度，别太刻意也别太油",
        ),
        ReplyScenePreset(
            id = "comfort",
            label = "安慰朋友",
            styleIds = listOf("empathetic", "gentle", "chill"),
            personaHint = "对方情绪不好需要安慰，真诚走心，不说教",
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
        return if (labels.isEmpty()) "默认（AI 按场景挑 2 种）" else labels.joinToString(" · ")
    }

    val quickRefineOptions: List<Pair<String, String>> = listOf(
        "更简短" to "把回复精简到一句话以内，更干脆口语化",
        "更委婉" to "语气更温和委婉，照顾对方情绪，留足余地",
        "更幽默" to "语气更轻松自然，带一点得体的幽默感",
        "直接婉拒" to "礼貌但明确地婉拒对方，不给模糊承诺",
        "先缓一下" to "先表达收到，不马上答复具体结果，争取缓冲时间",
        "更正式" to "语气更正式专业，适合商务或对接客户",
        "更像真人" to "去掉所有客套和 AI 味，改成我平时随手打字的口吻，可以用语气词",
        "更有梗" to "加点网络梗或俏皮话，轻松好笑但别尬",
    )

    val personaChipGroups: List<PersonaChipGroup> = listOf(
        PersonaChipGroup(
            title = "我是谁",
            chips = listOf(
                "职场打工人" to "我是普通职场打工人，说话礼貌但别太官方",
                "项目负责人" to "我是项目负责人，不轻易承诺死时间",
                "管理者/老板" to "我是管理者，说话简洁有分量，不用太客气",
                "销售/客服" to "我做销售或客服，热情有耐心但别油腻",
                "自由职业/接单" to "我是自由职业者，专业但保持平等，不卑微",
                "学生党" to "我是学生，语气年轻随意一些",
                "宝妈宝爸" to "我是宝妈或宝爸，说话家常亲切",
            ),
        ),
        PersonaChipGroup(
            title = "对方是谁",
            chips = listOf(
                "对接客户" to "对方是客户或合作方，注重专业度与分寸感",
                "领导" to "对方是我的领导，尊重但不卑微，先说结论",
                "同事" to "对方是平级同事，友好随和，可以适度开玩笑",
                "熟人朋友" to "熟人朋友间聊天，自然口语化不端着",
                "暧昧对象" to "对方是我有好感或暧昧中的人，自然有温度，别太刻意也别太油",
                "对象伴侣" to "对方是我的对象，可以亲昵撒娇",
                "家人长辈" to "对方是家里长辈，说话尊重温和、通俗易懂",
                "群聊" to "这是群聊，回复要照顾群里所有人，别太私人化",
                "陌生人网友" to "对方是不太熟的人或网友，礼貌友好但保持距离",
            ),
        ),
        PersonaChipGroup(
            title = "额外偏好",
            chips = listOf(
                "职场干练" to "职场沟通，礼貌干练、重点清晰",
                "像真人说话" to "像真人发微信一样说话，别有 AI 味和客服腔",
                "越短越好" to "回复越短越好，能一句说完就别两句",
                "多用表情" to "可以适当加 emoji 或微信表情",
                "不用表情" to "不要加任何 emoji 或表情",
                "可以玩梗" to "可以适当用网络流行语和梗",
                "不用您" to "称呼对方用你就好，别用您",
                "不轻易承诺" to "不要替我做具体承诺，比如时间、金额、结果",
                "不卑微讨好" to "别过度道歉或讨好对方",
                "保持边界" to "态度友好但有边界，不被对方带节奏",
                "带点幽默" to "能自然带点幽默就带一点",
            ),
        ),
    )

    val personaStarters: List<Pair<String, String>>
        get() = personaChipGroups.flatMap { it.chips }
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
    val repliesPerStyle: Int = ChatPresets.defaultRepliesPerStyle,
    val ocrTranscript: String = "",
    val recognitionMode: RecognitionMode = RecognitionMode.OCR_AND_VISION,
) {
    fun styleCount(): Int {
        val n = preferredStyles.count { it.isNotBlank() }
        return if (n > 0) n else 2
    }

    fun perStyleCount(): Int = ChatPresets.normalizeRepliesPerStyle(repliesPerStyle)

    fun effectiveReplyCount(): Int = styleCount() * perStyleCount()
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
