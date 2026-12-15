package com.chatlens.core.ai

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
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
                model = "qwen-vl-max",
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
        } finally {
            server.shutdown()
        }
    }
}
