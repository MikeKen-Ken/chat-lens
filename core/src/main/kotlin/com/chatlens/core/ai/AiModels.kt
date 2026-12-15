package com.chatlens.core.ai

import kotlinx.serialization.Serializable

data class ProviderPreset(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val defaultModel: String,
    val notes: String,
)

object ProviderPresets {
    val all: List<ProviderPreset> = listOf(
        ProviderPreset(
            id = "qwen",
            displayName = "通义千问 DashScope (推荐中文识图)",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModel = "qwen-vl-max",
            notes = "国内直连稳定，对微信中文聊天截图与左右气泡理解准确",
        ),
        ProviderPreset(
            id = "gemini",
            displayName = "Google Gemini (OpenAI 兼容)",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            defaultModel = "gemini-2.5-flash",
            notes = "多图理解速度快、上下文窗口大",
        ),
        ProviderPreset(
            id = "openrouter",
            displayName = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            defaultModel = "google/gemini-2.5-flash",
            notes = "一个 Key 切换多家多模态模型",
        ),
        ProviderPreset(
            id = "custom",
            displayName = "自定义 OpenAI 兼容服务",
            baseUrl = "",
            defaultModel = "",
            notes = "支持任意兼容 /chat/completions 多模态图片输入的网关",
        ),
    )

    fun byId(id: String): ProviderPreset = all.firstOrNull { it.id == id } ?: all.first()
}

data class AiProviderConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val timeoutSeconds: Long = 60L,
) {
    fun normalizedEndpoint(): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/chat/completions")) {
            trimmed
        } else {
            "$trimmed/chat/completions"
        }
    }
}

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
    val replyCount: Int = 3,
)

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
