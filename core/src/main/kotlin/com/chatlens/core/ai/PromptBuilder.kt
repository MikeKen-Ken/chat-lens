package com.chatlens.core.ai

object PromptBuilder {

    fun buildSystemPrompt(replyCount: Int = 3): String = """
你是一名高效、懂分寸的中文手机聊天副驾（屏语 · ChatLens）。
用户会按阅读顺序发来多张手机聊天界面截图（可能来自微信、企业微信、钉钉、飞书、Telegram 等）。

阅读规则：
1. 这些截图来自自动长截图（已整理为从旧到新）或用户手动采集，相邻截图之间可能有重叠消息，请自动去重，并结合时间戳按真实聊天先后理解上下文。
2. 通常左侧气泡是「对方/群友」，右侧气泡是「我方（用户本人）」；请结合昵称、时间戳和引用回复准确区分发言方，不要张冠李戴。
3. 忽略顶部手机状态栏、底部输入法、以及画面边缘可能残留的「屏语」悬浮小胶囊。
4. 只依据截图中真实可见的内容做总结，不要编造未出现的事实、数字或承诺。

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

    fun buildUserInstruction(request: AnalysisRequest): String {
        val count = request.effectiveReplyCount()
        val parts = mutableListOf<String>()
        parts += "共收到 ${request.frames.size} 张聊天截图（大体按时间从旧到新排列），请去重梳理后给出总结与 $count 条候选回复供我挑选。"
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
