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

data class PreSendModeSummary(
    val hintText: String,
    val isWarningHint: Boolean,
    val sendButtonLabel: String,
)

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

    fun describePreSend(
        frameCount: Int,
        ocrCompleted: Boolean,
        ocrCharCount: Int,
    ): PreSendModeSummary = when (this) {
        OCR_TEXT_ONLY -> when {
            ocrCompleted && ocrCharCount == 0 -> PreSendModeSummary(
                hintText = "未识别到文字，发送时将自动改发 ${frameCount} 屏原图",
                isWarningHint = true,
                sendButtonLabel = "发送(${frameCount}图)",
            )
            ocrCompleted && ocrCharCount > 0 -> PreSendModeSummary(
                hintText = "只发本机 OCR 文字（约 ${ocrCharCount} 字），不发图片 · 省流快速",
                isWarningHint = false,
                sendButtonLabel = "仅发 OCR",
            )
            else -> PreSendModeSummary(
                hintText = "只发本机 OCR 文字，不发图片 · 省流快速（正在提字…）",
                isWarningHint = false,
                sendButtonLabel = "仅发 OCR",
            )
        }

        OCR_AND_VISION -> when {
            ocrCompleted && ocrCharCount > 0 -> PreSendModeSummary(
                hintText = "发送 OCR 文字（约 ${ocrCharCount} 字）+ 全部 ${frameCount} 屏原图 · 准且能看表情/配图",
                isWarningHint = false,
                sendButtonLabel = "发OCR+${frameCount}图",
            )
            ocrCompleted && ocrCharCount == 0 -> PreSendModeSummary(
                hintText = "未识别到文字，将发送全部 ${frameCount} 屏原图给视觉模型",
                isWarningHint = false,
                sendButtonLabel = "发OCR+${frameCount}图",
            )
            else -> PreSendModeSummary(
                hintText = "发送 OCR 文字 + 全部 ${frameCount} 屏原图（正在提字…）",
                isWarningHint = false,
                sendButtonLabel = "发OCR+${frameCount}图",
            )
        }

        VISION_ONLY -> PreSendModeSummary(
            hintText = "不用 OCR，直接发送全部 ${frameCount} 屏原图给视觉模型",
            isWarningHint = false,
            sendButtonLabel = "发全部${frameCount}图",
        )
    }

    companion object {
        fun byId(id: String?): RecognitionMode = entries.firstOrNull { it.id == id } ?: OCR_AND_VISION

        fun resultHeaderTag(
            mode: RecognitionMode,
            hasEffectiveOcr: Boolean,
            sentImagesCount: Int,
        ): String = when {
            hasEffectiveOcr && sentImagesCount == 0 -> "仅OCR"
            hasEffectiveOcr && sentImagesCount > 0 -> "OCR+图"
            !hasEffectiveOcr && sentImagesCount > 0 -> "识图"
            else -> ""
        }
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

data class RelationOption(
    val id: String,
    val label: String,
    val promptDesc: String,
)

data class GoalOption(
    val id: String,
    val label: String,
    val promptDesc: String,
)

data class ReplyStyleOption(
    val id: String,
    val label: String,
    val promptDesc: String,
)

data class PersonaChipGroup(
    val title: String,
    val chips: List<Pair<String, String>>,
)

object ChatPresets {
    const val defaultRelationId: String = "auto"
    const val defaultGoalId: String = "auto"
    const val humorousStyleId: String = "humorous"
    const val humorousStyleLabel: String = "机智幽默"

    val relationOptions: List<RelationOption> = listOf(
        RelationOption("auto", "自动识别", ""),
        RelationOption("friend", "熟人朋友", "对方是熟人朋友，相处自然熟悉，不用太拘谨"),
        RelationOption("partner", "对象/伴侣", "对方是我的对象或伴侣，语气可以亲近宠溺或撒娇"),
        RelationOption("crush", "暧昧对象", "对方是我有好感或暧昧中的人，自然有温度，别太刻意也别太油"),
        RelationOption("colleague", "同事", "对方是平级同事，友好随和、配合度高，但保持职场基本边界"),
        RelationOption("boss", "领导", "对方是我的领导，尊重但不卑微，沟通先说结论再补充情况"),
        RelationOption("client", "客户/甲方", "对方是客户或合作方，注重专业度与分寸感，不轻易承诺死时间"),
        RelationOption("family", "家人长辈", "对方是家里长辈或亲戚，说话尊重温和、通俗接地气"),
        RelationOption("group", "群聊", "这是群聊场景，回复要照顾群内氛围与众人感受，别太私人化"),
        RelationOption("stranger", "陌生人/网友", "对方是不太熟的人或网友，礼貌友好但保持适当距离"),
    )

    val goalOptions: List<GoalOption> = listOf(
        GoalOption("auto", "顺着聊", ""),
        GoalOption("buffer", "先缓一缓", "先友好接住对方，不把话说死，不当场承诺具体时间、金额或结果，争取确认和缓冲时间"),
        GoalOption("decline", "礼貌婉拒", "明确且有边界地拒绝对方请求，态度友好不伤和气，也不找烂借口或留模糊承诺"),
        GoalOption("push", "温和推进", "礼貌但明确地推动对方给出答复、确认节点或推进下一步事项"),
        GoalOption("comfort", "共情安慰", "先接住对方情绪再给实际的安慰或支持，真诚走心，别讲大道理或说教"),
        GoalOption("praise", "夸夸捧场", "真诚地夸奖、鼓励或捧场，夸到具体点子上，热情但不浮夸"),
        GoalOption("apology", "真诚道歉", "真诚认错并说明后续怎么补救或处理，不找借口也不卑微讨好"),
        GoalOption("followup", "追问续聊", "顺着对方的话题好奇追问或自然抛个新切入点，把天继续聊下去"),
        GoalOption("firm", "不卑不亢", "立场坚定、有理有据地把自己的原则和道理说清楚，不被对方带节奏"),
    )

    val replyStyleOptions: List<ReplyStyleOption> = listOf(
        ReplyStyleOption(
            id = humorousStyleId,
            label = humorousStyleLabel,
            promptDesc = "机智幽默：像聪明又会聊天的真朋友临场接梗（Witty & Playful Funny），紧扣对方刚说的具体细节顺势转弯，温和有画面感、让人会心一笑；绝不套网络烂梗或温吞的「哈哈好的」",
        ),
        ReplyStyleOption("chill", "自然随和", "自然随和：像平时随手发微信一样口语化、放松不端着"),
        ReplyStyleOption("concise", "简洁直接", "简洁直接：直给核心结论不绕弯，一两句说清"),
        ReplyStyleOption("short", "秒回短句", "秒回短句：像秒回一样极短，3~10 个字，比如「行」「好嘞」「哈哈哈可以」"),
        ReplyStyleOption("warm", "热情积极", "热情积极：开心积极有热情，让对方感受到认可和配合"),
        ReplyStyleOption("gentle", "温和委婉", "温和委婉：语气柔和，照顾对方情绪，避免硬碰硬"),
        ReplyStyleOption("polite", "稳妥礼貌", "稳妥礼貌：客气有分寸但不官方，像靠谱又好相处的人说话"),
        ReplyStyleOption("formal", "专业正式", "专业正式：条理清晰、措辞规范，适合商务对接或正式场合（这一种可以书面一些）"),
        ReplyStyleOption("emoji", "表情包风", "表情包风：多用 emoji、颜文字或微信表情如 [旺柴][捂脸]，语气活泼"),
        ReplyStyleOption("teasing", "互怼吐槽", "互怼吐槽：嘴上互相打趣吐槽，带着熟稔和玩笑感但不过线"),
        ReplyStyleOption("sweet", "撒娇亲昵", "撒娇亲昵：亲昵撒娇、软萌一点的语气"),
        ReplyStyleOption("flirty", "暧昧拉扯", "暧昧拉扯：带点小心机的撩拨和留白感，让人心痒但不油腻"),
        ReplyStyleOption("sarcastic", "阴阳怪气", "阴阳怪气：表面客气实则带刺的反讽，点到为止"),
    )

    val defaultReplyStyleIds: List<String> = listOf(humorousStyleId)
    val repliesPerStyleOptions: List<Int> = listOf(3, 4, 5)
    val defaultRepliesPerStyle: Int = 4

    val legacyGoalStyleIdToGoalId: Map<String, String> = mapOf(
        "buffer" to "buffer",
        "decline" to "decline",
        "push" to "push",
        "firm" to "firm",
        "empathetic" to "comfort",
        "praise" to "praise",
        "apology" to "apology",
        "curious" to "followup",
    )

    fun relationById(id: String?): RelationOption =
        relationOptions.firstOrNull { it.id == id } ?: relationOptions.first()

    fun goalById(id: String?): GoalOption =
        goalOptions.firstOrNull { it.id == id } ?: goalOptions.first()

    fun normalizeRepliesPerStyle(n: Int): Int = n.coerceIn(3, 5)

    fun migrateLegacyStyleIds(
        savedStyleIds: List<String>,
        savedGoalId: String?,
    ): Pair<List<String>, String> {
        val validStyleIds = replyStyleOptions.map { it.id }.toSet()
        val cleaned = savedStyleIds
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val filteredStyles = cleaned.filter { it in validStyleIds }

        val resolvedGoalId = if (!savedGoalId.isNullOrBlank()) {
            goalById(savedGoalId).id
        } else {
            cleaned.firstNotNullOfOrNull { legacyGoalStyleIdToGoalId[it] } ?: defaultGoalId
        }
        return filteredStyles to resolvedGoalId
    }

    fun resolveStylePrompts(ids: List<String>): List<String> {
        val byId = replyStyleOptions.associateBy { it.id }
        return ids.distinct().mapNotNull { byId[it]?.promptDesc }
    }

    fun isHumorousPrompt(text: String): Boolean =
        text.trim().startsWith(humorousStyleLabel) ||
            text.contains("Witty & Playful Funny", ignoreCase = true) ||
            text.contains("Witty Funny", ignoreCase = true)

    fun formatSelectedStyleSummary(ids: List<String>): String {
        val byId = replyStyleOptions.associateBy { it.id }
        val labels = ids.distinct().mapNotNull { byId[it]?.label }
        return if (labels.isEmpty()) "默认（AI 自动挑 2 种）" else labels.joinToString(" · ")
    }

    val quickRefineOptions: List<Pair<String, String>> = listOf(
        "更简短" to "把回复精简到一句话以内，更干脆口语化",
        "更委婉" to "语气更温和委婉，照顾对方情绪，留足余地",
        "更幽默" to "改成机智幽默（Witty Funny）：紧扣对方话里的具体细节，用意象类比、具体画面、反常识歪理或歪角度曲解临场抖包袱，自然好笑、绝不用网络烂梗",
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
    val relationHint: String = "",
    val goalHint: String = "",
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

    fun usesHumorousStyle(): Boolean =
        preferredStyles.any { ChatPresets.isHumorousPrompt(it) } ||
            ChatPresets.isHumorousPrompt(userInstruction)

    fun effectiveOcrTranscript(): String =
        if (recognitionMode.usesLocalOcr) ocrTranscript.trim() else ""

    fun hasEffectiveOcr(): Boolean = effectiveOcrTranscript().isNotEmpty()

    fun shouldAttachImages(): Boolean =
        frames.isNotEmpty() && (recognitionMode.sendsImages || !hasEffectiveOcr())

    fun sentImagesCount(): Int = if (shouldAttachImages()) frames.size else 0
}

@Serializable
data class ReplySuggestion(
    val style: String,
    val intent: String = "",
    val text: String,
)

@Serializable
data class ChatAnalysisResult(
    val summary: String = "",
    val keyPoints: List<String> = emptyList(),
    val openQuestions: List<String> = emptyList(),
    val replies: List<ReplySuggestion> = emptyList(),
    val rawText: String = "",
)

enum class FollowUpStrategy {
    LIGHTWEIGHT_TEXT_ONLY,
    MULTI_TURN_WITH_CACHE,
}

data class ConversationTurn(
    val userText: String,
    val assistantRawText: String,
)

data class FollowUpRequest(
    val instruction: String = "",
    val relationHint: String = "",
    val goalHint: String = "",
    val preferredStyles: List<String> = emptyList(),
    val repliesPerStyle: Int = ChatPresets.defaultRepliesPerStyle,
    val personaHint: String = "",
    val fromSettingsEdit: Boolean = false,
    val loadingLabel: String = "",
) {
    val repliesOnly: Boolean
        get() = !fromSettingsEdit

    fun styleCount(): Int {
        val n = preferredStyles.count { it.isNotBlank() }
        return if (n > 0) n else 2
    }

    fun perStyleCount(): Int = ChatPresets.normalizeRepliesPerStyle(repliesPerStyle)

    fun effectiveReplyCount(): Int = styleCount() * perStyleCount()

    fun usesHumorousStyle(): Boolean =
        preferredStyles.any { ChatPresets.isHumorousPrompt(it) } ||
            ChatPresets.isHumorousPrompt(instruction)
}

data class AnalysisSession(
    val initialSystemPrompt: String,
    val initialRequest: AnalysisRequest,
    val initialResult: ChatAnalysisResult,
    val imageDetailMode: ImageDetailMode,
    val lightweightBaseRequest: AnalysisRequest = initialRequest,
    val lightweightBaseResult: ChatAnalysisResult = initialResult,
    val latestResult: ChatAnalysisResult = initialResult,
    val lightweightTurns: List<ConversationTurn> = emptyList(),
    val cachedMultiTurns: List<ConversationTurn> = emptyList(),
) {
    fun canContinueWith(
        recognitionMode: RecognitionMode,
        imageDetailMode: ImageDetailMode,
    ): Boolean = initialRequest.recognitionMode == recognitionMode && this.imageDetailMode == imageDetailMode

    fun selectFollowUpStrategy(fromSettingsEdit: Boolean): FollowUpStrategy =
        if (!fromSettingsEdit && initialRequest.hasEffectiveOcr()) {
            FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY
        } else {
            FollowUpStrategy.MULTI_TURN_WITH_CACHE
        }

    fun sentImagesCountFor(strategy: FollowUpStrategy): Int =
        if (strategy == FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY) {
            0
        } else {
            initialRequest.sentImagesCount()
        }

    fun recordFollowUp(
        strategy: FollowUpStrategy,
        userPrompt: String,
        rawAssistantText: String,
        mergedResult: ChatAnalysisResult,
        updatedSettingsRequest: AnalysisRequest? = null,
    ): AnalysisSession {
        val turn = ConversationTurn(userText = userPrompt, assistantRawText = rawAssistantText)
        return when (strategy) {
            FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY -> copy(
                latestResult = mergedResult,
                lightweightTurns = (lightweightTurns + turn).takeLast(MAX_LIGHTWEIGHT_TURNS),
            )

            FollowUpStrategy.MULTI_TURN_WITH_CACHE -> {
                val updatedCached = (cachedMultiTurns + turn).takeLast(MAX_CACHED_MULTI_TURNS)
                if (updatedSettingsRequest != null) {
                    copy(
                        latestResult = mergedResult,
                        cachedMultiTurns = updatedCached,
                        lightweightBaseRequest = updatedSettingsRequest,
                        lightweightBaseResult = mergedResult,
                        lightweightTurns = emptyList(),
                    )
                } else {
                    copy(
                        latestResult = mergedResult,
                        cachedMultiTurns = updatedCached,
                    )
                }
            }
        }
    }

    companion object {
        const val MAX_LIGHTWEIGHT_TURNS = 3
        const val MAX_CACHED_MULTI_TURNS = 2

        fun createFromInitial(
            request: AnalysisRequest,
            imageDetailMode: ImageDetailMode,
            result: ChatAnalysisResult,
        ): AnalysisSession = AnalysisSession(
            initialSystemPrompt = PromptBuilder.buildSystemPromptForRequest(request),
            initialRequest = request,
            initialResult = result,
            imageDetailMode = imageDetailMode,
        )
    }
}

data class FollowUpOutcome(
    val result: ChatAnalysisResult,
    val updatedSession: AnalysisSession,
    val strategy: FollowUpStrategy,
    val sentPrompt: String,
    val sentImagesCount: Int,
)
