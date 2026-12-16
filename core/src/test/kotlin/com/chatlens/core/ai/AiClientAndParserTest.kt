package com.chatlens.core.ai

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
        val selected = ChatPresets.resolveStylePrompts(listOf("polite", "humorous", "gentle", "warm"))
        assertEquals(4, selected.size)
        val req = AnalysisRequest(
            frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)),
            preferredStyles = selected,
            personaHint = "项目负责人",
            repliesPerStyle = 3,
        )
        assertEquals(12, req.effectiveReplyCount())
        val prompt = PromptBuilder.buildUserInstruction(req)
        assertTrue(prompt.contains("4 种表达语气"))
        assertTrue(prompt.contains("每种各写 3 条"))
        assertTrue(prompt.contains("机智幽默"))
        assertTrue(prompt.contains("温和委婉"))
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
    fun validatesOrthogonalTaxonomyAndStyleSummaryFormatting() {
        val relationIds = ChatPresets.relationOptions.map { it.id }
        assertEquals(relationIds.size, relationIds.toSet().size)
        assertEquals(ChatPresets.defaultRelationId, ChatPresets.relationOptions.first().id)
        assertEquals("", ChatPresets.relationOptions.first().promptDesc)
        assertTrue(ChatPresets.relationOptions.drop(1).all { it.promptDesc.isNotBlank() })
        assertEquals(ChatPresets.defaultRelationId, ChatPresets.relationById("unknown").id)

        val goalIds = ChatPresets.goalOptions.map { it.id }
        assertEquals(goalIds.size, goalIds.toSet().size)
        assertEquals(ChatPresets.defaultGoalId, ChatPresets.goalOptions.first().id)
        assertEquals("", ChatPresets.goalOptions.first().promptDesc)
        assertTrue(ChatPresets.goalOptions.drop(1).all { it.promptDesc.isNotBlank() })
        assertEquals(ChatPresets.defaultGoalId, ChatPresets.goalById("unknown").id)

        val styleIds = ChatPresets.replyStyleOptions.map { it.id }
        assertEquals(styleIds.size, styleIds.toSet().size)
        assertTrue(ChatPresets.defaultReplyStyleIds.all { it in styleIds.toSet() })
        assertTrue(ChatPresets.legacyGoalStyleIdToGoalId.values.all { it in goalIds.toSet() })

        assertEquals("默认（AI 自动挑 2 种）", ChatPresets.formatSelectedStyleSummary(emptyList()))
        assertEquals("默认（AI 自动挑 2 种）", ChatPresets.formatSelectedStyleSummary(listOf("unknown")))
        assertEquals(
            "稳妥礼貌 · 简洁直接 · 机智幽默",
            ChatPresets.formatSelectedStyleSummary(listOf("polite", "concise", "polite", "humorous")),
        )
    }

    @Test
    fun migratesLegacyGoalStyleIdsWithoutCorruptingTones() {
        val (styles1, goal1) = ChatPresets.migrateLegacyStyleIds(
            savedStyleIds = listOf("chill", "empathetic", "humorous"),
            savedGoalId = null,
        )
        assertEquals(listOf("chill", "humorous"), styles1)
        assertEquals("comfort", goal1)

        val (styles2, goal2) = ChatPresets.migrateLegacyStyleIds(
            savedStyleIds = listOf("decline", "gentle", "unknown"),
            savedGoalId = "push",
        )
        assertEquals(listOf("gentle"), styles2)
        assertEquals("push", goal2)

        val (styles3, goal3) = ChatPresets.migrateLegacyStyleIds(
            savedStyleIds = listOf("humorous"),
            savedGoalId = null,
        )
        assertEquals(listOf("humorous"), styles3)
        assertEquals("auto", goal3)
    }

    @Test
    fun injectsRelationAndGoalIntoUserInstructionOnlyWhenPresent() {
        val fullReq = AnalysisRequest(
            frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)),
            relationHint = ChatPresets.relationById("friend").promptDesc,
            goalHint = ChatPresets.goalById("comfort").promptDesc,
            preferredStyles = ChatPresets.resolveStylePrompts(listOf("humorous")),
            personaHint = "我是学生",
            userInstruction = "今晚一起吃饭",
        )
        val fullPrompt = PromptBuilder.buildUserInstruction(fullReq)
        assertTrue(fullPrompt.contains("【对方关系】"))
        assertTrue(fullPrompt.contains("熟人朋友"))
        assertTrue(fullPrompt.contains("【本次沟通目的"))
        assertTrue(fullPrompt.contains("共情安慰").not())
        assertTrue(fullPrompt.contains("先接住对方情绪"))
        assertTrue(fullPrompt.contains("机智幽默"))
        assertTrue(fullPrompt.contains("【我的身份与额外偏好"))
        assertTrue(fullPrompt.contains("今晚一起吃饭"))

        val autoReq = AnalysisRequest(
            frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)),
        )
        val autoPrompt = PromptBuilder.buildUserInstruction(autoReq)
        assertFalse(autoPrompt.contains("【对方关系】"))
        assertFalse(autoPrompt.contains("【本次沟通目的"))
    }

    @Test
    fun noCapOnSelectedReplyStyles() {
        val ids = listOf("chill", "concise", "short", "humorous", "polite", "warm", "gentle", "sarcastic")
        val selected = ChatPresets.resolveStylePrompts(ids)
        assertEquals(8, selected.size)
        val req = AnalysisRequest(
            frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280)),
            preferredStyles = selected,
        )
        assertEquals(8 * ChatPresets.defaultRepliesPerStyle, req.effectiveReplyCount())
        val prompt = PromptBuilder.buildUserInstruction(req)
        assertTrue(prompt.contains("8 种表达语气"))
        assertTrue(prompt.contains("阴阳怪气"))
        assertTrue(prompt.contains("秒回短句"))
    }

    @Test
    fun presetDataIntegrity() {
        val styleIds = ChatPresets.replyStyleOptions.map { it.id }
        assertEquals(styleIds.size, styleIds.toSet().size)
        assertTrue(ChatPresets.defaultReplyStyleIds.all { it in styleIds.toSet() })

        val groupTitles = ChatPresets.personaChipGroups.map { it.title }
        assertEquals(listOf("我是谁", "额外偏好"), groupTitles)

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
        assertEquals("机智幽默", humorous.label)
        assertTrue(humorous.promptDesc.contains("临场接梗"))
        assertTrue(humorous.promptDesc.contains("Witty & Playful Funny"))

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
        assertFalse(prompt.contains("专属临场接话心法"))
    }

    @Test
    fun injectsHumorousPlaybookAndTemperatureOnlyWhenHumorousActive() {
        val frames = listOf(CapturedFrame(1, 0L, "AAAA", 720, 1280))
        val client = OpenAiVisionClient()

        val humorousReq = AnalysisRequest(
            frames = frames,
            preferredStyles = ChatPresets.resolveStylePrompts(listOf("humorous")),
        )
        val humorousPrompt = PromptBuilder.buildUserInstruction(humorousReq)
        assertTrue(humorousPrompt.contains("「机智幽默」专属临场接话心法"))
        assertTrue(humorousPrompt.contains("严禁照搬示范里的具体意象词"))
        assertTrue(humorousPrompt.contains("严禁复读"))
        assertTrue(client.buildRequestPayload("gpt-4.1-mini", humorousReq).toString().contains("\"temperature\":0.85"))
        assertFalse(client.buildRequestPayload("gpt-5-mini", humorousReq).containsKey("temperature"))
        assertFalse(client.buildRequestPayload("openai/o4-mini", humorousReq).containsKey("temperature"))

        val refineHumorousInstr = ChatPresets.quickRefineOptions.first { it.first == "更幽默" }.second
        val refineReq = AnalysisRequest(
            frames = frames,
            preferredStyles = ChatPresets.resolveStylePrompts(listOf("polite")),
            userInstruction = refineHumorousInstr,
        )
        assertTrue(PromptBuilder.buildUserInstruction(refineReq).contains("「机智幽默」专属临场接话心法"))
        assertTrue(client.buildRequestPayload("gpt-4.1-mini", refineReq).toString().contains("\"temperature\":0.85"))

        val nonHumorousReq = AnalysisRequest(
            frames = frames,
            preferredStyles = ChatPresets.resolveStylePrompts(listOf("polite", "formal")),
        )
        assertFalse(PromptBuilder.buildUserInstruction(nonHumorousReq).contains("「机智幽默」专属临场接话心法"))
        assertTrue(client.buildRequestPayload("gpt-4.1-mini", nonHumorousReq).toString().contains("\"temperature\":0.7"))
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

    @Test
    fun placesStaticContextAndImagesStrictlyBeforeDynamicInstructionsForPrefixCaching() {
        val client = OpenAiVisionClient()
        val frames = listOf(
            CapturedFrame(1, 0L, "IMG1", 1080, 2400),
            CapturedFrame(2, 500L, "IMG2", 1080, 2400),
        )
        val req1 = AnalysisRequest(
            frames = frames,
            ocrTranscript = "[左] 今晚加班吗",
            recognitionMode = RecognitionMode.OCR_AND_VISION,
            preferredStyles = ChatPresets.resolveStylePrompts(listOf("polite")),
            userInstruction = "礼貌拒绝",
        )
        val req2 = req1.copy(
            preferredStyles = ChatPresets.resolveStylePrompts(listOf("humorous")),
            userInstruction = "幽默一点",
        )

        val p1 = client.buildRequestPayload("gpt-4.1-mini", req1, ImageDetailMode.STANDARD)
        val p2 = client.buildRequestPayload("gpt-4.1-mini", req2, ImageDetailMode.STANDARD)

        val c1 = p1["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        val c2 = p2["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray

        // [0] = static OCR text, [1..2] = image_url frames, [3] = dynamic task instructions
        assertEquals(4, c1.size)
        assertEquals("text", c1[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("image_url", c1[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("image_url", c1[2].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("text", c1[3].jsonObject["type"]!!.jsonPrimitive.content)

        // Byte-identical prefix across different dynamic instructions
        assertEquals(c1[0].toString(), c2[0].toString())
        assertEquals(c1[1].toString(), c2[1].toString())
        assertEquals(c1[2].toString(), c2[2].toString())
        assertFalse(c1[0].toString().contains("礼貌拒绝"))
        assertTrue(c1[3].toString().contains("礼貌拒绝"))
        assertTrue(c2[3].toString().contains("幽默一点"))

        // Also holds for VISION_ONLY (no OCR)
        val visionReq = req1.copy(ocrTranscript = "", recognitionMode = RecognitionMode.VISION_ONLY)
        val visionContent = client.buildRequestPayload("gpt-4.1-mini", visionReq)["messages"]!!
            .jsonArray[1].jsonObject["content"]!!.jsonArray
        assertEquals("text", visionContent[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("image_url", visionContent[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("image_url", visionContent[2].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("text", visionContent[3].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun selectsHybridFollowUpStrategyAndInvalidatesOnModeOrDetailChange() {
        val frames = listOf(CapturedFrame(1, 0L, "IMG1", 1080, 2400))
        val initialResult = ChatAnalysisResult(
            summary = "对方问周末去不去露营",
            replies = listOf(ReplySuggestion("稳妥礼貌", "确认", "我看下安排再回你")),
            rawText = """{"summary":"对方问周末去不去露营","keyPoints":[],"openQuestions":[],"replies":[{"style":"稳妥礼貌","intent":"确认","text":"我看下安排再回你"}]}""",
        )

        val ocrSession = AnalysisSession.createFromInitial(
            request = AnalysisRequest(
                frames = frames,
                ocrTranscript = "[左] 周末去露营吗",
                recognitionMode = RecognitionMode.OCR_AND_VISION,
            ),
            imageDetailMode = ImageDetailMode.STANDARD,
            result = initialResult,
        )
        assertEquals(FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY, ocrSession.selectFollowUpStrategy(fromSettingsEdit = false))
        assertEquals(0, ocrSession.sentImagesCountFor(FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY))
        assertEquals(FollowUpStrategy.MULTI_TURN_WITH_CACHE, ocrSession.selectFollowUpStrategy(fromSettingsEdit = true))
        assertEquals(1, ocrSession.sentImagesCountFor(FollowUpStrategy.MULTI_TURN_WITH_CACHE))

        assertTrue(ocrSession.canContinueWith(RecognitionMode.OCR_AND_VISION, ImageDetailMode.STANDARD))
        assertFalse(ocrSession.canContinueWith(RecognitionMode.VISION_ONLY, ImageDetailMode.STANDARD))
        assertFalse(ocrSession.canContinueWith(RecognitionMode.OCR_AND_VISION, ImageDetailMode.HIGH))

        val visionOnlySession = AnalysisSession.createFromInitial(
            request = AnalysisRequest(
                frames = frames,
                ocrTranscript = "",
                recognitionMode = RecognitionMode.VISION_ONLY,
            ),
            imageDetailMode = ImageDetailMode.HIGH,
            result = initialResult,
        )
        assertEquals(FollowUpStrategy.MULTI_TURN_WITH_CACHE, visionOnlySession.selectFollowUpStrategy(fromSettingsEdit = false))
        assertEquals(1, visionOnlySession.sentImagesCountFor(FollowUpStrategy.MULTI_TURN_WITH_CACHE))
    }

    @Test
    fun buildsLightweightAndCachedMultiTurnPayloadsAndCapsHistory() {
        val client = OpenAiVisionClient()
        val frames = listOf(CapturedFrame(1, 0L, "IMG1", 1080, 2400))
        val initReq = AnalysisRequest(
            frames = frames,
            ocrTranscript = "[左] 昨晚又熬夜了\n[右] 是啊",
            recognitionMode = RecognitionMode.OCR_AND_VISION,
            preferredStyles = ChatPresets.resolveStylePrompts(listOf("polite")),
        )
        val initResult = ChatAnalysisResult(
            summary = "对方说起昨晚熬夜",
            keyPoints = listOf("昨晚熬夜"),
            replies = listOf(ReplySuggestion("稳妥礼貌", "关心", "今天早点休息呀")),
            rawText = """{"summary":"对方说起昨晚熬夜","keyPoints":["昨晚熬夜"],"openQuestions":[],"replies":[{"style":"稳妥礼貌","intent":"关心","text":"今天早点休息呀"}]}""",
        )
        var session = AnalysisSession.createFromInitial(initReq, ImageDetailMode.STANDARD, initResult)

        // 1. Lightweight follow-up with "更幽默": zero images, carries OCR + summary + Turn 1 replies, injects playbook & temp 0.85
        val humorousInstr = ChatPresets.quickRefineOptions.first { it.first == "更幽默" }.second
        val followUpHumorous = FollowUpRequest(
            instruction = humorousInstr,
            preferredStyles = ChatPresets.resolveStylePrompts(listOf("polite")),
            fromSettingsEdit = false,
        )
        val humorousPrompt = PromptBuilder.buildFollowUpUserPrompt(followUpHumorous, alreadyHasHumorousPlaybook = false)
        val lightweightPayload = client.buildFollowUpPayload(
            model = "gpt-4.1-mini",
            session = session,
            followUp = followUpHumorous,
            strategy = FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY,
            followUpUserPrompt = humorousPrompt,
        )
        val lightStr = lightweightPayload.toString()
        assertFalse(lightStr.contains("image_url"))
        assertFalse(lightStr.contains("data:image/jpeg"))
        assertTrue(lightStr.contains("昨晚又熬夜了"))
        assertTrue(lightStr.contains("对方说起昨晚熬夜"))
        assertTrue(lightStr.contains("今天早点休息呀"))
        assertTrue(lightStr.contains("「机智幽默」专属临场接话心法"))
        assertTrue(lightStr.contains("\"temperature\":0.85"))

        val lightMsgs = lightweightPayload["messages"]!!.jsonArray
        assertEquals("system", lightMsgs[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("user", lightMsgs[1].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("assistant", lightMsgs[2].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("user", lightMsgs[3].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(4, lightMsgs.size)

        // Record 4 lightweight turns and verify history is capped at MAX_LIGHTWEIGHT_TURNS (3)
        repeat(4) { idx ->
            session = session.recordFollowUp(
                strategy = FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY,
                userPrompt = "要求-$idx",
                rawAssistantText = """{"replies":[{"style":"机智幽默","intent":"接梗","text":"第$idx 版幽默回复"}]}""",
                mergedResult = initResult.copy(replies = listOf(ReplySuggestion("机智幽默", "接梗", "第$idx 版幽默回复"))),
            )
        }
        assertEquals(AnalysisSession.MAX_LIGHTWEIGHT_TURNS, session.lightweightTurns.size)
        assertEquals("要求-1", session.lightweightTurns.first().userText)
        assertEquals("要求-3", session.lightweightTurns.last().userText)

        // 2. Cached multi-turn payload preserves byte-identical Turn-1 system & user (with image) & assistant
        val turn1Payload = client.buildRequestPayload("gpt-4.1-mini", initReq, ImageDetailMode.STANDARD)
        val turn1Messages = turn1Payload["messages"]!!.jsonArray

        val settingsFollowUp = FollowUpRequest(
            instruction = "改约明天下午",
            relationHint = ChatPresets.relationById("friend").promptDesc,
            preferredStyles = ChatPresets.resolveStylePrompts(listOf("chill")),
            fromSettingsEdit = true,
        )
        val settingsPrompt = PromptBuilder.buildFollowUpUserPrompt(settingsFollowUp, alreadyHasHumorousPlaybook = false)
        val cachedPayload = client.buildFollowUpPayload(
            model = "gpt-4.1-mini",
            session = session,
            followUp = settingsFollowUp,
            strategy = FollowUpStrategy.MULTI_TURN_WITH_CACHE,
            followUpUserPrompt = settingsPrompt,
        )
        val cachedMsgs = cachedPayload["messages"]!!.jsonArray
        assertEquals(turn1Messages[0].toString(), cachedMsgs[0].toString())
        assertEquals(turn1Messages[1].toString(), cachedMsgs[1].toString())
        assertEquals("assistant", cachedMsgs[2].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(initResult.rawText, cachedMsgs[2].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(settingsPrompt, cachedMsgs[3].jsonObject["content"]!!.jsonPrimitive.content)

        // Recording a settings edit resets lightweight base and clears lightweight turns
        val updatedReq = initReq.copy(relationHint = settingsFollowUp.relationHint)
        val updatedRes = initResult.copy(
            summary = "已按新设定重新整理",
            replies = listOf(ReplySuggestion("自然随和", "约定时间", "明天下午三点见")),
        )
        session = session.recordFollowUp(
            strategy = FollowUpStrategy.MULTI_TURN_WITH_CACHE,
            userPrompt = settingsPrompt,
            rawAssistantText = """{"summary":"已按新设定重新整理","keyPoints":[],"openQuestions":[],"replies":[{"style":"自然随和","intent":"约定时间","text":"明天下午三点见"}]}""",
            mergedResult = updatedRes,
            updatedSettingsRequest = updatedReq,
        )
        assertTrue(session.lightweightTurns.isEmpty())
        assertEquals(updatedReq, session.lightweightBaseRequest)
        assertEquals(updatedRes, session.lightweightBaseResult)

        // Cap cachedMultiTurns at MAX_CACHED_MULTI_TURNS (2)
        repeat(3) { idx ->
            session = session.recordFollowUp(
                strategy = FollowUpStrategy.MULTI_TURN_WITH_CACHE,
                userPrompt = "续聊-$idx",
                rawAssistantText = "raw-$idx",
                mergedResult = updatedRes,
            )
        }
        assertEquals(AnalysisSession.MAX_CACHED_MULTI_TURNS, session.cachedMultiTurns.size)
        assertEquals("续聊-1", session.cachedMultiTurns.first().userText)
        assertEquals("续聊-2", session.cachedMultiTurns.last().userText)
    }

    @Test
    fun parsesRepliesOnlyFollowUpResponseAndPreservesSummary() {
        val prev = ChatAnalysisResult(
            summary = "对方询问周报什么时候交",
            keyPoints = listOf("本周五下班前"),
            openQuestions = listOf("是否包含下周计划"),
            replies = listOf(ReplySuggestion("稳妥礼貌", "确认", "今晚发你")),
            rawText = "old",
        )
        val repliesOnlyRaw = """{"replies":[{"style":"机智幽默","intent":"轻松接话","text":"正在给周报做最后一次灵魂抛光"}]}"""
        val merged = ResponseParser.parseFollowUp(repliesOnlyRaw, prev, repliesOnly = true)
        assertEquals("对方询问周报什么时候交", merged.summary)
        assertEquals(listOf("本周五下班前"), merged.keyPoints)
        assertEquals(listOf("是否包含下周计划"), merged.openQuestions)
        assertEquals(1, merged.replies.size)
        assertEquals("正在给周报做最后一次灵魂抛光", merged.replies.first().text)

        val plainFallback = ResponseParser.parseFollowUp("可直接回复：收到，马上发。", prev, repliesOnly = true)
        assertTrue(plainFallback.summary.contains("马上发"))
        assertTrue(plainFallback.replies.isEmpty())
    }

    @Test
    fun executesEndToEndMultiTurnFollowUpAndTempFallbackWithMockWebServer() = runTest {
        val server = MockWebServer()
        // Turn 1: initial vision + OCR
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"content":"{\"summary\":\"对方问晚上吃什么\",\"keyPoints\":[\"晚饭未定\"],\"openQuestions\":[],\"replies\":[{\"style\":\"自然随和\",\"intent\":\"随口提议\",\"text\":\"要不去吃火锅\"}]}"}}]}""",
                ),
        )
        // Turn 2: lightweight follow-up ("更幽默")
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"content":"{\"replies\":[{\"style\":\"机智幽默\",\"intent\":\"歪理接梗\",\"text\":\"减肥最怕突击断粮，今晚火锅算温和过渡\"}]}"}}]}""",
                ),
        )
        // Turn 3: temperature rejected -> fallback retry without temperature
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"Unsupported value: 'temperature' is not allowed"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"content":"{\"replies\":[{\"style\":\"机智幽默\",\"intent\":\"更短\",\"text\":\"吃火锅，温和过渡一下\"}]}"}}]}""",
                ),
        )
        server.start()
        try {
            val client = OpenAiVisionClient()
            val config = AiProviderConfig(
                baseUrl = server.url("/v1").toString(),
                apiKey = "sk-test",
                model = "custom-model",
            )
            val initReq = AnalysisRequest(
                frames = listOf(CapturedFrame(1, 0L, "AAAA", 1080, 2400)),
                ocrTranscript = "[左] 晚上吃什么呀",
                recognitionMode = RecognitionMode.OCR_AND_VISION,
            )

            val turn1Res = client.analyze(config, initReq).getOrThrow()
            val req1Body = server.takeRequest().body.readUtf8()
            assertTrue(req1Body.contains("data:image/jpeg;base64,AAAA"))

            val session1 = AnalysisSession.createFromInitial(initReq, ImageDetailMode.STANDARD, turn1Res)

            val humorousFollowUp = FollowUpRequest(
                instruction = ChatPresets.quickRefineOptions.first { it.first == "更幽默" }.second,
                fromSettingsEdit = false,
            )
            val turn2Outcome = client.analyzeFollowUp(config, session1, humorousFollowUp).getOrThrow()
            assertEquals(FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY, turn2Outcome.strategy)
            assertEquals(0, turn2Outcome.sentImagesCount)
            assertEquals("对方问晚上吃什么", turn2Outcome.result.summary)
            assertEquals("减肥最怕突击断粮，今晚火锅算温和过渡", turn2Outcome.result.replies.first().text)

            val req2Body = server.takeRequest().body.readUtf8()
            assertFalse(req2Body.contains("data:image/jpeg"))
            assertFalse(req2Body.contains("image_url"))
            assertTrue(req2Body.contains("要不去吃火锅"))

            // Round 3: asks to shorten Round 2's reply -> sees Round 2 reply & handles temp 400 fallback
            val round3FollowUp = FollowUpRequest(
                instruction = "把刚才那条再改短一点",
                fromSettingsEdit = false,
            )
            val turn3Outcome = client.analyzeFollowUp(config, turn2Outcome.updatedSession, round3FollowUp).getOrThrow()
            assertEquals("吃火锅，温和过渡一下", turn3Outcome.result.replies.first().text)
            assertEquals("对方问晚上吃什么", turn3Outcome.result.summary)

            val req3First = server.takeRequest().body.readUtf8()
            val req3Retry = server.takeRequest().body.readUtf8()
            val parsedReq3 = Json.parseToJsonElement(req3First).jsonObject
            assertTrue(parsedReq3.containsKey("temperature"))
            assertTrue(req3First.contains("今晚火锅算温和过渡"))
            assertFalse(Json.parseToJsonElement(req3Retry).jsonObject.containsKey("temperature"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun ignoresResidualOcrTranscriptStrictlyWhenVisionOnlySelected() {
        val client = OpenAiVisionClient()
        val frames = listOf(
            CapturedFrame(1, 0L, "IMG_ONLY_1", 1080, 2400),
            CapturedFrame(2, 500L, "IMG_ONLY_2", 1080, 2400),
        )
        val req = AnalysisRequest(
            frames = frames,
            ocrTranscript = "[左] 这是上一次缓存的OCR文字不应被发送",
            recognitionMode = RecognitionMode.VISION_ONLY,
        )

        assertEquals("", req.effectiveOcrTranscript())
        assertFalse(req.hasEffectiveOcr())
        assertTrue(req.shouldAttachImages())
        assertEquals(2, req.sentImagesCount())

        val payloadStr = client.buildRequestPayload("gpt-4.1-mini", req, ImageDetailMode.STANDARD).toString()
        assertFalse(payloadStr.contains("不应被发送"))
        assertFalse(payloadStr.contains("本机 OCR 去重整理后的聊天记录"))
        assertTrue(payloadStr.contains("data:image/jpeg;base64,IMG_ONLY_1"))
        assertTrue(payloadStr.contains("data:image/jpeg;base64,IMG_ONLY_2"))

        val session = AnalysisSession.createFromInitial(
            request = req,
            imageDetailMode = ImageDetailMode.STANDARD,
            result = ChatAnalysisResult(summary = "仅识图结果", rawText = "{}"),
        )
        assertEquals(
            FollowUpStrategy.MULTI_TURN_WITH_CACHE,
            session.selectFollowUpStrategy(fromSettingsEdit = false),
        )
        assertEquals(2, session.sentImagesCountFor(FollowUpStrategy.MULTI_TURN_WITH_CACHE))
    }

    @Test
    fun sendsZeroImagesForOcrTextOnlyWhenTranscriptPresentAndFallsBackWhenBlank() {
        val frames = listOf(
            CapturedFrame(1, 0L, "IMG1", 1080, 2400),
            CapturedFrame(2, 400L, "IMG2", 1080, 2400),
        )
        val withOcr = AnalysisRequest(
            frames = frames,
            ocrTranscript = "[左] 周五见",
            recognitionMode = RecognitionMode.OCR_TEXT_ONLY,
        )
        assertTrue(withOcr.hasEffectiveOcr())
        assertFalse(withOcr.shouldAttachImages())
        assertEquals(0, withOcr.sentImagesCount())

        val withoutOcr = withOcr.copy(ocrTranscript = "   ")
        assertFalse(withoutOcr.hasEffectiveOcr())
        assertTrue(withoutOcr.shouldAttachImages())
        assertEquals(2, withoutOcr.sentImagesCount())
    }

    @Test
    fun formatsPreSendModeSummariesAndResultHeaderTagsAcrossAllStates() {
        // OCR_TEXT_ONLY
        val ocrOnlyPending = RecognitionMode.OCR_TEXT_ONLY.describePreSend(
            frameCount = 3,
            ocrCompleted = false,
            ocrCharCount = 0,
        )
        assertFalse(ocrOnlyPending.isWarningHint)
        assertEquals("仅发 OCR", ocrOnlyPending.sendButtonLabel)
        assertTrue(ocrOnlyPending.hintText.contains("正在提字"))

        val ocrOnlyReady = RecognitionMode.OCR_TEXT_ONLY.describePreSend(
            frameCount = 3,
            ocrCompleted = true,
            ocrCharCount = 128,
        )
        assertFalse(ocrOnlyReady.isWarningHint)
        assertEquals("仅发 OCR", ocrOnlyReady.sendButtonLabel)
        assertTrue(ocrOnlyReady.hintText.contains("约 128 字"))

        val ocrOnlyEmpty = RecognitionMode.OCR_TEXT_ONLY.describePreSend(
            frameCount = 3,
            ocrCompleted = true,
            ocrCharCount = 0,
        )
        assertTrue(ocrOnlyEmpty.isWarningHint)
        assertEquals("发送(3图)", ocrOnlyEmpty.sendButtonLabel)
        assertTrue(ocrOnlyEmpty.hintText.contains("自动改发 3 屏原图"))

        // OCR_AND_VISION
        val hybridPending = RecognitionMode.OCR_AND_VISION.describePreSend(
            frameCount = 4,
            ocrCompleted = false,
            ocrCharCount = 0,
        )
        assertFalse(hybridPending.isWarningHint)
        assertEquals("发OCR+4图", hybridPending.sendButtonLabel)
        assertTrue(hybridPending.hintText.contains("正在提字"))

        val hybridReady = RecognitionMode.OCR_AND_VISION.describePreSend(
            frameCount = 4,
            ocrCompleted = true,
            ocrCharCount = 86,
        )
        assertFalse(hybridReady.isWarningHint)
        assertEquals("发OCR+4图", hybridReady.sendButtonLabel)
        assertTrue(hybridReady.hintText.contains("约 86 字"))

        val hybridEmpty = RecognitionMode.OCR_AND_VISION.describePreSend(
            frameCount = 4,
            ocrCompleted = true,
            ocrCharCount = 0,
        )
        assertFalse(hybridEmpty.isWarningHint)
        assertEquals("发OCR+4图", hybridEmpty.sendButtonLabel)
        assertTrue(hybridEmpty.hintText.contains("未识别到文字"))

        // VISION_ONLY
        val visionOnly = RecognitionMode.VISION_ONLY.describePreSend(
            frameCount = 5,
            ocrCompleted = false,
            ocrCharCount = 99,
        )
        assertFalse(visionOnly.isWarningHint)
        assertEquals("发全部5图", visionOnly.sendButtonLabel)
        assertTrue(visionOnly.hintText.contains("直接发送全部 5 屏原图"))

        // Result header tags
        assertEquals(
            "仅OCR",
            RecognitionMode.resultHeaderTag(RecognitionMode.OCR_TEXT_ONLY, hasEffectiveOcr = true, sentImagesCount = 0),
        )
        assertEquals(
            "OCR+图",
            RecognitionMode.resultHeaderTag(RecognitionMode.OCR_AND_VISION, hasEffectiveOcr = true, sentImagesCount = 3),
        )
        assertEquals(
            "识图",
            RecognitionMode.resultHeaderTag(RecognitionMode.VISION_ONLY, hasEffectiveOcr = false, sentImagesCount = 3),
        )
        assertEquals(
            "",
            RecognitionMode.resultHeaderTag(RecognitionMode.VISION_ONLY, hasEffectiveOcr = false, sentImagesCount = 0),
        )
    }

    @Test
    fun injectsLatestSessionFocusRuleAcrossAllModesAndPreservesPrefixCaching() {
        val modes = listOf(
            true to true,
            true to false,
            false to true,
        )
        for ((hasOcr, sendsImages) in modes) {
            val sysPrompt = PromptBuilder.buildSystemPrompt(
                replyCount = 4,
                hasOcrTranscript = hasOcr,
                sendsImages = sendsImages,
            )
            assertTrue(sysPrompt.contains("聚焦最新一段对话"))
            assertTrue(sysPrompt.contains("只分析最下方最新这段对话"))
            assertTrue(sysPrompt.contains("严禁把上方无关的旧对话硬拼或整合"))
        }

        val refineSysPrompt = PromptBuilder.buildLightweightRefineSystemPrompt()
        assertTrue(refineSysPrompt.contains("只针对最新这段对话重写回复"))

        val client = OpenAiVisionClient()
        val frames = listOf(CapturedFrame(1, 0L, "IMG_SEG", 1080, 2400))
        val segmentedOcr = """
            【较早的历史对话（时间间隔较久，默认忽略；仅当下方最新消息明确回指或延续其中事项时才参考）】
            [系统] 昨天 15:00
            [左] 报销单发你了

            【当前最新对话（请默认只针对此段做总结、提取要点并生成回复）】
            [系统] 19:30
            [左] 今晚一起吃火锅吗
        """.trimIndent()
        val req1 = AnalysisRequest(
            frames = frames,
            ocrTranscript = segmentedOcr,
            recognitionMode = RecognitionMode.OCR_AND_VISION,
            userInstruction = "语气轻松点",
        )
        val req2 = req1.copy(userInstruction = "礼貌婉拒")
        val c1 = client.buildRequestPayload("gpt-4.1-mini", req1)["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        val c2 = client.buildRequestPayload("gpt-4.1-mini", req2)["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        assertEquals(c1[0].toString(), c2[0].toString())
        assertEquals(c1[1].toString(), c2[1].toString())
        assertTrue(c1[0].toString().contains("【较早的历史对话"))
        assertTrue(c1[0].toString().contains("【当前最新对话"))
    }
}
