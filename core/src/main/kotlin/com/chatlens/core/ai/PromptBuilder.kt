package com.chatlens.core.ai

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object PromptBuilder {

    private val humorousPlaybook: String = """
【「机智幽默」专属临场接话心法（仅对「机智幽默」或「更幽默」的回复生效）】
- 核心原则：幽默必须从对方刚说的「具体词/状态/事件」里现长出来，先顺着接住对方情绪，再轻巧转个弯；像熟人随手打出的自然口语，绝不背网络段子或微博金句。如有指定沟通目的，所有包袱都必须服务于该目的。原对话是什么语言就用什么语言接梗。
- 招式分路（同批「机智幽默」的几条必须各自用不同招式，禁止撞套路）：
  1. 意象类比延展：把对方当下的状态比成一个生活里具体的物件或系统，再顺着这个物件的属性多推半步（思路示范：熬夜没睡好 →「像一节快耗干的干电池，关键干电池还充不了电，只能靠咖啡硬撑」）。
  2. 超具体画面推演：不泛泛安慰，顺着对方的话当真往下想一步，点出一个让人拍案的真实细节画面（思路示范：没带伞遇大雨 →「此刻楼道口最大难题：跑过去湿一半，还是慢慢走湿透但体面」）。
  3. 反常识一本正经歪理：用正经逻辑把倒霉事或小尴尬重新定义成合理、赚了或有仪式感（思路示范：立减脂旗又吃火锅 →「减肥最忌讳突然断粮，你这叫平缓过渡，给身体一个心理准备」）。
  4. 歪角度曲解 / 温和跑偏：不按常规思路劝或哄，轻巧抓住话里一个小词拐到意想不到的角度（思路示范：吃火锅破戒 →「火锅不算违规，里面不是有青菜吗，你就当吃了一大锅热沙拉」）。
  5. 自嘲抱团（备选）：拉自己一起下水站在对方同一阵线，轻松化解尴尬。
- 写法铁律：
  - intent 字段先按「招式名：抓对方哪个具体词/状态 → 怎么转弯」拆解思路，再写 text。
  - 思路示范仅演示转弯逻辑，必须针对当前对话另找全新意象和表达，严禁照搬示范里的具体意象词（如电池、充电、热沙拉、淋雨等），也严禁复读「你现在是不是正…」「往好处想…」等固定开头句式。
  - 严禁网络烂梗、打工人鸡汤和尬词（禁止「哈哈好的」「笑死我了」「多喝热水」「灵魂出窍」「带薪拉屎/带薪年假」「[狗头]保命」这类强行搞笑或提醒对方好笑的套话）。
  - 句长克制在 12~35 字，自然松弛，不解释笑点。
  - 分寸随「对方关系」自动调节：朋友/伴侣/暧昧对象可以脑洞更大更俏皮；同事/领导/客户/长辈保持温和类比与轻巧圆场，绝不冒犯或拆台。
    """.trimIndent()

    private val latestSessionFocusRule: String = """
聚焦最新一段对话（非常重要）：
- 聊天界面上方经常残留几小时前、昨天、几天前甚至更早的旧对话（通常由日期/时间分隔条隔开，或与下方消息明显属于两个独立话题）。
- 若上下两段对话时间间隔较久，或内容上明显属于两个无关的话题（哪怕上方旧对话的日期已被滑出屏幕顶部），**只分析最下方最新这段对话/最新消息**；若记录已标出「较早的历史对话」与「当前最新对话」，默认只分析「当前最新对话」。
- summary、keyPoints、openQuestions 和 replies 都必须只围绕当前最新这段对话输出，**严禁把上方无关的旧对话硬拼或整合进摘要、要点或回复里**，也不要在 summary 中提及「上方还有一段无关的旧聊天」。
- 只有当下方最新消息明确回指、追问或延续上方较早内容（如「看完了吗」「上次那个事怎么样了」「按之前说的办」或引用回复旧消息），或用户额外要求明确指定总结全部历史时，才参考上方相关上下文；即便如此，摘要与回复重心仍落在最新消息上。
- 观察双方关系和模仿「我方」平时说话习惯时，可轻微参考上方聊天的熟悉度与口吻，但绝不把旧话题内容带入回复。
    """.trimIndent()

    private val sharedHumanReplyRules: String = """
写回复的原则（最重要）：
1. 像真人发消息：回复会被直接复制进聊天框发出去，必须像用户本人随手打的字，不能是客服腔、公文腔或 AI 助手腔。
2. 跟着对话的调子走：先看这段聊天的语气、熟悉程度、句子长短、标点和表情习惯，尤其是「我方」（[右] 或右侧气泡）以前怎么说话，尽量模仿我方的用词、语气词（比如 哈哈、嗯嗯、好滴、～）和长度。对方随意就随意，对方正式再稍微正式一点。
3. 要短：大多数情况 1~2 句，一般不超过 40 字。可以用口语和语气词，可以省略主语，句末可以不加句号。如果自然的说法是连发两三条短消息，可以在 text 里用换行分开。
4. 禁止 AI 味：不要用「您好」「亲」「感谢您的耐心」「非常理解您的感受」「希望对你有帮助」「如有问题随时联系」「首先/其次/综上所述」这类套话和书面连接词；不要排比，不要总结陈词，不要复述对方的话；称呼和敬语跟着原对话走（对方没用「您」就别用）。只有选中的风格明确要求正式（比如「专业正式」）时，才可以书面一些。
5. 有内容：接住对方最后一个真正需要回应的点（问题、请求或情绪），给出具体的态度或信息，不要空洞地「好的收到」敷衍（除非这种风格本身就是极简秒回）。
6. 不替用户乱承诺：聊天里没出现的时间、金额、结果不要编，可以用「我确认下」「晚点回你」这类自然的说法留个口子。
7. 每条候选都要真的不一样：同一种风格下的几条也要换不同的梗、角度或说法，不要同一句话换几个词。
8. emoji：我方平时常用就可以自然带一两个，没用过就别硬加；也可以用 [捂脸][旺柴] 这类微信表情文字。
    """.trimIndent()

    fun buildSystemPromptForRequest(request: AnalysisRequest): String {
        val hasOcr = request.hasEffectiveOcr()
        val attachImages = request.shouldAttachImages()
        return buildSystemPrompt(
            replyCount = request.effectiveReplyCount(),
            hasOcrTranscript = hasOcr,
            sendsImages = attachImages,
        )
    }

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
你是「屏语 · ChatLens」，用户身边最会聊天的朋友兼嘴替。用户会把手机聊天记录（微信、企业微信、钉钉、飞书、Telegram 等）发给你，你帮他看懂对方在说什么，再替他想几条能直接发出去的回复。

阅读规则：
$inputRule

$latestSessionFocusRule

$sharedHumanReplyRules

输出要求：
只输出一个 JSON 对象，不要任何额外解释，也不要 Markdown 代码块：
{
  "summary": "2~3 句大白话讲清楚当前最新这段聊天在聊什么、对方想要什么（无关的较早历史对话不要写进来）",
  "keyPoints": ["仅提取当前最新这段对话里的关键事实、时间、金额、条件或已定事项（没有就给空数组，不要混入无关旧对话）"],
  "openQuestions": ["仅列出当前最新这段对话里还需要我方确认或对方没说清的点（没有就给空数组）"],
  "replies": [
    {
      "style": "对应的风格名称",
      "intent": "一句话说明这条回复的思路",
      "text": "可以直接复制发送的回复原文"
    }
  ]
}
replies 数组里同一风格的几条请连续排列。
一共给出 $replyCount 条候选回复。
        """.trimIndent()
    }

    fun buildStaticContextText(request: AnalysisRequest): String {
        val ocrText = request.effectiveOcrTranscript()
        val hasOcr = ocrText.isNotEmpty()
        val attachImages = request.shouldAttachImages()
        return when {
            hasOcr && attachImages -> {
                "以下是本机离线 OCR 去重整理后的聊天记录，并附带 ${request.frames.size} 屏原始截图（用于核对发言方气泡、头像与表情包/配图）：\n【本机 OCR 去重整理后的聊天记录】\n$ocrText"
            }

            hasOcr && !attachImages -> {
                "以下是本机离线 OCR 去重整理后的聊天记录（按从旧到新排列）：\n【本机 OCR 去重整理后的聊天记录】\n$ocrText"
            }

            else -> {
                "以下是按从旧到新排列的 ${request.frames.size} 屏聊天截图（总结内容不要讨论截图张数或重叠）。"
            }
        }
    }

    fun buildTaskInstructionText(request: AnalysisRequest): String {
        val count = request.effectiveReplyCount()
        val parts = mutableListOf<String>()
        parts += "请结合以上聊天内容，梳理对话重点并给出 $count 条候选回复供我挑选："

        if (request.relationHint.isNotBlank()) {
            parts += "【对方关系】${request.relationHint.trim()}"
        }
        if (request.goalHint.isNotBlank()) {
            parts += "【本次沟通目的（所有候选回复都必须围绕这个目的展开）】${request.goalHint.trim()}"
        }

        val per = request.perStyleCount()
        val styles = request.preferredStyles.map { it.trim() }.filter { it.isNotEmpty() }
        if (styles.isNotEmpty()) {
            parts += "这次请按我选的 ${styles.size} 种表达语气，每种各写 $per 条（共 ${styles.size * per} 条，style 字段填冒号前的语气名称）："
            styles.forEachIndexed { idx, desc ->
                parts += "${idx + 1}. $desc"
            }
        } else {
            parts += "我没指定表达语气，你结合对方关系、沟通目的和这段聊天的氛围，自己挑 2 种最合适、彼此差异明显的语气，每种各写 $per 条，style 填你选的语气名。"
        }
        if (request.usesHumorousStyle()) {
            parts += humorousPlaybook
        }
        appendPersonaItems(parts, request.personaHint)
        if (request.userInstruction.isNotBlank()) {
            parts += "这次的额外要求（优先级最高）：${request.userInstruction.trim()}"
        }
        return parts.joinToString("\n")
    }

    fun buildUserInstruction(request: AnalysisRequest): String =
        "${buildStaticContextText(request)}\n${buildTaskInstructionText(request)}"

    fun buildLightweightRefineSystemPrompt(): String = """
你是「屏语 · ChatLens」，用户身边最会聊天的朋友兼嘴替。
用户已整理好原始聊天记录、对话脉络及上一轮候选回复，请直接按用户新要求重写候选回复，避免重复上一轮已经给过的句子。
如聊天记录中包含较早的历史对话与当前最新对话，只针对最新这段对话重写回复，不要混入无关旧话题。

$sharedHumanReplyRules

输出要求：
只输出一个 JSON 对象，不要任何额外解释，也不要 Markdown 代码块，也不要输出 summary / keyPoints / openQuestions：
{
  "replies": [
    {
      "style": "对应的风格名称",
      "intent": "一句话说明这条回复的思路",
      "text": "可以直接复制发送的回复原文"
    }
  ]
}
replies 数组里同一风格的几条请连续排列。
    """.trimIndent()

    fun buildLightweightBaseUserPrompt(
        baseRequest: AnalysisRequest,
        baseResult: ChatAnalysisResult,
    ): String {
        val parts = mutableListOf<String>()
        parts += "【本机 OCR 去重整理后的聊天记录】\n${baseRequest.effectiveOcrTranscript()}"

        val contextLines = mutableListOf<String>()
        if (baseResult.summary.isNotBlank()) {
            contextLines += "对话摘要：${baseResult.summary.trim()}"
        }
        if (baseResult.keyPoints.isNotEmpty()) {
            contextLines += "关键信息：${baseResult.keyPoints.joinToString("；")}"
        }
        if (baseResult.openQuestions.isNotEmpty()) {
            contextLines += "待确认点：${baseResult.openQuestions.joinToString("；")}"
        }
        if (contextLines.isNotEmpty()) {
            parts += "【已整理的对话脉络】\n${contextLines.joinToString("\n")}"
        }
        if (baseRequest.relationHint.isNotBlank()) {
            parts += "【对方关系】${baseRequest.relationHint.trim()}"
        }
        if (baseRequest.goalHint.isNotBlank()) {
            parts += "【沟通目的】${baseRequest.goalHint.trim()}"
        }
        appendPersonaItems(parts, baseRequest.personaHint)
        parts += "请基于以上聊天记录给出候选回复。"
        return parts.joinToString("\n")
    }

    fun formatRepliesAsJson(replies: List<ReplySuggestion>): String =
        buildJsonObject {
            put(
                "replies",
                buildJsonArray {
                    for (reply in replies) {
                        add(
                            buildJsonObject {
                                put("style", reply.style)
                                put("intent", reply.intent)
                                put("text", reply.text)
                            },
                        )
                    }
                },
            )
        }.toString()

    fun buildFollowUpUserPrompt(
        followUp: FollowUpRequest,
        alreadyHasHumorousPlaybook: Boolean,
    ): String {
        val count = followUp.effectiveReplyCount()
        val parts = mutableListOf<String>()
        val styles = followUp.preferredStyles.map { it.trim() }.filter { it.isNotEmpty() }
        val per = followUp.perStyleCount()

        if (followUp.repliesOnly) {
            parts += "请保留以上对话背景，基于上一轮给出的回复按以下新要求重新生成 $count 条候选回复（避免重复上一轮已经写过的句子）："
            if (followUp.instruction.isNotBlank()) {
                parts += "本次修改要求（优先级最高）：${followUp.instruction.trim()}"
            }
            if (followUp.relationHint.isNotBlank()) {
                parts += "【对方关系】${followUp.relationHint.trim()}"
            }
            if (followUp.goalHint.isNotBlank()) {
                parts += "【本次沟通目的（所有候选回复都必须围绕这个目的展开）】${followUp.goalHint.trim()}"
            }
            if (styles.isNotEmpty()) {
                parts += "基础表达语气参考：${styles.joinToString("；")}"
            }
            if (followUp.instruction.isNotBlank()) {
                parts += "优先以本次修改要求为准，style 字段写最贴合本次要求的语气名，共 $count 条，同一语气连续排列。"
            }
            if (followUp.usesHumorousStyle() && !alreadyHasHumorousPlaybook) {
                parts += humorousPlaybook
            }
            appendPersonaItems(parts, followUp.personaHint)
            parts += "本次只需重新生成回复，只输出一个 JSON 对象（不要 Markdown 代码块、不要重新输出 summary）：{\"replies\":[{\"style\":\"...\",\"intent\":\"...\",\"text\":\"...\"}]}"
        } else {
            parts += "我调整了这次的回复设定，请延续上面的聊天记录重新整理并生成 $count 条候选回复（避免与上一轮雷同）："
            if (followUp.relationHint.isNotBlank()) {
                parts += "【对方关系】${followUp.relationHint.trim()}"
            }
            if (followUp.goalHint.isNotBlank()) {
                parts += "【本次沟通目的（所有候选回复都必须围绕这个目的展开）】${followUp.goalHint.trim()}"
            }
            if (styles.isNotEmpty()) {
                parts += "这次请按我选的 ${styles.size} 种表达语气，每种各写 $per 条（共 ${styles.size * per} 条，style 字段填冒号前的语气名称）："
                styles.forEachIndexed { idx, desc ->
                    parts += "${idx + 1}. $desc"
                }
            } else {
                parts += "我没指定表达语气，你结合对方关系、沟通目的和这段聊天的氛围，自己挑 2 种最合适、彼此差异明显的语气，每种各写 $per 条，style 填你选的语气名。"
            }
            if (followUp.usesHumorousStyle() && !alreadyHasHumorousPlaybook) {
                parts += humorousPlaybook
            }
            appendPersonaItems(parts, followUp.personaHint)
            if (followUp.instruction.isNotBlank()) {
                parts += "这次的额外要求（优先级最高）：${followUp.instruction.trim()}"
            }
            parts += "请只输出一个完整 JSON 对象（不要 Markdown 代码块），包含 summary、keyPoints、openQuestions 和共 $count 条 replies（同一语气连续排列）。"
        }
        return parts.joinToString("\n")
    }

    private fun appendPersonaItems(parts: MutableList<String>, personaHint: String) {
        val personaItems = personaHint
            .split("；", ";", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (personaItems.isNotEmpty()) {
            parts += "【我的身份与额外偏好（写回复时务必照顾到）】"
            personaItems.forEach { item ->
                parts += "- $item"
            }
        }
    }
}
