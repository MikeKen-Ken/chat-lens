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
import kotlinx.serialization.json.contentOrNull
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
        if (request.frames.isEmpty() && request.ocrTranscript.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("尚未采集到任何聊天画面或文字。"))
        }

        try {
            val bodyText = executeChatWithTempFallback(config) { includeTemperature ->
                buildRequestPayload(
                    model = config.model,
                    request = request,
                    imageDetailMode = config.imageDetailMode,
                    includeTemperature = includeTemperature,
                )
            }
            val content = extractAssistantContent(bodyText)
            Result.success(ResponseParser.parse(content))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun analyzeFollowUp(
        config: AiProviderConfig,
        session: AnalysisSession,
        followUp: FollowUpRequest,
        strategy: FollowUpStrategy = session.selectFollowUpStrategy(followUp.fromSettingsEdit),
    ): Result<FollowUpOutcome> = withContext(Dispatchers.IO) {
        validateConfig(config)?.let { return@withContext Result.failure(it) }
        if (strategy == FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY &&
            session.lightweightBaseRequest.ocrTranscript.isBlank()
        ) {
            return@withContext Result.failure(IllegalArgumentException("缺少本地 OCR 记录，无法执行轻量续写。"))
        }
        if (strategy == FollowUpStrategy.MULTI_TURN_WITH_CACHE &&
            session.initialRequest.frames.isEmpty() &&
            session.initialRequest.ocrTranscript.isBlank()
        ) {
            return@withContext Result.failure(IllegalArgumentException("缺少初始聊天上下文，无法续写对话。"))
        }

        try {
            val alreadyHasHumorousPlaybook = when (strategy) {
                FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY ->
                    session.lightweightTurns.any { it.userText.contains("「机智幽默」专属临场接话心法") }
                FollowUpStrategy.MULTI_TURN_WITH_CACHE ->
                    session.initialRequest.usesHumorousStyle() ||
                        session.cachedMultiTurns.any { it.userText.contains("「机智幽默」专属临场接话心法") }
            }
            val followUpUserPrompt = PromptBuilder.buildFollowUpUserPrompt(
                followUp = followUp,
                alreadyHasHumorousPlaybook = alreadyHasHumorousPlaybook,
            )
            val bodyText = executeChatWithTempFallback(config) { includeTemperature ->
                buildFollowUpPayload(
                    model = config.model,
                    session = session,
                    followUp = followUp,
                    strategy = strategy,
                    followUpUserPrompt = followUpUserPrompt,
                    includeTemperature = includeTemperature,
                )
            }
            val rawContent = extractAssistantContent(bodyText)
            val merged = ResponseParser.parseFollowUp(
                rawContent = rawContent,
                previousResult = session.latestResult,
                repliesOnly = followUp.repliesOnly,
            )
            val updatedSettingsRequest = if (followUp.fromSettingsEdit) {
                session.initialRequest.copy(
                    userInstruction = followUp.instruction,
                    personaHint = followUp.personaHint,
                    relationHint = followUp.relationHint,
                    goalHint = followUp.goalHint,
                    preferredStyles = followUp.preferredStyles,
                    repliesPerStyle = followUp.repliesPerStyle,
                )
            } else {
                null
            }
            val updatedSession = session.recordFollowUp(
                strategy = strategy,
                userPrompt = followUpUserPrompt,
                rawAssistantText = rawContent,
                mergedResult = merged,
                updatedSettingsRequest = updatedSettingsRequest,
            )
            Result.success(
                FollowUpOutcome(
                    result = merged,
                    updatedSession = updatedSession,
                    strategy = strategy,
                    sentPrompt = followUpUserPrompt,
                    sentImagesCount = session.sentImagesCountFor(strategy),
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun executeChatWithTempFallback(
        config: AiProviderConfig,
        buildPayload: (includeTemperature: Boolean) -> JsonObject,
    ): String {
        val initialIncludeTemp = supportsCustomTemperature(config.model)
        val httpClient = buildClient(config.timeoutSeconds)
        return try {
            executeCancellable(httpClient.newCall(buildHttpRequest(config, buildPayload(initialIncludeTemp))))
        } catch (apiErr: HttpApiException) {
            if (initialIncludeTemp && isUnsupportedTemperatureError(apiErr.code, apiErr.rawBody, apiErr.message)) {
                executeCancellable(httpClient.newCall(buildHttpRequest(config, buildPayload(false))))
            } else {
                throw apiErr
            }
        }
    }

    suspend fun fetchModels(
        config: AiProviderConfig,
        recommendedModelIds: List<String> = emptyList(),
        verifiedVisionModelIds: Set<String> = emptySet(),
    ): Result<ModelListResult> = withContext(Dispatchers.IO) {
        validateConnectionTarget(config)?.let { return@withContext Result.failure(it) }

        val endpoint = config.normalizedModelsEndpoint()
        try {
            val httpClient = buildClient(minOf(config.timeoutSeconds, 20L))
            val httpRequest = buildGetRequest(endpoint, config)
            val startNs = System.nanoTime()
            val bodyText = executeCancellable(httpClient.newCall(httpRequest), forModelsEndpoint = true)
            val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val models = ModelCatalogHelper.parseModelsResponse(
                responseBody = bodyText,
                recommendedModelIds = recommendedModelIds,
                verifiedVisionModelIds = verifiedVisionModelIds,
            )
            if (models.isEmpty()) {
                return@withContext Result.failure(
                    IOException("服务未返回可用模型列表，请在下方手动输入模型名或接入点 ID。"),
                )
            }
            Result.success(
                ModelListResult(
                    models = models,
                    latencyMs = latencyMs,
                    endpoint = endpoint,
                ),
            )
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
                            put(
                                "content",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("type", "text")
                                            put("text", "请确认你能看到这张测试图，并只回复 OK")
                                        },
                                    )
                                    add(
                                        buildJsonObject {
                                            put("type", "image_url")
                                            put(
                                                "image_url",
                                                buildJsonObject {
                                                    put("url", "data:image/jpeg;base64,$VISION_PROBE_JPEG_BASE64")
                                                    put("detail", "low")
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }

        try {
            val httpClient = buildClient(minOf(config.timeoutSeconds, 30L))
            val httpRequest = buildHttpRequest(config, payload)
            val startNs = System.nanoTime()
            val bodyText = executeCancellable(httpClient.newCall(httpRequest))
            val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val root = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull()
            val echoedModel = (root?.get("model") as? JsonPrimitive)?.contentOrNull
                .orEmpty()
                .ifBlank { config.model.trim() }
            // Ensure response actually carries assistant choices rather than an HTML proxy page.
            extractAssistantContent(bodyText)
            Result.success(
                ConnectionTestResult(
                    latencyMs = latencyMs,
                    modelEcho = echoedModel,
                    visionVerified = true,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun validateConnectionTarget(config: AiProviderConfig): IllegalArgumentException? {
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
        return null
    }

    private fun validateConfig(config: AiProviderConfig): IllegalArgumentException? {
        validateConnectionTarget(config)?.let { return it }
        if (config.model.isBlank()) {
            return IllegalArgumentException("请先选择或填写支持视觉识图的模型名。")
        }
        return null
    }

    private fun buildClient(timeoutSeconds: Long): OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds.coerceIn(15L, 300L), TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds.coerceIn(15L, 300L), TimeUnit.SECONDS)
        .build()

    private fun buildHttpRequest(config: AiProviderConfig, payload: JsonObject): Request =
        Request.Builder()
            .url(config.normalizedEndpoint())
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("Content-Type", "application/json")
            .applyProviderHeaders(config)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

    private fun buildGetRequest(url: String, config: AiProviderConfig): Request =
        Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("Accept", "application/json")
            .applyProviderHeaders(config)
            .get()
            .build()

    private fun Request.Builder.applyProviderHeaders(config: AiProviderConfig): Request.Builder {
        if (config.baseUrl.contains("openrouter.ai", ignoreCase = true)) {
            header("X-Title", "ChatLens")
        }
        return this
    }

    private suspend fun executeCancellable(
        call: Call,
        forModelsEndpoint: Boolean = false,
    ): String = suspendCancellableCoroutine { cont ->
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
                            val err = formatHttpError(
                                code = res.code,
                                bodyText = bodyText,
                                fallbackMessage = res.message,
                                forModelsEndpoint = forModelsEndpoint,
                            )
                            if (cont.isActive) {
                                cont.resumeWithException(HttpApiException(res.code, bodyText, err))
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
        includeTemperature: Boolean = supportsCustomTemperature(model),
    ): JsonObject {
        val trimmedModel = model.trim()
        return buildJsonObject {
            put("model", trimmedModel)
            if (includeTemperature) {
                put("temperature", resolveTemperature(request.usesHumorousStyle()))
            }
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "system")
                            put("content", PromptBuilder.buildSystemPromptForRequest(request))
                        },
                    )
                    add(buildInitialUserMessage(request, imageDetailMode))
                },
            )
        }
    }

    internal fun buildFollowUpPayload(
        model: String,
        session: AnalysisSession,
        followUp: FollowUpRequest,
        strategy: FollowUpStrategy,
        followUpUserPrompt: String,
        includeTemperature: Boolean = supportsCustomTemperature(model),
    ): JsonObject {
        val trimmedModel = model.trim()
        return buildJsonObject {
            put("model", trimmedModel)
            if (includeTemperature) {
                put("temperature", resolveTemperature(followUp.usesHumorousStyle()))
            }
            put(
                "messages",
                buildJsonArray {
                    when (strategy) {
                        FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY -> {
                            add(
                                buildJsonObject {
                                    put("role", "system")
                                    put("content", PromptBuilder.buildLightweightRefineSystemPrompt())
                                },
                            )
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put(
                                        "content",
                                        PromptBuilder.buildLightweightBaseUserPrompt(
                                            baseRequest = session.lightweightBaseRequest,
                                            baseResult = session.lightweightBaseResult,
                                        ),
                                    )
                                },
                            )
                            val baseAssistantText = if (session.lightweightBaseResult.replies.isNotEmpty()) {
                                PromptBuilder.formatRepliesAsJson(session.lightweightBaseResult.replies)
                            } else {
                                session.lightweightBaseResult.rawText
                            }
                            add(
                                buildJsonObject {
                                    put("role", "assistant")
                                    put("content", baseAssistantText)
                                },
                            )
                            for (turn in session.lightweightTurns) {
                                add(
                                    buildJsonObject {
                                        put("role", "user")
                                        put("content", turn.userText)
                                    },
                                )
                                add(
                                    buildJsonObject {
                                        put("role", "assistant")
                                        put("content", turn.assistantRawText)
                                    },
                                )
                            }
                        }

                        FollowUpStrategy.MULTI_TURN_WITH_CACHE -> {
                            add(
                                buildJsonObject {
                                    put("role", "system")
                                    put("content", session.initialSystemPrompt)
                                },
                            )
                            add(buildInitialUserMessage(session.initialRequest, session.imageDetailMode))
                            add(
                                buildJsonObject {
                                    put("role", "assistant")
                                    put("content", session.initialResult.rawText)
                                },
                            )
                            for (turn in session.cachedMultiTurns) {
                                add(
                                    buildJsonObject {
                                        put("role", "user")
                                        put("content", turn.userText)
                                    },
                                )
                                add(
                                    buildJsonObject {
                                        put("role", "assistant")
                                        put("content", turn.assistantRawText)
                                    },
                                )
                            }
                        }
                    }
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", followUpUserPrompt)
                        },
                    )
                },
            )
        }
    }

    private fun buildInitialUserMessage(
        request: AnalysisRequest,
        imageDetailMode: ImageDetailMode,
    ): JsonObject {
        val hasOcr = request.ocrTranscript.isNotBlank()
        val attachImages = request.frames.isNotEmpty() && (request.recognitionMode.sendsImages || !hasOcr)
        return buildJsonObject {
            put("role", "user")
            if (!attachImages) {
                put("content", PromptBuilder.buildUserInstruction(request))
            } else {
                // Keep static context and image_url frames strictly before dynamic task instructions
                // so providers with automatic prefix KV caching reuse the expensive image prefix.
                val staticContext = PromptBuilder.buildStaticContextText(request)
                val taskInstruction = PromptBuilder.buildTaskInstructionText(request)
                val userContent: JsonArray = buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", staticContext)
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
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", taskInstruction)
                        },
                    )
                }
                put("content", userContent)
            }
        }
    }

    internal fun resolveTemperature(usesHumorousStyle: Boolean): Double =
        if (usesHumorousStyle) 0.85 else 0.7

    internal fun resolveTemperature(request: AnalysisRequest): Double =
        resolveTemperature(request.usesHumorousStyle())

    internal fun supportsCustomTemperature(model: String): Boolean {
        val normalized = model.trim().substringAfterLast('/').lowercase()
        val isFixedTempReasoning = FIXED_TEMPERATURE_MODEL_PATTERNS.any { it.containsMatchIn(normalized) }
        return !isFixedTempReasoning
    }

    internal fun isUnsupportedTemperatureError(
        code: Int,
        rawBody: String,
        formattedMessage: String?,
    ): Boolean {
        if (code != 400 && code != 422) return false
        val combined = "${rawBody}\n${formattedMessage.orEmpty()}".lowercase()
        if (!combined.contains("temperature")) return false
        return combined.contains("unsupported") ||
            combined.contains("does not support") ||
            combined.contains("not support") ||
            combined.contains("only the default") ||
            combined.contains("not allowed") ||
            combined.contains("invalid") ||
            combined.contains("must be")
    }

    internal fun formatHttpError(
        code: Int,
        bodyText: String,
        fallbackMessage: String,
        forModelsEndpoint: Boolean = false,
    ): String {
        val apiMessage = extractErrorMessage(bodyText) ?: bodyText.take(200).ifBlank { fallbackMessage }
        val lowerMsg = apiMessage.lowercase()
        val looksLikeNoVision = !forModelsEndpoint &&
            (code == 400 || code == 422) &&
            (
                lowerMsg.contains("image") ||
                    lowerMsg.contains("vision") ||
                    lowerMsg.contains("multimodal")
                ) &&
            (
                lowerMsg.contains("not support") ||
                    lowerMsg.contains("unsupported") ||
                    lowerMsg.contains("does not support") ||
                    lowerMsg.contains("cannot process") ||
                    lowerMsg.contains("invalid_type") ||
                    lowerMsg.contains("invalid value") ||
                    lowerMsg.contains("only supports text")
                )

        val hint = when {
            looksLikeNoVision -> "该模型不支持图片识图，请换选带「支持识图」标记的视觉模型"
            forModelsEndpoint && (code == 404 || code == 405) ->
                "该服务未开放 /models 模型列表接口，可点击下方手动填写模型名"
            code == 401 -> "API Key 无效或未授权"
            code == 403 -> "无权限访问该模型或账号余额不足"
            code == 404 -> "接口地址或模型名不存在"
            code == 429 -> "请求频率超限或额度不足"
            code in 500..599 -> "模型服务端暂时异常"
            else -> "AI 接口返回错误"
        }
        return "$hint (HTTP $code): $apiMessage"
    }

    private fun formatNetworkError(e: IOException): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("timeout", ignoreCase = true) -> "请求超时，可调大高级设置中的超时时间、切换「标准省流」画质或减少采屏数量后重试"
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

    private class HttpApiException(
        val code: Int,
        val rawBody: String,
        message: String,
    ) : IOException(message)

    companion object {
        private val FIXED_TEMPERATURE_MODEL_PATTERNS = listOf(
            // o1 / o3 / o4 / o5+ reasoning models (including proxy prefixes/suffixes)
            Regex("""(^|[^a-z0-9])o[1-9]($|[^a-z0-9])"""),
            // GPT-5 / GPT-6+ families, both hyphenated (gpt-5.2, gpt-6.2) and compact (GPT6.2SOL)
            Regex("""(^|[^a-z0-9])gpt[-_.]?([5-9]|\d{2})($|[^a-z0-9]|\d|\.)"""),
        )

        // Minimal valid 32x32 white JFIF JPEG (643 bytes) satisfying >=28px vision model minimum bounds.
        internal const val VISION_PROBE_JPEG_BASE64 =
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABALDA4MChAODQ4SERATGCgaGBYWGDEjJR0oOjM9PDkzODdASFxOQERXRTc4UG1RV19iZ2hnPk1xeXBkeFxlZ2P/2wBDARESEhgVGC8aGi9jQjhCY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2P/wAARCAAgACADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD0CiiigAooooAKKKKACiiigD//2Q=="
    }
}
