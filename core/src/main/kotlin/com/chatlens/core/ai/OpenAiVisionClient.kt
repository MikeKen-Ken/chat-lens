package com.chatlens.core.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class OpenAiVisionClient internal constructor(
    private val baseClient: OkHttpClient,
) {
    constructor() : this(OkHttpClient())
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun analyze(
        config: AiProviderConfig,
        request: AnalysisRequest,
    ): Result<ChatAnalysisResult> = withContext(Dispatchers.IO) {
        if (config.baseUrl.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("请先填写 AI 服务地址（Base URL）。"))
        }
        if (config.apiKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("请先填写 API Key。"))
        }
        if (config.model.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("请先选择或填写支持视觉识图的模型名。"))
        }
        if (request.frames.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("尚未采集到任何聊天画面。"))
        }

        val payload = buildRequestPayload(config.model, request)
        val httpClient = baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(config.timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(config.timeoutSeconds, TimeUnit.SECONDS)
            .build()

        val httpRequest = Request.Builder()
            .url(config.normalizedEndpoint())
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(httpRequest).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val snippet = bodyText.take(280).ifBlank { response.message }
                    throw IOException("AI 接口返回错误 HTTP ${response.code}: $snippet")
                }
                val content = extractAssistantContent(bodyText)
                ResponseParser.parse(content)
            }
        }
    }

    internal fun buildRequestPayload(model: String, request: AnalysisRequest): JsonObject {
        val userContent: JsonArray = buildJsonArray {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", PromptBuilder.buildUserInstruction(request))
                },
            )
            for (frame in request.frames) {
                add(
                    buildJsonObject {
                        put("type", "image_url")
                        put(
                            "image_url",
                            buildJsonObject {
                                put("url", "data:image/jpeg;base64,${frame.jpegBase64}")
                                put("detail", "high")
                            },
                        )
                    },
                )
            }
        }

        return buildJsonObject {
            put("model", model.trim())
            put("temperature", 0.3)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "system")
                            put("content", PromptBuilder.buildSystemPrompt(request.replyCount))
                        },
                    )
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", userContent)
                        },
                    )
                },
            )
        }
    }

    internal fun extractAssistantContent(responseBody: String): String {
        val root = json.parseToJsonElement(responseBody).jsonObject
        val choices = root["choices"]?.jsonArray
            ?: throw IOException("响应缺少 choices 字段。")
        val first = choices.firstOrNull()?.jsonObject
            ?: throw IOException("响应 choices 为空。")
        val message = first["message"]?.jsonObject
            ?: throw IOException("响应缺少 message 字段。")
        val contentElem = message["content"]
            ?: throw IOException("响应缺少 content 字段。")

        return when (contentElem) {
            is JsonPrimitive -> contentElem.content
            is JsonArray -> contentElem
                .mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }
                .joinToString("\n")
            else -> contentElem.toString()
        }
    }
}
