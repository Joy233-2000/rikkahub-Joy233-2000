package me.rerere.rikkahub.data.ai.prompts

// 压缩请求带着工具定义发出去，模型若真的调用工具，压缩就失败了；
// 这句属于请求形态的保命约束，用户自定义提示词时也要补上
internal const val COMPRESS_NO_TOOLS = "Do not call any tools. Respond with the summary only."

// 中途压缩比普通压缩多一条要求：接下来要接着干活，摘要必须写清做到哪了
private const val MID_TURN_HINT =
    "This summary is being written in the middle of your work on the user's latest request, " +
        "because the context is almost full. Right after it you will continue that work with only " +
        "the summary as context, and the user will not see or answer anything in between. In " +
        "\"Current State\", state exactly which steps are already done, which remain, and the very " +
        "next action to take, so the work resumes without repeating finished steps."

// 剧情版：整份提示词是中文。中文对话里插一段结构化英文指令，部分供应商会当成提示词注入
private const val ROLEPLAY_NO_TOOLS = "不要调用任何工具，只输出正文。"

private const val ROLEPLAY_MID_TURN_HINT =
    "这段文字是在一场戏演到一半时写的。写完之后你只能凭它接着演，中间没有人会看到或回应。" +
        "所以「经过」的最后一段必须写清这场戏停在哪、下一个动作是什么，接上的时候不要把已经演过的重演一遍。"

/**
 * 压缩指令，作为一条 user 消息追加在对话末尾，模型直接总结上方的对话历史。
 * 摘要会替代之前的全部历史，按固定的结构输出，避免遗漏继续对话需要的信息。
 *
 * 优先级：[roleplay] > [customPrompt] > 内置工程版。
 * 开了剧情模式的助手一定用内置剧情版，不被全局自定义覆盖——剧情场合就该以剧情版为先。
 * 没开的助手保持原行为：自定义非空时整体替换内置结构，只追加 [COMPRESS_NO_TOOLS] 兜底。
 *
 * [midTurn] 表示压缩发生在一轮回复的中途：压缩完模型只凭摘要接着干活，摘要得写清楚做到哪了。
 */
internal fun buildCompressPrompt(
    additionalPrompt: String,
    locale: String,
    customPrompt: String = "",
    midTurn: Boolean = false,
    roleplay: Boolean = false,
): String {
    val custom = customPrompt.trim()
    val body = when {
        roleplay -> roleplayCompressPrompt(midTurn)
        custom.isEmpty() -> defaultCompressPrompt(locale, midTurn)
        else -> listOfNotNull(
            custom,
            COMPRESS_NO_TOOLS,
            MID_TURN_HINT.takeIf { midTurn },
        ).joinToString("\n\n")
    }
    return buildString {
        appendLine(body)
        if (additionalPrompt.isNotBlank()) {
            appendLine()
            // 剧情版整体是中文，附言前缀也跟着中文；其余两套保持原文
            appendLine(
                if (roleplay) {
                    "用户补充要求：$additionalPrompt"
                } else {
                    "Additional instructions from user: $additionalPrompt"
                }
            )
        }
    }.trimEnd()
}

private fun defaultCompressPrompt(locale: String, midTurn: Boolean): String = buildString {
    appendLine(
        """
        Stop the current task and write a structured summary of the conversation so far. The summary will replace the conversation history as the context for continuing it, so anything not in the summary will be lost.

        Do not call any tools. Respond with the summary only, using exactly the following Markdown structure. Omit a section if there is nothing to put in it.

        [Summary of previous conversation]

        ## User Goals
        What the user wants to achieve, including how their requests evolved over the conversation.

        ## Key Context
        Facts, background, constraints, and preferences the user stated or that were established, including any earlier summary at the start of the conversation.

        ## Decisions and Conclusions
        Choices that were made, answers that were reached, and the reasons behind them.

        ## Tool Results and Artifacts
        Important details from tool calls and their results that are needed to continue: file paths, commands, code, data, links, and search findings. Quote exact values instead of describing them.

        ## Errors and Resolutions
        Problems that came up and how they were resolved, or that they remain unresolved.

        ## Open Items
        Unfinished tasks, open questions, and anything the user is waiting for.

        ## Current State
        What was being worked on right before this summary, and the next step if one is clear.

        Requirements:
        - Keep the section headings as given above, but write the content in the same language as the conversation; if unclear, use $locale
        - Be specific and concrete; prefer exact names and values over general descriptions
        - Do not add any explanation or commentary outside the summary
        """.trimIndent()
    )
    if (midTurn) {
        appendLine()
        appendLine(MID_TURN_HINT)
    }
}.trimEnd()

/**
 * 剧情版：分「经过」和「此刻」两部分，用途完全不同。
 *
 * - 经过是长期记忆的原料，后台只从这里切片出梗概；
 * - 此刻是给紧接着那一轮看的快照和写作指示，后台整节跳过。
 *
 * 分开写是因为混在一起后台分不出来：文风是写作指示、人物状态是快照，进了梗概就变成
 * 过几天就错的信息。
 */
private fun roleplayCompressPrompt(midTurn: Boolean): String = buildString {
    appendLine(
        """
        停下当前场景，把从上一次压缩之后到现在的剧情写下来。这份文字会替代对话历史，成为继续演下去的全部上下文，所以没写进去的东西就等于丢了。

        只写这一段新发生的剧情：对话里能看到「此处之前的对话已压缩」这样的占位行时，就从它之后开始写。上方系统提示里的玩家设定、前情提要、梗概和已经注入的总结全文只是背景，用来接上人名和前后关系，不是这次要重写的内容：不要把它们复述进「经过」，也不要写「前情提要提到」「之前已经写过」这类话。

        只输出下面两部分。

        [前情]

        ## 经过

        用第三人称把这一段发生的事按顺序写下来。

        按事件分段：一件有头有尾的事写一段（一场冲突、一次交谈、一个决定、一次关系变化都算一件），段与段之间空一行。同一场戏里的对白、动作和反应写在同一段里，不要按一句话、一个动作去切；只有换了一件新的事才另起一段。每段写清这件事的前因、经过和结果，通常两三百字以上；内容少的可以短一些，但不要把一件完整的事拆成几段。每段以后会单独摘成一条长期梗概，所以每段开头要写清是谁、在哪、在做什么，不要用「接着」「后来」去接上一段。

        - 克制但不要省略情绪和态度的事实：不要堆砌修辞，也不要写「空气仿佛凝固了」这类空泛气氛；但谁对谁的态度从什么变成什么、被哪句话或哪件事触发、当场是什么反应（语气、动作、表情、沉默、退缩等），都要具体写出来。
        - 人名、地点、物品、数字照原样写。
        - 人物写明确姓名或身份，不要连着用指代不清的「他」「她」「对方」。
        - 谁说了什么、做了什么、结果如何、留下什么后续，都要写清。
        - 关系、信任、好感、敌意、身份、设定的变化，以及伏笔、承诺、约定，要写明白，不要藏在描写里；哪怕只是一瞬间的情绪转向，只要会影响后面，就写成明确的变化。
        - 必须逐字留下来的话（誓言、给出的名字、承诺、转折点的那一句）用引号原样照抄，注明是谁说的。
        - 主角的关键对白需要保留原话，用引号原样照抄。
        - 只写这一段里真实发生过的，不要编造没演出来的动机；人物当场表现出来的情绪和态度变化是事实，要写。
        - 严格区分每个人知道、误解、隐瞒、猜测或尚未知晓的信息。

        ## 此刻

        这一节只写此刻的状态，不写经过，也不要写文风或写作指示；不要复述上面旧总结里的人物状态。

        - 场景：地点、时间、在场的人、正在发生什么。
        - 人物状态：每个在场角色一段——身体、情绪、身上带着什么、刚刚知道或决定了什么。只写最新状态。
        - 关系现状：角色之间现在是什么关系，许过什么，还有什么没解决。

        要求：
        - 正文用对话本身的语言
        - 留在故事里：不要写「用户想要」，不要点评写法，不要解释
        - 两节之外不要有任何说明
        """.trimIndent()
    )
    appendLine()
    appendLine(ROLEPLAY_NO_TOOLS)
    if (midTurn) {
        appendLine()
        appendLine(ROLEPLAY_MID_TURN_HINT)
    }
}.trimEnd()
