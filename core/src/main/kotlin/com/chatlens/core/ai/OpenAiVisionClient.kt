package com.chatlens.core.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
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
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
        validateConfig(config)?.let { return@withContext Result.failure(it) }
        if (request.frames.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("尚未采集到任何聊天画面。"))
        }

        try {
            val payload = buildRequestPayload(config.model, request, config.imageDetailMode)
            val httpClient = buildClient(config.timeoutSeconds)
            val httpRequest = buildHttpRequest(config, payload)
            val bodyText = executeCancellable(httpClient.newCall(httpRequest))
            val content = extractAssistantContent(bodyText)
            Result.success(ResponseParser.parse(content))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun testConnection(
        config: AiProviderConfig,
    ): Result<ConnectionTestResult> = withContext(Dispatchers.IO) {
        validateConfig(config)?.let { return@withContext Result.failure(it) }

        val payload = buildJsonObject {
            put("model", config.model.trim())
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", "请只回复 OK")
                        },
                    )
                },
            )
        }

        try {
            val httpClient = buildClient(minOf(config.timeoutSeconds, 25L))
            val httpRequest = buildHttpRequest(config, payload)
            val startNs = System.nanoTime()
            val bodyText = executeCancellable(httpClient.newCall(httpRequest))
            val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val root = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull()
            val echoedModel = root?.get("model")?.jsonPrimitive?.content.orEmpty().ifBlank { config.model.trim() }
            // Ensure response actually carries assistant choices rather than an HTML proxy page.
            extractAssistantContent(bodyText)
            Result.success(ConnectionTestResult(latencyMs = latencyMs, modelEcho = echoedModel))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun validateConfig(config: AiProviderConfig): IllegalArgumentException? {
        val trimmedUrl = config.baseUrl.trim()
        if (trimmedUrl.isBlank()) {
            return IllegalArgumentException("请先填写 AI 服务地址（Base URL）。")
        }
        if (!trimmedUrl.startsWith("http://", ignoreCase = true) &&
            !trimmedUrl.startsWith("https://", ignoreCase = true)
        ) {
            return IllegalArgumentException("Base URL 需以 http:// 或 https:// 开头。")
        }
        val trimmedKey = config.apiKey.trim()
        if (trimmedKey.isBlank()) {
            return IllegalArgumentException("请先填写 API Key。")
        }
        if (trimmedKey.any { it == '\n' || it == '\r' || it.code > 0x7E || it.code < 0x20 }) {
            return IllegalArgumentException("API Key 包含非法换行或非 ASCII 字符，请重新粘贴。")
        }
        if (config.model.isBlank()) {
            return IllegalArgumentException("请先选择或填写支持视觉识图的模型名。")
        }
        return null
    }

    private fun buildClient(timeoutSeconds: Long): OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .build()

    private fun buildHttpRequest(config: AiProviderConfig, payload: JsonObject): Request =
        Request.Builder()
            .url(config.normalizedEndpoint())
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

    private suspend fun executeCancellable(call: Call): String = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(IOException(formatNetworkError(e), e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val bodyText = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
                        if (!res.isSuccessful) {
                            val err = formatHttpError(res.code, bodyText, res.message)
                            if (cont.isActive) {
                                cont.resumeWithException(IOException(err))
                            }
                            return
                        }
                        if (cont.isActive) {
                            cont.resume(bodyText)
                        }
                    }
                }
            },
        )
    }

    internal fun buildRequestPayload(
        model: String,
        request: AnalysisRequest,
        imageDetailMode: ImageDetailMode = ImageDetailMode.STANDARD,
    ): JsonObject {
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
                                put("detail", imageDetailMode.apiValue)
                            },
                        )
                    },
                )
            }
        }

        val trimmedModel = model.trim()
        return buildJsonObject {
            put("model", trimmedModel)
            if (supportsCustomTemperature(trimmedModel)) {
                put("temperature", 0.3)
            }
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

    internal fun supportsCustomTemperature(model: String): Boolean {
        val normalized = model.trim().substringAfterLast('/').lowercase()
        val isFixedTempReasoning = normalized.startsWith("o1") ||
            normalized.startsWith("o3") ||
            normalized.startsWith("o4") ||
            normalized.startsWith("gpt-5")
        return !isFixedTempReasoning
    }

    internal fun formatHttpError(code: Int, bodyText: String, fallbackMessage: String): String {
        val apiMessage = extractErrorMessage(bodyText) ?: bodyText.take(200).ifBlank { fallbackMessage }
        val hint = when (code) {
            401 -> "API Key 无效或未授权"
            403 -> "无权限访问该模型或账号余额不足"
            404 -> "接口地址或模型名不存在"
            429 -> "请求频率超限或额度不足"
            in 500..599 -> "模型服务端暂时异常"
            else -> "AI 接口返回错误"
        }
        return "$hint (HTTP $code): $apiMessage"
    }

    private fun formatNetworkError(e: IOException): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("timeout", ignoreCase = true) -> "请求超时，可切换「标准省流」画质或减少采屏数量后重试"
            msg.contains("Unable to resolve host", ignoreCase = true) -> "无法解析服务地址，请检查网络或代理设置"
            else -> "网络请求失败：${msg.ifBlank { e.javaClass.simpleName }}"
        }
    }

    private fun extractErrorMessage(bodyText: String): String? = runCatching {
        val root = json.parseToJsonElement(bodyText).jsonObject
        val errorObj = root["error"]
        when (errorObj) {
            is JsonObject -> errorObj["message"]?.jsonPrimitive?.content
            is JsonPrimitive -> errorObj.content
            else -> root["message"]?.jsonPrimitive?.content
        }?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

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
