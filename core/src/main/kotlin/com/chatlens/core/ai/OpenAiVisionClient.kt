package com.chatlens.core.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class OpenAiVisionClient internal constructor(
    private val baseClient: OkHttpClient,
) {
    constructor() : this(
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
    )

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
        validateImagePayloadSize(request.frames)?.let { return@withContext Result.failure(it) }

        try {
            val bodyText = executeChatWithTempFallback(config) { includeTemperature ->
                buildStreamingRequestBody(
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

    /**
     * Streaming vision analysis using OpenAI-compatible Server-Sent Events (`stream: true`).
     * Emits [StreamAnalysisEvent.Status] while thinking, [StreamAnalysisEvent.Partial] as
     * summary/replies close, and a final [StreamAnalysisEvent.Completed]. Falls back cleanly
     * when a provider returns a non-SSE JSON body or rejects `stream`.
     */
    fun analyzeStream(
        config: AiProviderConfig,
        request: AnalysisRequest,
    ): Flow<StreamAnalysisEvent> = flow {
        validateConfig(config)?.let { throw it }
        if (request.frames.isEmpty()) {
            throw IllegalArgumentException("尚未采集到任何聊天画面。")
        }
        validateImagePayloadSize(request.frames)?.let { throw it }

        val initialIncludeTemp = supportsCustomTemperature(config.model)
        val streamResult = try {
            executeStreamOnce(config, request, includeTemperature = initialIncludeTemp) { ev -> emit(ev) }
        } catch (apiErr: HttpApiException) {
            if (initialIncludeTemp && apiErr.unsupportedTemperature) {
                executeStreamOnce(config, request, includeTemperature = false) { ev -> emit(ev) }
            } else if (apiErr.code == 400 || apiErr.code == 422 || apiErr.code == 501) {
                val msg = apiErr.message.orEmpty().lowercase()
                if (msg.contains("stream")) {
                    emit(StreamAnalysisEvent.Status("服务不支持流式，已切换普通模式…"))
                    val fallback = analyze(config, request).getOrThrow()
                    emit(StreamAnalysisEvent.Completed(fallback))
                    return@flow
                }
                throw apiErr
            } else {
                throw apiErr
            }
        }
        emit(StreamAnalysisEvent.Completed(streamResult))
    }.flowOn(Dispatchers.IO)

    private suspend fun executeStreamOnce(
        config: AiProviderConfig,
        request: AnalysisRequest,
        includeTemperature: Boolean,
        emitEvent: suspend (StreamAnalysisEvent) -> Unit,
    ): ChatAnalysisResult {
        val rwTimeout = config.timeoutSeconds.coerceIn(15L, 300L)
        val callTimeout = (rwTimeout + 30L).coerceIn(30L, 300L)
        val httpClient = buildClient(timeoutSeconds = rwTimeout, callTimeoutSeconds = callTimeout)
        val secret = config.apiKey.trim()
        val body = buildStreamingRequestBody(
            model = config.model,
            request = request,
            imageDetailMode = config.imageDetailMode,
            includeTemperature = includeTemperature,
            stream = true,
        )
        val httpReq = buildHttpRequest(config, body).newBuilder()
            .header("Accept", "text/event-stream, application/json")
            .build()
        val call = httpClient.newCall(httpReq)
        val response = awaitResponseCancellable(call, secret)
        return response.use { res ->
            if (!res.isSuccessful) {
                val boundedErrorBody = res.body?.let { resBody ->
                    runCatching { readBoundedUtf8(resBody, MAX_ERROR_BODY_BYTES, failOnExceed = false) }
                        .getOrDefault("")
                }.orEmpty()
                val extracted = extractErrorMessage(boundedErrorBody)
                    ?: boundedErrorBody.ifBlank { res.message }
                val safeSnippet = sanitizeErrorText(extracted, secret = secret, maxLen = MAX_ERROR_MESSAGE_LENGTH)
                val unsupportedTemp = isUnsupportedTemperatureError(res.code, boundedErrorBody, extracted)
                val err = formatHttpError(res.code, boundedErrorBody, res.message, forModelsEndpoint = false, secretToRedact = secret)
                throw HttpApiException(res.code, safeSnippet, err, unsupportedTemp)
            }
            val resBody = res.body ?: throw IOException("AI 响应为空。")
            val contentType = res.header("Content-Type").orEmpty().lowercase()
            if (!contentType.contains("text/event-stream")) {
                val bodyText = readBoundedUtf8(resBody, MAX_CHAT_RESPONSE_BYTES, failOnExceed = true)
                return@use ResponseParser.parse(extractAssistantContent(bodyText))
            }

            val accumulated = StringBuilder()
            var emittedThinking = false
            var lastPartialHash = 0
            var lastEmitNs = 0L
            val source = resBody.source()
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = source.readUtf8Line() ?: break
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith(":")) continue
                if (!trimmed.startsWith("data:")) continue
                val data = trimmed.removePrefix("data:").trim()
                if (data == "[DONE]") break

                val root = runCatching { json.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: continue
                val choices = root["choices"] as? JsonArray ?: continue
                val first = choices.firstOrNull() as? JsonObject ?: continue
                val delta = (first["delta"] as? JsonObject) ?: (first["message"] as? JsonObject) ?: continue

                val reasoningPiece = (delta["reasoning_content"] as? JsonPrimitive)?.contentOrNull
                if (!reasoningPiece.isNullOrEmpty() && !emittedThinking && accumulated.isEmpty()) {
                    emittedThinking = true
                    emitEvent(StreamAnalysisEvent.Status("AI 正在思考对话脉络…"))
                }
                val contentElem = delta["content"]
                val textPiece = when (contentElem) {
                    is JsonPrimitive -> contentElem.contentOrNull.orEmpty()
                    is JsonArray -> contentElem.mapNotNull { item ->
                        ((item as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
                    }.joinToString("")
                    else -> ""
                }
                if (textPiece.isEmpty()) continue
                if (accumulated.length + textPiece.length > MAX_CHAT_RESPONSE_BYTES) {
                    throw IOException("流式响应体积超过安全上限，已中止读取。")
                }
                accumulated.append(textPiece)

                if (!emittedThinking && accumulated.contains("<think", ignoreCase = true) && !accumulated.contains("</think>", ignoreCase = true)) {
                    emittedThinking = true
                    emitEvent(StreamAnalysisEvent.Status("AI 正在思考对话脉络…"))
                    continue
                }

                val nowNs = System.nanoTime()
                if (nowNs - lastEmitNs >= 180_000_000L || textPiece.contains('}')) {
                    val partial = ResponseParser.parsePartialStream(accumulated.toString())
                    if (partial.summary.isNotEmpty() || partial.replies.isNotEmpty()) {
                        val sig = partial.summary.hashCode() * 31 + partial.replies.size
                        if (sig != lastPartialHash) {
                            lastPartialHash = sig
                            lastEmitNs = nowNs
                            emitEvent(StreamAnalysisEvent.Partial(partial))
                        }
                    }
                }
            }
            val fullText = accumulated.toString()
            if (fullText.isBlank()) {
                throw IOException("AI 流式响应未包含有效文本。")
            }
            ResponseParser.parse(fullText)
        }
    }

    private suspend fun awaitResponseCancellable(
        call: Call,
        apiKey: String,
    ): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(IOException(formatNetworkError(e, apiKey)))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            },
        )
    }

    suspend fun analyzeFollowUp(
        config: AiProviderConfig,
        session: AnalysisSession,
        followUp: FollowUpRequest,
    ): Result<FollowUpOutcome> = withContext(Dispatchers.IO) {
        validateConfig(config)?.let { return@withContext Result.failure(it) }
        if (session.initialRequest.frames.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("缺少初始聊天截图，无法续写对话。"))
        }
        validateImagePayloadSize(session.initialRequest.frames)?.let { return@withContext Result.failure(it) }

        try {
            val useTextOnly = followUp.contextMode == FollowUpContextMode.TEXT_ONLY_REFINE &&
                followUp.repliesOnly &&
                session.latestResult.summary.isNotBlank()
            val alreadyHasHumorousPlaybook = session.initialRequest.usesHumorousStyle() ||
                session.cachedMultiTurns.any { it.userText.contains("「机智幽默」专属临场接话心法") }
            val followUpUserPrompt = PromptBuilder.buildFollowUpUserPrompt(
                followUp = followUp,
                alreadyHasHumorousPlaybook = alreadyHasHumorousPlaybook,
            )
            val bodyText = executeChatWithTempFallback(config) { includeTemperature ->
                if (useTextOnly) {
                    buildTextOnlyFollowUpBody(
                        model = config.model,
                        session = session,
                        followUp = followUp,
                        followUpUserPrompt = followUpUserPrompt,
                        includeTemperature = includeTemperature,
                    )
                } else {
                    buildStreamingFollowUpRequestBody(
                        model = config.model,
                        session = session,
                        followUp = followUp,
                        followUpUserPrompt = followUpUserPrompt,
                        includeTemperature = includeTemperature,
                    )
                }
            }
            val rawContent = extractAssistantContent(bodyText)
            val merged = ResponseParser.parseFollowUp(
                rawContent = rawContent,
                previousResult = session.latestResult,
                repliesOnly = followUp.repliesOnly,
            )
            val updatedSession = if (followUp.repliesOnly && merged.parseFallback) {
                session
            } else {
                session.recordFollowUp(
                    userPrompt = followUpUserPrompt,
                    rawAssistantText = rawContent,
                    mergedResult = merged,
                )
            }
            Result.success(
                FollowUpOutcome(
                    result = merged,
                    updatedSession = updatedSession,
                    sentPrompt = followUpUserPrompt,
                    sentImagesCount = if (useTextOnly) 0 else session.sentImagesCount(),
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
        buildBody: (includeTemperature: Boolean) -> RequestBody,
    ): String {
        val initialIncludeTemp = supportsCustomTemperature(config.model)
        val rwTimeout = config.timeoutSeconds.coerceIn(15L, 300L)
        val callTimeout = (rwTimeout + 30L).coerceIn(30L, 300L)
        val httpClient = buildClient(timeoutSeconds = rwTimeout, callTimeoutSeconds = callTimeout)
        val secret = config.apiKey.trim()
        return try {
            executeCancellable(
                call = httpClient.newCall(buildHttpRequest(config, buildBody(initialIncludeTemp))),
                maxSuccessBytes = MAX_CHAT_RESPONSE_BYTES,
                apiKey = secret,
            )
        } catch (apiErr: HttpApiException) {
            if (initialIncludeTemp && apiErr.unsupportedTemperature) {
                executeCancellable(
                    call = httpClient.newCall(buildHttpRequest(config, buildBody(false))),
                    maxSuccessBytes = MAX_CHAT_RESPONSE_BYTES,
                    apiKey = secret,
                )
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
            val httpClient = buildClient(
                timeoutSeconds = minOf(config.timeoutSeconds, 20L).coerceIn(10L, 20L),
                callTimeoutSeconds = MODELS_CALL_TIMEOUT_SECONDS,
            )
            val httpRequest = buildGetRequest(endpoint, config)
            val startNs = System.nanoTime()
            val bodyText = executeCancellable(
                call = httpClient.newCall(httpRequest),
                maxSuccessBytes = MAX_MODELS_RESPONSE_BYTES,
                apiKey = config.apiKey.trim(),
                forModelsEndpoint = true,
            )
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
            val httpClient = buildClient(
                timeoutSeconds = minOf(config.timeoutSeconds, 30L).coerceIn(15L, 30L),
                callTimeoutSeconds = TEST_CALL_TIMEOUT_SECONDS,
            )
            val httpRequest = buildHttpRequest(config, payload)
            val startNs = System.nanoTime()
            val bodyText = executeCancellable(
                call = httpClient.newCall(httpRequest),
                maxSuccessBytes = MAX_CHAT_RESPONSE_BYTES,
                apiKey = config.apiKey.trim(),
            )
            val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val root = runCatching { json.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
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
        val validated = parseAndValidateBaseUrl(config.baseUrl)
        val httpUrl = validated.httpUrl ?: return IllegalArgumentException(validated.error ?: "Base URL 格式不合法。")
        if (!httpUrl.isHttps && !isLoopbackHost(httpUrl.host) && !config.allowCleartextHttp) {
            return IllegalArgumentException("出于安全考虑，公网服务默认要求使用 https://（仅本地回环地址允许 http://）。")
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

    private fun validateImagePayloadSize(frames: List<CapturedFrame>): IllegalArgumentException? {
        var totalChars = 0L
        for (frame in frames) {
            totalChars += frame.jpegBase64.length.toLong()
            if (totalChars > MAX_TOTAL_IMAGE_BASE64_CHARS) {
                return IllegalArgumentException(
                    "待发送截图总体积超过安全上限（${MAX_TOTAL_IMAGE_BASE64_CHARS / (1024L * 1024L)} MB），请减少采屏数量或切换标准省流。",
                )
            }
        }
        return null
    }

    private fun buildClient(
        timeoutSeconds: Long,
        callTimeoutSeconds: Long,
    ): OkHttpClient {
        val rwTimeout = timeoutSeconds.coerceIn(10L, 300L)
        return baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(rwTimeout, TimeUnit.SECONDS)
            .writeTimeout(rwTimeout, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSeconds.coerceIn(15L, 300L), TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    internal fun buildHttpRequest(config: AiProviderConfig, payload: JsonObject): Request =
        buildHttpRequest(config, payload.toString().toRequestBody(jsonMediaType))

    internal fun buildHttpRequest(config: AiProviderConfig, body: RequestBody): Request {
        val endpoint = config.normalizedEndpoint()
        val parsedUrl = endpoint.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("AI 接口地址不合法。")
        return Request.Builder()
            .url(parsedUrl)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("Content-Type", "application/json")
            .applyProviderHeaders(parsedUrl)
            .post(body)
            .build()
    }

    internal fun buildStreamingRequestBody(
        model: String,
        request: AnalysisRequest,
        imageDetailMode: ImageDetailMode = ImageDetailMode.STANDARD,
        includeTemperature: Boolean = supportsCustomTemperature(model),
        stream: Boolean = false,
    ): RequestBody = buildStreamingChatBody(
        model = model,
        includeTemperature = includeTemperature,
        temperature = resolveTemperature(request.usesHumorousStyle()),
        systemPrompt = PromptBuilder.buildSystemPromptForRequest(request),
        initialRequest = request,
        imageDetailMode = imageDetailMode,
        initialAssistantRawText = null,
        cachedMultiTurns = emptyList(),
        followUpUserPrompt = null,
        stream = stream,
    )

    internal fun buildStreamingFollowUpRequestBody(
        model: String,
        session: AnalysisSession,
        followUp: FollowUpRequest,
        followUpUserPrompt: String,
        includeTemperature: Boolean = supportsCustomTemperature(model),
    ): RequestBody = buildStreamingChatBody(
        model = model,
        includeTemperature = includeTemperature,
        temperature = resolveTemperature(followUp.usesHumorousStyle()),
        systemPrompt = session.initialSystemPrompt,
        initialRequest = session.initialRequest,
        imageDetailMode = session.imageDetailMode,
        initialAssistantRawText = session.initialResult.rawText,
        cachedMultiTurns = session.cachedMultiTurns,
        followUpUserPrompt = followUpUserPrompt,
        stream = false,
    )

    internal fun buildTextOnlyFollowUpBody(
        model: String,
        session: AnalysisSession,
        followUp: FollowUpRequest,
        followUpUserPrompt: String,
        includeTemperature: Boolean = supportsCustomTemperature(model),
    ): RequestBody {
        val latest = session.latestResult
        val contextSummary = buildString {
            append("【对话脉络摘要（省流纯文本续写模式，本轮不重传截图）】\n")
            append(latest.summary.trim())
            if (latest.keyPoints.isNotEmpty()) {
                append("\n\n【关键信息】\n")
                latest.keyPoints.forEach { append("- ").append(it).append('\n') }
            }
            if (latest.openQuestions.isNotEmpty()) {
                append("\n【待确认点】\n")
                latest.openQuestions.forEach { append("- ").append(it).append('\n') }
            }
            if (latest.replies.isNotEmpty()) {
                append("\n【上一轮候选回复（请避免雷同）】\n")
                latest.replies.forEach { append("- [").append(it.style).append("] ").append(it.text).append('\n') }
            }
        }
        val payload = buildJsonObject {
            put("model", model.trim())
            if (includeTemperature) {
                put("temperature", resolveTemperature(followUp.usesHumorousStyle()))
            }
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "system")
                            put("content", session.initialSystemPrompt)
                        },
                    )
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", contextSummary)
                        },
                    )
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", followUpUserPrompt)
                        },
                    )
                },
            )
        }
        return payload.toString().toRequestBody(jsonMediaType)
    }

    private fun buildStreamingChatBody(
        model: String,
        includeTemperature: Boolean,
        temperature: Double,
        systemPrompt: String,
        initialRequest: AnalysisRequest,
        imageDetailMode: ImageDetailMode,
        initialAssistantRawText: String?,
        cachedMultiTurns: List<ConversationTurn>,
        followUpUserPrompt: String?,
        stream: Boolean = false,
    ): RequestBody {
        val trimmedModel = model.trim()
        val staticContext = PromptBuilder.buildStaticContextText(initialRequest)
        val taskInstruction = PromptBuilder.buildTaskInstructionText(initialRequest)
        val mediaType = jsonMediaType
        return object : RequestBody() {
            override fun contentType(): MediaType = mediaType

            override fun writeTo(sink: BufferedSink) {
                sink.writeUtf8("{\"model\":")
                sink.writeJsonString(trimmedModel)
                if (stream) {
                    sink.writeUtf8(",\"stream\":true")
                }
                if (includeTemperature) {
                    sink.writeUtf8(",\"temperature\":")
                    sink.writeUtf8(JsonPrimitive(temperature).toString())
                }
                sink.writeUtf8(",\"messages\":[{\"role\":\"system\",\"content\":")
                sink.writeJsonString(systemPrompt)
                sink.writeUtf8("},{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":")
                sink.writeJsonString(staticContext)
                sink.writeUtf8("}")
                for (frame in initialRequest.frames) {
                    sink.writeUtf8(",{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpeg;base64,")
                    sink.writeJsonEscapedContent(frame.jpegBase64)
                    sink.writeUtf8("\",\"detail\":")
                    sink.writeJsonString(imageDetailMode.apiValue)
                    sink.writeUtf8("}}")
                }
                sink.writeUtf8(",{\"type\":\"text\",\"text\":")
                sink.writeJsonString(taskInstruction)
                sink.writeUtf8("}]}")
                if (initialAssistantRawText != null) {
                    sink.writeUtf8(",{\"role\":\"assistant\",\"content\":")
                    sink.writeJsonString(initialAssistantRawText)
                    sink.writeUtf8("}")
                }
                for (turn in cachedMultiTurns) {
                    sink.writeUtf8(",{\"role\":\"user\",\"content\":")
                    sink.writeJsonString(turn.userText)
                    sink.writeUtf8("},{\"role\":\"assistant\",\"content\":")
                    sink.writeJsonString(turn.assistantRawText)
                    sink.writeUtf8("}")
                }
                if (followUpUserPrompt != null) {
                    sink.writeUtf8(",{\"role\":\"user\",\"content\":")
                    sink.writeJsonString(followUpUserPrompt)
                    sink.writeUtf8("}")
                }
                sink.writeUtf8("]}")
            }
        }
    }

    private fun BufferedSink.writeJsonString(value: String) {
        writeUtf8(JsonPrimitive(value).toString())
    }

    private fun BufferedSink.writeJsonEscapedContent(value: String) {
        var chunkStart = 0
        val len = value.length
        for (i in 0 until len) {
            val ch = value[i]
            val escaped = when {
                ch == '"' -> "\\\""
                ch == '\\' -> "\\\\"
                ch == '\b' -> "\\b"
                ch == '\u000C' -> "\\f"
                ch == '\n' -> "\\n"
                ch == '\r' -> "\\r"
                ch == '\t' -> "\\t"
                ch.code < 0x20 -> "\\u%04x".format(ch.code)
                else -> null
            }
            if (escaped != null) {
                if (i > chunkStart) {
                    writeUtf8(value, chunkStart, i)
                }
                writeUtf8(escaped)
                chunkStart = i + 1
            }
        }
        if (chunkStart < len) {
            writeUtf8(value, chunkStart, len)
        }
    }

    internal fun buildGetRequest(url: String, config: AiProviderConfig): Request {
        val parsedUrl = url.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("AI 接口地址不合法。")
        return Request.Builder()
            .url(parsedUrl)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("Accept", "application/json")
            .applyProviderHeaders(parsedUrl)
            .get()
            .build()
    }

    private fun Request.Builder.applyProviderHeaders(url: HttpUrl): Request.Builder {
        val host = url.host
        if (host.equals("openrouter.ai", ignoreCase = true) ||
            host.endsWith(".openrouter.ai", ignoreCase = true)
        ) {
            header("X-Title", "ChatLens")
        }
        return this
    }

    private suspend fun executeCancellable(
        call: Call,
        maxSuccessBytes: Int,
        apiKey: String,
        forModelsEndpoint: Boolean = false,
    ): String = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(IOException(formatNetworkError(e, apiKey)))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!res.isSuccessful) {
                            val boundedErrorBody = res.body?.let { body ->
                                runCatching { readBoundedUtf8(body, MAX_ERROR_BODY_BYTES, failOnExceed = false) }
                                    .getOrDefault("")
                            }.orEmpty()
                            val extracted = extractErrorMessage(boundedErrorBody)
                                ?: boundedErrorBody.ifBlank { res.message }
                            val safeSnippet = sanitizeErrorText(
                                text = extracted,
                                secret = apiKey,
                                maxLen = MAX_ERROR_MESSAGE_LENGTH,
                            )
                            val unsupportedTemp = isUnsupportedTemperatureError(
                                code = res.code,
                                rawBody = boundedErrorBody,
                                formattedMessage = extracted,
                            )
                            val err = formatHttpError(
                                code = res.code,
                                bodyText = boundedErrorBody,
                                fallbackMessage = res.message,
                                forModelsEndpoint = forModelsEndpoint,
                                secretToRedact = apiKey,
                            )
                            if (cont.isActive) {
                                cont.resumeWithException(HttpApiException(res.code, safeSnippet, err, unsupportedTemp))
                            }
                            return
                        }
                        val body = res.body
                        if (body == null) {
                            if (cont.isActive) {
                                cont.resume("")
                            }
                            return
                        }
                        val bodyText = try {
                            readBoundedUtf8(body, maxSuccessBytes, failOnExceed = true)
                        } catch (ioe: IOException) {
                            if (cont.isActive) {
                                cont.resumeWithException(ioe)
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

    private fun readBoundedUtf8(
        body: ResponseBody,
        maxBytes: Int,
        failOnExceed: Boolean,
    ): String {
        val declared = body.contentLength()
        if (failOnExceed && declared > maxBytes) {
            throw IOException("响应体积超过安全上限（${maxBytes / 1024} KB），已中止读取。")
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buffer = ByteArray(8192)
        var total = 0
        body.byteStream().use { input ->
            while (true) {
                val remaining = if (failOnExceed) (maxBytes - total + 1) else (maxBytes - total)
                if (remaining <= 0) {
                    if (failOnExceed) {
                        throw IOException("响应体积超过安全上限（${maxBytes / 1024} KB），已中止读取。")
                    }
                    break
                }
                val toRead = minOf(buffer.size, remaining)
                val read = input.read(buffer, 0, toRead)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    if (failOnExceed) {
                        throw IOException("响应体积超过安全上限（${maxBytes / 1024} KB），已中止读取。")
                    }
                    val allowed = read - (total - maxBytes)
                    if (allowed > 0) {
                        out.write(buffer, 0, allowed)
                    }
                    break
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toString(charset.name())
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
        return buildJsonObject {
            put("role", "user")
            put("content", userContent)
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
        secretToRedact: String = "",
    ): String {
        val rawApiMessage = extractErrorMessage(bodyText) ?: bodyText.ifBlank { fallbackMessage }
        val apiMessage = sanitizeErrorText(
            text = rawApiMessage,
            secret = secretToRedact,
            maxLen = MAX_ERROR_MESSAGE_LENGTH,
        )
        val lowerMsg = apiMessage.lowercase()
        val looksLikeNoVision = !forModelsEndpoint &&
            (code == 400 || code == 422) &&
            (
                (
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
                    ) ||
                    (
                        (
                            apiMessage.contains("图片") ||
                                apiMessage.contains("视觉") ||
                                apiMessage.contains("多模态")
                            ) &&
                            (
                                apiMessage.contains("不支持") ||
                                    apiMessage.contains("仅支持文本") ||
                                    apiMessage.contains("非多模态")
                                )
                        )
                )

        val hint = when {
            code in 300..399 -> "服务返回重定向，出于安全考虑已禁止自动跟随，请核对 Base URL"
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
        return if (apiMessage.isNotBlank()) "$hint (HTTP $code): $apiMessage" else "$hint (HTTP $code)"
    }

    private fun formatNetworkError(e: IOException, apiKey: String): String {
        val rawMsg = e.message.orEmpty()
        return when {
            e is SSLException ->
                "安全连接（TLS/SSL）失败，请检查系统时间、网络代理或服务证书"
            e is ConnectException ->
                "无法连接到服务端口，请检查服务地址是否已启动或网络代理配置"
            e is UnknownHostException || rawMsg.contains("Unable to resolve host", ignoreCase = true) ->
                "无法解析服务地址，请检查网络或代理设置"
            rawMsg.contains("timeout", ignoreCase = true) ->
                "请求超时，可调大高级设置中的超时时间、切换「标准省流」画质或减少采屏数量后重试"
            e is SocketException ->
                "网络连接中途断开，请检查网络或代理稳定性后重试"
            else -> {
                val safeMsg = sanitizeErrorText(rawMsg, secret = apiKey, maxLen = MAX_ERROR_MESSAGE_LENGTH)
                "网络请求失败：${safeMsg.ifBlank { e.javaClass.simpleName }}"
            }
        }
    }

    private fun extractErrorMessage(bodyText: String): String? = runCatching {
        val root = json.parseToJsonElement(bodyText) as? JsonObject ?: return@runCatching null
        val errorObj = root["error"]
        when (errorObj) {
            is JsonObject -> (errorObj["message"] as? JsonPrimitive)?.contentOrNull
            is JsonPrimitive -> errorObj.contentOrNull
            else -> (root["message"] as? JsonPrimitive)?.contentOrNull
        }?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    internal fun extractAssistantContent(responseBody: String): String {
        val root = runCatching { json.parseToJsonElement(responseBody) as? JsonObject }.getOrNull()
            ?: throw IOException("AI 响应不是合法的 JSON 对象。")
        val choices = root["choices"] as? JsonArray
            ?: throw IOException("响应缺少 choices 字段。")
        val first = choices.firstOrNull() as? JsonObject
            ?: throw IOException("响应 choices 为空。")
        val message = first["message"] as? JsonObject
            ?: throw IOException("响应缺少 message 字段。")
        val contentElem = message["content"]
            ?: throw IOException("响应缺少 content 字段。")

        return when (contentElem) {
            is JsonPrimitive -> contentElem.contentOrNull
                ?: throw IOException("响应 content 内容为空。")
            is JsonArray -> contentElem
                .mapNotNull { item ->
                    val obj = item as? JsonObject ?: return@mapNotNull null
                    (obj["text"] as? JsonPrimitive)?.contentOrNull
                }
                .joinToString("\n")
            else -> contentElem.toString()
        }
    }

    private class HttpApiException(
        val code: Int,
        val safeSnippet: String,
        message: String,
        val unsupportedTemperature: Boolean,
    ) : IOException(message)

    companion object {
        const val MAX_MODELS_RESPONSE_BYTES = 2 * 1024 * 1024
        const val MAX_CHAT_RESPONSE_BYTES = 2 * 1024 * 1024
        const val MAX_ERROR_BODY_BYTES = 8 * 1024
        const val MAX_ERROR_MESSAGE_LENGTH = 200
        const val MAX_TOTAL_IMAGE_BASE64_CHARS = 24L * 1024L * 1024L

        private const val MODELS_CALL_TIMEOUT_SECONDS = 30L
        private const val TEST_CALL_TIMEOUT_SECONDS = 45L

        private val BEARER_TOKEN_REGEX = Regex("""(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+""")
        private val SK_KEY_REGEX = Regex("""\bsk-[A-Za-z0-9._-]{4,}""")
        private val AIZA_KEY_REGEX = Regex("""\bAIza[0-9A-Za-z_-]{8,}""")

        private val FIXED_TEMPERATURE_MODEL_PATTERNS = listOf(
            // o1 / o3 / o4 / o5+ reasoning models (including proxy prefixes/suffixes)
            Regex("""(^|[^a-z0-9])o[1-9]($|[^a-z0-9])"""),
            // GPT-5 / GPT-6+ families, both hyphenated (gpt-5.2, gpt-6.2) and compact (GPT6.2SOL)
            Regex("""(^|[^a-z0-9])gpt[-_.]?([5-9]|\d{2})($|[^a-z0-9]|\d|\.)"""),
        )

        fun isLoopbackUrl(rawUrl: String): Boolean {
            val httpUrl = parseAndValidateBaseUrl(rawUrl).httpUrl ?: return false
            return isLoopbackHost(httpUrl.host)
        }

        fun isSafeAutoFetchUrl(rawUrl: String): Boolean {
            val httpUrl = parseAndValidateBaseUrl(rawUrl).httpUrl ?: return false
            return httpUrl.isHttps || isLoopbackHost(httpUrl.host)
        }

        fun isSafeAutoFetchModelsUrl(config: AiProviderConfig): Boolean =
            isSafeAutoFetchUrl(config.normalizedBaseUrl())

        fun sanitizeErrorText(
            text: String,
            secret: String = "",
            maxLen: Int = MAX_ERROR_MESSAGE_LENGTH,
        ): String {
            if (text.isEmpty() || maxLen <= 0) return ""
            var redacted = text
            val trimmedSecret = secret.trim()
            if (trimmedSecret.length >= 6) {
                redacted = redacted.replace(trimmedSecret, "[REDACTED]")
            }
            redacted = BEARER_TOKEN_REGEX.replace(redacted, "Bearer [REDACTED]")
            redacted = SK_KEY_REGEX.replace(redacted, "[REDACTED_KEY]")
            redacted = AIZA_KEY_REGEX.replace(redacted, "[REDACTED_KEY]")
            return sanitizeTextControlAndBidi(redacted, maxLen = maxLen, preserveNewlines = false)
        }

        // Minimal valid 32x32 white JFIF JPEG (643 bytes) satisfying >=28px vision model minimum bounds.
        internal const val VISION_PROBE_JPEG_BASE64 =
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABALDA4MChAODQ4SERATGCgaGBYWGDEjJR0oOjM9PDkzODdASFxOQERXRTc4UG1RV19iZ2hnPk1xeXBkeFxlZ2P/2wBDARESEhgVGC8aGi9jQjhCY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2P/wAARCAAgACADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD0CiiigAooooAKKKKACiiigD//2Q=="
    }
}
