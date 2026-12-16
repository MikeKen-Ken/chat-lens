package com.chatlens.core.ai

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AiClientAndParserTest {

    @Test
    fun parsesFencedJsonResponseCleanly() {
        val raw = """
            ```json
            {
              "summary": "对方确认了周五下午三点碰面，并询问是否需要提前准备报价单。",
              "keyPoints": ["时间：周五 15:00", "对方关注报价单"],
              "openQuestions": ["线上会议还是线下碰面尚未说明"],
              "replies": [
                {
                  "style": "稳妥礼貌",
                  "intent": "确认时间并主动同步报价单安排",
                  "text": "好的，周五下午三点没问题！报价单我周四晚上先发您过目，咱们是线上腾讯会议还是线下见？"
                },
                {
                  "style": "简洁直接",
                  "intent": "快速敲定核心信息",
                  "text": "收到，周五15:00可以，报价单我提前发你，线下还是线上聊？"
                }
              ]
            }
            ```
        """.trimIndent()

        val result = ResponseParser.parse(raw)
        assertEquals("对方确认了周五下午三点碰面，并询问是否需要提前准备报价单。", result.summary)
        assertEquals(2, result.keyPoints.size)
        assertEquals(1, result.openQuestions.size)
        assertEquals(2, result.replies.size)
        assertEquals("稳妥礼貌", result.replies.first().style)
    }

    @Test
    fun fallsBackGracefullyWhenModelReturnsPlainText() {
        val result = ResponseParser.parse("对方希望明天先看初版，你可以回复：没问题，明天中午前发你。")
        assertTrue(result.summary.contains("明天先看初版"))
        assertTrue(result.replies.isEmpty())
    }

    @Test
    fun includesOpenAiAndMajorVisionPresets() {
        val ids = ProviderPresets.all.map { it.id }
        assertTrue("openai" in ids)
        assertTrue("qwen" in ids)
        assertTrue("gemini" in ids)
        assertTrue("doubao" in ids)
        assertTrue("zhipu" in ids)
        assertTrue("moonshot" in ids)
        assertTrue("siliconflow" in ids)
        assertTrue("openrouter" in ids)
        assertTrue("custom" in ids)

        val openai = ProviderPresets.byId("openai")
        assertEquals("https://api.openai.com/v1", openai.baseUrl)
        assertTrue(openai.recommendedModels.isNotEmpty())
    }

    @Test
    fun omitsTemperatureForFixedTemperatureReasoningModels() {
        val client = OpenAiVisionClient()
        val req = AnalysisRequest(frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)))

        val standardPayload = client.buildRequestPayload("gpt-4.1-mini", req, ImageDetailMode.STANDARD)
        assertTrue(standardPayload.containsKey("temperature"))
        assertTrue(standardPayload.toString().contains("\"detail\":\"auto\""))

        val reasoningPayload = client.buildRequestPayload("openai/o4-mini", req, ImageDetailMode.HIGH)
        assertFalse(reasoningPayload.containsKey("temperature"))
        assertTrue(reasoningPayload.toString().contains("\"detail\":\"high\""))

        val gpt5Payload = client.buildRequestPayload("gpt-5-mini", req, ImageDetailMode.STANDARD)
        assertFalse(gpt5Payload.containsKey("temperature"))

        val compactGpt6Payload = client.buildRequestPayload("GPT6.2SOL", req, ImageDetailMode.STANDARD)
        assertFalse(compactGpt6Payload.containsKey("temperature"))

        val prefixedGpt6Payload = client.buildRequestPayload("[vip]gpt-6.2-pro", req, ImageDetailMode.STANDARD)
        assertFalse(prefixedGpt6Payload.containsKey("temperature"))

        val gpt4oPayload = client.buildRequestPayload("gpt-4o", req, ImageDetailMode.STANDARD)
        assertTrue(gpt4oPayload.containsKey("temperature"))
    }

    @Test
    fun retriesWithoutTemperatureWhenUnknownModelRejectsCustomTemperature() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"error":{"message":"Unsupported value: 'temperature' does not support 0.3 with this model. Only the default (1) value is supported."}}""",
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"content":"{\"summary\":\"重试成功\",\"keyPoints\":[],\"openQuestions\":[],\"replies\":[]}"}}]}""",
                ),
        )
        server.start()
        try {
            val client = OpenAiVisionClient()
            val config = AiProviderConfig(
                baseUrl = server.url("/v1").toString(),
                apiKey = "sk-test",
                model = "custom-sol-alias",
            )
            val request = AnalysisRequest(frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)))
            val result = client.analyze(config, request)
            assertTrue(result.isSuccess)
            assertEquals("重试成功", result.getOrThrow().summary)

            val firstReqBody = server.takeRequest().body.readUtf8()
            val secondReqBody = server.takeRequest().body.readUtf8()
            assertTrue(firstReqBody.contains("\"temperature\":0.7"))
            assertFalse(secondReqBody.contains("\"temperature\""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun recognizesCompactNextGenVisionModelsAndUpgradesCachedEntries() {
        val compactGpt6 = ModelCatalogHelper.classifyModelId("GPT6.2SOL")
        assertTrue(compactGpt6.isChatCandidate)
        assertEquals(VisionSupport.LIKELY, compactGpt6.visionSupport)
        assertTrue(compactGpt6.isVisionCandidate)

        val staleCached = listOf(
            RemoteModelInfo(id = "GPT6.2SOL", visionSupport = VisionSupport.UNKNOWN, isChatCandidate = true),
            RemoteModelInfo(id = "my-custom-alias", visionSupport = VisionSupport.UNKNOWN, isChatCandidate = true),
            RemoteModelInfo(id = "deepseek-chat", visionSupport = VisionSupport.UNLIKELY, isChatCandidate = true),
        )
        val upgraded = ModelCatalogHelper.applyVerifiedAndUpdatedRules(
            models = staleCached,
            verifiedVisionModelIds = setOf("my-custom-alias"),
        )
        val sorted = ModelCatalogHelper.sortModels(
            models = upgraded,
            verifiedVisionModelIds = setOf("my-custom-alias"),
        )

        assertEquals("my-custom-alias", sorted.first().id)
        assertEquals(VisionSupport.CONFIRMED, sorted.first().visionSupport)

        val upgradedGpt6 = sorted.first { it.id == "GPT6.2SOL" }
        assertEquals(VisionSupport.LIKELY, upgradedGpt6.visionSupport)
        assertTrue(upgradedGpt6.isVisionCandidate)
    }

    @Test
    fun sendsMultimodalFramesToOpenAiCompatibleEndpoint() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "choices": [
                        {
                          "message": {
                            "content": "{\"summary\":\"对方询问项目排期\",\"keyPoints\":[\"关心上线日期\"],\"openQuestions\":[],\"replies\":[{\"style\":\"稳妥\",\"intent\":\"给出清晰节点\",\"text\":\"目前进度正常，预计下周三提测，有变动我第一时间同步你。\"}]}"
                          }
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )
        server.start()
        try {
            val client = OpenAiVisionClient()
            val config = AiProviderConfig(
                baseUrl = server.url("/v1").toString(),
                apiKey = "test-key",
                model = "gpt-4.1-mini",
                imageDetailMode = ImageDetailMode.HIGH,
            )
            val request = AnalysisRequest(
                frames = listOf(
                    CapturedFrame(1, 0L, "AAAA", 720, 1280),
                    CapturedFrame(2, 900L, "BBBB", 720, 1280),
                ),
                userInstruction = "语气轻松一点",
            )

            val result = client.analyze(config, request)
            assertTrue(result.isSuccess)
            val analysis = result.getOrThrow()
            assertEquals("对方询问项目排期", analysis.summary)
            assertEquals(1, analysis.replies.size)

            val recorded = server.takeRequest()
            assertEquals("/v1/chat/completions", recorded.path)
            assertEquals("Bearer test-key", recorded.getHeader("Authorization"))
            val body = recorded.body.readUtf8()
            assertTrue(body.contains("data:image/jpeg;base64,AAAA"))
            assertTrue(body.contains("data:image/jpeg;base64,BBBB"))
            assertTrue(body.contains("语气轻松一点"))
            assertTrue(body.contains("\"detail\":\"high\""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testsConnectionAndFormatsApiErrorsCleanly() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"model":"gpt-4.1-mini","choices":[{"message":{"content":"OK"}}]}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"Incorrect API key provided"}}"""),
        )
        server.start()
        try {
            val client = OpenAiVisionClient()
            val config = AiProviderConfig(
                baseUrl = server.url("/v1").toString(),
                apiKey = "sk-test",
                model = "gpt-4.1-mini",
            )

            val ok = client.testConnection(config)
            assertTrue(ok.isSuccess)
            assertEquals("gpt-4.1-mini", ok.getOrThrow().modelEcho)
            assertTrue(ok.getOrThrow().visionVerified)
            assertTrue(ok.getOrThrow().latencyMs >= 1L)

            val probeReq = server.takeRequest()
            val probeBody = probeReq.body.readUtf8()
            assertTrue(probeBody.contains("\"type\":\"image_url\""))
            assertTrue(probeBody.contains("data:image/jpeg;base64,"))

            val fail = client.testConnection(config)
            assertTrue(fail.isFailure)
            val msg = fail.exceptionOrNull()?.message.orEmpty()
            assertTrue(msg.contains("HTTP 401"))
            assertTrue(msg.contains("Incorrect API key provided"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun reportsFriendlyErrorWhenModelRejectsImageInput() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"This model does not support image input."}}"""),
        )
        server.start()
        try {
            val client = OpenAiVisionClient()
            val res = client.testConnection(
                AiProviderConfig(
                    baseUrl = server.url("/v1").toString(),
                    apiKey = "sk-test",
                    model = "deepseek-chat",
                ),
            )
            assertTrue(res.isFailure)
            val msg = res.exceptionOrNull()?.message.orEmpty()
            assertTrue(msg.contains("不支持图片识图"))
            assertTrue(msg.contains("HTTP 400"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun fetchesClassifiesAndSortsRemoteModelsWithoutRequiringSelectedModel() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "object": "list",
                      "data": [
                        {"id": "text-embedding-3-large", "owned_by": "openai"},
                        {"id": "deepseek-chat", "owned_by": "deepseek"},
                        {"id": "models/gemini-2.5-flash", "owned_by": "google"},
                        {"id": "gpt-4.1-mini", "owned_by": "openai"},
                        {
                          "id": "anthropic/claude-3.7-sonnet",
                          "owned_by": "anthropic",
                          "architecture": {"input_modalities": ["text", "image"]}
                        },
                        {
                          "id": "custom/text-only-llm",
                          "architecture": {"modality": "text->text"}
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"Not Found"}}"""),
        )
        server.start()
        try {
            val client = OpenAiVisionClient()
            val config = AiProviderConfig(
                baseUrl = server.url("/v1/chat/completions").toString(),
                apiKey = "sk-test",
                model = "", // Empty model must still allow fetching model list
            )
            val result = client.fetchModels(config, recommendedModelIds = listOf("gpt-4.1-mini"))
            assertTrue(result.isSuccess)
            val listRes = result.getOrThrow()
            assertEquals(6, listRes.models.size)

            val recorded = server.takeRequest()
            assertEquals("/v1/models", recorded.path)
            assertEquals("GET", recorded.method)
            assertEquals("Bearer sk-test", recorded.getHeader("Authorization"))

            // Recommended model is ranked first.
            assertEquals("gpt-4.1-mini", listRes.models.first().id)

            val claude = listRes.models.first { it.id == "anthropic/claude-3.7-sonnet" }
            assertEquals(VisionSupport.CONFIRMED, claude.visionSupport)

            // Gemini "models/" prefix is stripped.
            val gemini = listRes.models.first { it.id == "gemini-2.5-flash" }
            assertEquals(VisionSupport.LIKELY, gemini.visionSupport)

            val textOnly = listRes.models.first { it.id == "custom/text-only-llm" }
            assertEquals(VisionSupport.UNLIKELY, textOnly.visionSupport)

            val embed = listRes.models.first { it.id == "text-embedding-3-large" }
            assertFalse(embed.isChatCandidate)

            // Cache roundtrip preserves all entries.
            val encoded = ModelCatalogHelper.encodeCache(listRes.models)
            val decoded = ModelCatalogHelper.decodeCache(encoded)
            assertEquals(listRes.models, decoded)

            // 404 on /models yields actionable fallback message.
            val notSupported = client.fetchModels(config)
            assertTrue(notSupported.isFailure)
            assertTrue(notSupported.exceptionOrNull()?.message.orEmpty().contains("/models"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun toleratesNonPrimitiveModelMetadataNullEchoAndContextNaming() = runTest {
        val rawModels = """
            {
              "data": [
                {
                  "id": "my-long-context-model",
                  "owner": {"name": "custom-org"},
                  "vision": {"enabled": true},
                  "modalities": [{"type": "image"}, "image"]
                }
              ]
            }
        """.trimIndent()
        val parsed = ModelCatalogHelper.parseModelsResponse(rawModels)
        assertEquals(1, parsed.size)
        assertEquals("my-long-context-model", parsed.first().id)
        assertEquals(VisionSupport.CONFIRMED, parsed.first().visionSupport)

        val contextClassified = ModelCatalogHelper.classifyModelId("custom-long-context-v1")
        assertEquals(VisionSupport.UNKNOWN, contextClassified.visionSupport)

        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"model":null,"choices":[{"message":{"content":"OK"}}]}"""),
        )
        server.start()
        try {
            val client = OpenAiVisionClient()
            val res = client.testConnection(
                AiProviderConfig(
                    baseUrl = server.url("/v1").toString(),
                    apiKey = "sk-test",
                    model = "gpt-4.1-mini",
                ),
            )
            assertTrue(res.isSuccess)
            assertEquals("gpt-4.1-mini", res.getOrThrow().modelEcho)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun normalizesChatAndModelsEndpointsAcrossCommonUrlForms() {
        val fromV1 = AiProviderConfig(baseUrl = "https://proxy.example.com/v1/", apiKey = "k", model = "m")
        assertEquals("https://proxy.example.com/v1/chat/completions", fromV1.normalizedEndpoint())
        assertEquals("https://proxy.example.com/v1/models", fromV1.normalizedModelsEndpoint())

        val fromChat = AiProviderConfig(baseUrl = "https://proxy.example.com/v1/chat/completions", apiKey = "k", model = "m")
        assertEquals("https://proxy.example.com/v1/chat/completions", fromChat.normalizedEndpoint())
        assertEquals("https://proxy.example.com/v1/models", fromChat.normalizedModelsEndpoint())

        val fromModels = AiProviderConfig(baseUrl = "https://proxy.example.com/v1/models", apiKey = "k", model = "m")
        assertEquals("https://proxy.example.com/v1/chat/completions", fromModels.normalizedEndpoint())
        assertEquals("https://proxy.example.com/v1/models", fromModels.normalizedModelsEndpoint())
    }

    @Test
    fun injectsMultiSelectedReplyStylesIntoPromptAndReplyCount() {
        val selected = ChatPresets.resolveStylePrompts(listOf("polite", "humorous", "decline", "warm"))
        assertEquals(4, selected.size)
        val req = AnalysisRequest(
            frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)),
            preferredStyles = selected,
            personaHint = "项目负责人",
            repliesPerStyle = 3,
        )
        assertEquals(12, req.effectiveReplyCount())
        val prompt = PromptBuilder.buildUserInstruction(req)
        assertTrue(prompt.contains("4 种回复风格/语气"))
        assertTrue(prompt.contains("每种各写 3 条"))
        assertTrue(prompt.contains("轻松幽默"))
        assertTrue(prompt.contains("礼貌婉拒"))
        assertTrue(prompt.contains("项目负责人"))
    }

    @Test
    fun returnsFailureInsteadOfThrowingOnInvalidUrlOrApiKeyCharacters() = runTest {
        val client = OpenAiVisionClient()
        val missingScheme = client.testConnection(
            AiProviderConfig(baseUrl = "api.openai.com/v1", apiKey = "sk-valid", model = "gpt-4.1-mini"),
        )
        assertTrue(missingScheme.isFailure)
        assertTrue(missingScheme.exceptionOrNull()?.message.orEmpty().contains("http"))

        val badKey = client.testConnection(
            AiProviderConfig(baseUrl = "https://api.openai.com/v1", apiKey = "sk-中文\nkey", model = "gpt-4.1-mini"),
        )
        assertTrue(badKey.isFailure)
        assertTrue(badKey.exceptionOrNull()?.message.orEmpty().contains("API Key"))

        val invalidUrlInAnalyze = client.analyze(
            AiProviderConfig(baseUrl = "https://bad host/v1", apiKey = "sk-valid", model = "gpt-4.1-mini"),
            AnalysisRequest(frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280))),
        )
        assertTrue(invalidUrlInAnalyze.isFailure)
    }

    @Test
    fun validatesScenePresetsMatchingAndStyleSummaryFormatting() {
        val knownStyleIds = ChatPresets.replyStyleOptions.map { it.id }.toSet()
        val seenIds = mutableSetOf<String>()
        for (preset in ChatPresets.scenePresets) {
            assertTrue(preset.id.isNotBlank())
            assertTrue(seenIds.add(preset.id))
            assertTrue(preset.styleIds.size in 1..5)
            assertTrue(preset.styleIds.all { it in knownStyleIds })
        }

        val clientPreset = ChatPresets.scenePresets.first { it.id == "client" }
        assertEquals(
            "client",
            ChatPresets.matchScenePresetId(
                selectedStyleIds = clientPreset.styleIds.reversed(),
                personaHint = "  ${clientPreset.personaHint}  ",
            ),
        )
        assertNull(
            ChatPresets.matchScenePresetId(
                selectedStyleIds = clientPreset.styleIds + "warm",
                personaHint = clientPreset.personaHint,
            ),
        )
        assertNull(
            ChatPresets.matchScenePresetId(
                selectedStyleIds = clientPreset.styleIds,
                personaHint = "${clientPreset.personaHint}，补充限制",
            ),
        )

        assertEquals("默认（AI 按场景挑 2 种）", ChatPresets.formatSelectedStyleSummary(emptyList()))
        assertEquals("默认（AI 按场景挑 2 种）", ChatPresets.formatSelectedStyleSummary(listOf("unknown")))
        assertEquals(
            "稳妥礼貌 · 简洁直接 · 轻松幽默",
            ChatPresets.formatSelectedStyleSummary(listOf("polite", "concise", "polite", "humorous")),
        )
    }

    @Test
    fun noCapOnSelectedReplyStyles() {
        val ids = listOf("chill", "concise", "short", "humorous", "polite", "buffer", "empathetic", "sarcastic")
        val selected = ChatPresets.resolveStylePrompts(ids)
        assertEquals(8, selected.size)
        val req = AnalysisRequest(
            frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)),
            preferredStyles = selected,
        )
        assertEquals(8 * ChatPresets.defaultRepliesPerStyle, req.effectiveReplyCount())
        val prompt = PromptBuilder.buildUserInstruction(req)
        assertTrue(prompt.contains("8 种回复风格/语气"))
        assertTrue(prompt.contains("阴阳怪气"))
        assertTrue(prompt.contains("秒回短句"))
    }

    @Test
    fun presetDataIntegrity() {
        val styleIds = ChatPresets.replyStyleOptions.map { it.id }
        assertEquals(styleIds.size, styleIds.toSet().size)
        val groupSet = ChatPresets.replyStyleGroups.toSet()
        assertTrue(ChatPresets.replyStyleOptions.all { it.group in groupSet })
        assertTrue(ChatPresets.defaultReplyStyleIds.all { it in styleIds.toSet() })

        val allPrompts = ChatPresets.personaChipGroups.flatMap { it.chips }.map { it.second }
        assertEquals(allPrompts.size, allPrompts.toSet().size)
        for (prompt in allPrompts) {
            assertFalse(prompt.contains('；'))
            assertFalse(prompt.contains(';'))
            assertFalse(prompt.contains('\n'))
        }

        val legacyPrompts = listOf(
            "职场沟通，礼貌干练、重点清晰",
            "我是项目负责人，不轻易承诺死时间",
            "对方是客户或合作方，注重专业度与分寸感",
            "熟人朋友间聊天，自然口语化不端着",
        )
        assertTrue(legacyPrompts.all { it in allPrompts })
    }

    @Test
    fun personaSplitIntoBulletLinesAndHumanToneSystemPrompt() {
        val req = AnalysisRequest(
            frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)),
            personaHint = "我是学生，语气年轻随意一些；对方是我的领导，尊重但不卑微，先说结论",
        )
        val userPrompt = PromptBuilder.buildUserInstruction(req)
        assertTrue(userPrompt.contains("- 我是学生，语气年轻随意一些"))
        assertTrue(userPrompt.contains("- 对方是我的领导，尊重但不卑微，先说结论"))

        val sysPrompt = PromptBuilder.buildSystemPrompt()
        assertTrue(sysPrompt.contains("像真人发消息"))
        assertTrue(sysPrompt.contains("禁止 AI 味"))
    }

    @Test
    fun humorousDefaultAndRepliesPerStyle() {
        assertEquals(listOf("humorous"), ChatPresets.defaultReplyStyleIds)
        val humorous = ChatPresets.replyStyleOptions.first { it.id == "humorous" }
        assertTrue(humorous.promptDesc.contains("好笑"))
        assertTrue(humorous.promptDesc.contains("Funny"))

        assertEquals(3, ChatPresets.normalizeRepliesPerStyle(2))
        assertEquals(4, ChatPresets.normalizeRepliesPerStyle(4))
        assertEquals(5, ChatPresets.normalizeRepliesPerStyle(9))

        val req = AnalysisRequest(
            frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)),
            repliesPerStyle = 5,
        )
        assertEquals(10, req.effectiveReplyCount())
        val prompt = PromptBuilder.buildUserInstruction(req)
        assertTrue(prompt.contains("自己挑 2 种"))
        assertTrue(prompt.contains("每种各写 5 条"))
    }

    @Test
    fun buildsHybridOcrVisionAndTextOnlyPayloadsProperly() {
        val client = OpenAiVisionClient()
        val frames = listOf(CapturedFrame(1, 0L, "AAAA", 1080, 2400))

        // 1. OCR + Vision: sends both OCR transcript and image_url, and forbids mentioning frame count in summary
        val hybridReq = AnalysisRequest(
            frames = frames,
            ocrTranscript = "[右] 有新项目应该会好点吧\n[左] 美术不加不行，东西太多了",
            recognitionMode = RecognitionMode.OCR_AND_VISION,
        )
        val hybridPayload = client.buildRequestPayload("gpt-4.1-mini", hybridReq, ImageDetailMode.STANDARD)
        val hybridStr = hybridPayload.toString()
        assertTrue(hybridStr.contains("本机 OCR 去重整理后的聊天记录"))
        assertTrue(hybridStr.contains("美术不加不行"))
        assertTrue(hybridStr.contains("data:image/jpeg;base64,AAAA"))
        assertTrue(hybridStr.contains("严禁在 summary 中提及"))

        // 2. OCR_TEXT_ONLY with transcript: sends pure text user content (no image_url)
        val ocrOnlyReq = hybridReq.copy(recognitionMode = RecognitionMode.OCR_TEXT_ONLY)
        val ocrOnlyPayload = client.buildRequestPayload("deepseek-chat", ocrOnlyReq, ImageDetailMode.STANDARD)
        val ocrOnlyStr = ocrOnlyPayload.toString()
        assertTrue(ocrOnlyStr.contains("美术不加不行"))
        assertFalse(ocrOnlyStr.contains("image_url"))
        assertFalse(ocrOnlyStr.contains("data:image/jpeg"))

        // 3. OCR_TEXT_ONLY with blank OCR falls back to attaching images so analysis still works
        val emptyOcrFallbackReq = ocrOnlyReq.copy(ocrTranscript = "")
        val fallbackPayload = client.buildRequestPayload("gpt-4.1-mini", emptyOcrFallbackReq, ImageDetailMode.STANDARD)
        assertTrue(fallbackPayload.toString().contains("data:image/jpeg;base64,AAAA"))
    }
}
