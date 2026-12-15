package com.chatlens.core.ai

object PromptBuilder {

    fun buildSystemPrompt(
        replyCount: Int = 3,
        hasOcrTranscript: Boolean = false,
        sendsImages: Boolean = true,
    ): String {
        val inputRule = when {
            hasOcrTranscript && sendsImages -> """
1. 聊天文字已由本机高清离线 OCR 提取并按时间顺序去重整理（[左] 多为对方/群友，[右] 多为我方，[系统] 为时间或系统提示），请以 OCR 文字为主准确阅读细节。
2. 同时附带的手机聊天截图用于核对气泡颜色/左右归属、头像昵称、引用关系以及图片/表情包等非文字信息。
3. 忽略顶部手机状态栏、底部输入法、以及画面边缘可能残留的「屏语」悬浮小胶囊。
4. 只依据真实可见的内容做总结，不要编造未出现的事实、数字或承诺；summary 必须直接概括对话主题、关键事实与对方核心诉求，严禁在 summary 中提及「共收到几张截图」「前两张画面相同」「截图有重叠」等采集过程描述。
            """.trimIndent()

            hasOcrTranscript && !sendsImages -> """
1. 你将收到本机高清离线 OCR 提取并按时间顺序去重整理的聊天记录（[左] 多为对方/群友，[右] 多为我方，[系统] 为时间或系统提示）。
2. 请结合上下文语义、时间戳和对话逻辑准确区分发言方，忽略偶发的 OCR 错别字或系统栏杂音。
3. 只依据记录中真实出现的事实做总结，不要编造未出现的数字或承诺；summary 必须直接概括对话主题、关键事实与对方核心诉求，严禁在 summary 中提及采集或截图过程。
            """.trimIndent()

            else -> """
1. 这些截图按时间从旧到新排列，相邻截图之间可能有重叠消息，请自行在心中去重并结合时间戳按真实先后理解上下文。
2. 通常左侧气泡是「对方/群友」，右侧气泡是「我方（用户本人）」；请结合昵称、时间戳和引用回复准确区分发言方，不要张冠李戴。
3. 忽略顶部手机状态栏、底部输入法、以及画面边缘可能残留的「屏语」悬浮小胶囊。
4. 只依据截图中真实可见的内容做总结，不要编造未出现的事实、数字或承诺；summary 必须直接概括对话主题、关键事实与对方核心诉求，严禁在 summary 中提及「共收到几张截图」「前两张画面相同」「截图有重叠」等采集过程描述。
            """.trimIndent()
        }

        return """
你是一名高效、懂分寸的中文手机聊天副驾（屏语 · ChatLens）。
用户会发来手机聊天记录（可能来自微信、企业微信、钉钉、飞书、Telegram 等）。

阅读规则：
$inputRule

输出要求：
请严格只输出一个 JSON 对象，不要包含额外解释或 Markdown 代码块，字段如下：
{
  "summary": "2~3 句精炼总结当前对话脉络与对方核心诉求",
  "keyPoints": ["关键事实、时间、金额、条件或已定事项（无则空数组）"],
  "openQuestions": ["还需我方确认或对方未说清的点（无则空数组）"],
  "replies": [
    {
      "style": "稳妥礼貌",
      "intent": "一句话说明这条回复的策略",
      "text": "可直接复制发送的自然中文聊天回复，简洁口语化，不要套话和长篇大论"
    }
  ]
}
请提供 $replyCount 条风格明显不同的候选回复（例如：稳妥礼貌、简洁直接、温和推进或留余地）。
        """.trimIndent()
    }

    fun buildUserInstruction(request: AnalysisRequest): String {
        val count = request.effectiveReplyCount()
        val hasOcr = request.ocrTranscript.isNotBlank()
        val attachImages = request.frames.isNotEmpty() && (request.recognitionMode.sendsImages || !hasOcr)
        val parts = mutableListOf<String>()

        when {
            hasOcr && attachImages -> {
                parts += "请结合以下本机离线 OCR 去重整理后的聊天记录，并参考附带的 ${request.frames.size} 屏原始截图（用于核对发言方气泡、头像与表情包/配图），直接梳理对话重点并给出 $count 条候选回复供我挑选："
                parts += "【本机 OCR 去重整理后的聊天记录】\n${request.ocrTranscript.trim()}"
            }

            hasOcr && !attachImages -> {
                parts += "以下是本机离线 OCR 去重整理后的聊天记录（按从旧到新排列），请梳理对话重点并给出 $count 条候选回复供我挑选："
                parts += "【本机 OCR 去重整理后的聊天记录】\n${request.ocrTranscript.trim()}"
            }

            else -> {
                parts += "以下是按从旧到新排列的 ${request.frames.size} 屏聊天截图，请梳理对话重点并给出 $count 条候选回复供我挑选（总结内容不要讨论截图张数或重叠）。"
            }
        }

        val styles = request.preferredStyles.map { it.trim() }.filter { it.isNotEmpty() }.take(5)
        if (styles.isNotEmpty()) {
            parts += "请严格按以下我勾选的 ${styles.size} 种回复风格/语气，分别对应生成 1 条候选回复（style 字段使用对应风格名称）："
            styles.forEachIndexed { idx, desc ->
                parts += "${idx + 1}. $desc"
            }
        }
        if (request.personaHint.isNotBlank()) {
            parts += "我的身份/沟通背景补充：${request.personaHint.trim()}"
        }
        if (request.userInstruction.isNotBlank()) {
            parts += "本次回复特别要求：${request.userInstruction.trim()}"
        }
        return parts.joinToString("\n")
    }
}
