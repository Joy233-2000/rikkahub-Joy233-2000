package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryFile

/**
 * 剧情模式后台整理的纯逻辑：模型输出的解析、落盘格式的组装。
 *
 * 分成这一步是有意的：编号、顺序、窗口滚动这些是程序的事，不该交给模型。
 * 模型只负责「切哪几刀、每刀一句话」，然后由这里拼成文件。
 */

/** 一条梗概最多这么长；模型偶尔会写成一整段，超出的截掉，别让窗口被一条吃掉 */
internal const val STORY_DIGEST_MAX_CHARS = 200

/** 一次剧情整理最多消化几个块。每块一次调用，比日常整理贵，所以比 [MAX_BLOCKS_PER_RUN] 小得多 */
internal const val MAX_STORY_BLOCKS_PER_RUN = 2

/**
 * 这个记忆库自动整理的最低块数。
 *
 * 剧情模式是 1：一块就是一大段剧情，压着不切会让那篇总结一直整篇占着上下文。
 * 日常模式是 2：一次整理要整份重发记忆库，为一块单独跑不划算，块留着照样全量注入。
 * 混合库按日常走——剧情库不该和日常助手共用，界面上也拦了。
 */
internal fun minBlocksFor(assistants: List<Assistant>): Int =
    if (assistants.isNotEmpty() && assistants.all { it.roleplayMode }) 1 else 2

internal fun digestPathOf(block: String): String = "$DIGEST_DIR/$block.md"

/** 模型切出来的一片：原文照抄 + 一句梗概 */
internal data class StorySliceDraft(
    val text: String,
    val digest: String,
)

private val SLICE_TAG = Regex("""<slice>\s*(.*?)\s*</slice>""", RegexOption.DOT_MATCHES_ALL)
private val DIGEST_TAG = Regex("""<digest>\s*(.*?)\s*</digest>""", RegexOption.DOT_MATCHES_ALL)
private val PROFILE_TAG = Regex("""<profile_append>\s*(.*?)\s*</profile_append>""", RegexOption.DOT_MATCHES_ALL)
private val PREFERENCES_TAG = Regex("""<preferences_append>\s*(.*?)\s*</preferences_append>""", RegexOption.DOT_MATCHES_ALL)

/**
 * 从模型输出里取出（切片原文，梗概）对。
 *
 * 两个标签分别抓再按出现顺序配对：模型偶尔会把 digest 写在 slice 前面，
 * 或者漏掉一对里的一个。数量对不齐时取较短的一边，丢掉配不上的尾巴。
 */
internal fun parseStoryDigestOutput(raw: String): List<StorySliceDraft> {
    val slices = SLICE_TAG.findAll(raw).map { it.groupValues[1].trim() }.toList()
    val digests = DIGEST_TAG.findAll(raw).map { it.groupValues[1].trim() }.toList()
    return slices.zip(digests).mapNotNull { (text, digest) ->
        val cleanDigest = normalizeDigest(digest)
        if (text.isEmpty() || cleanDigest.isEmpty()) return@mapNotNull null
        StorySliceDraft(text = text, digest = cleanDigest)
    }
}

/** 去掉模型爱加的「梗概：」前缀、包着的引号，压掉换行，超长的截断 */
internal fun normalizeDigest(raw: String): String = raw
    .lineSequence()
    .joinToString(" ") { it.trim() }
    .trim()
    .removePrefix("梗概：")
    .removePrefix("梗概:")
    .trim()
    .trim('“', '”', '"', '「', '」')
    .trim()
    .let { if (it.length > STORY_DIGEST_MAX_CHARS) it.take(STORY_DIGEST_MAX_CHARS) else it }

/** 模型顺带提出要补进两个长期文件的条目 */
internal data class StoryAppends(
    val profile: List<String>,
    val preferences: List<String>,
) {
    val isEmpty: Boolean get() = profile.isEmpty() && preferences.isEmpty()
}

internal fun parseStoryAppendOutput(raw: String): StoryAppends = StoryAppends(
    profile = PROFILE_TAG.find(raw)?.groupValues?.get(1)?.let(::linesOf) ?: emptyList(),
    preferences = PREFERENCES_TAG.find(raw)?.groupValues?.get(1)?.let(::linesOf) ?: emptyList(),
)

private fun linesOf(block: String): List<String> = block
    .lineSequence()
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .map { if (it.startsWith("- ") || it.startsWith("* ")) it else "- $it" }
    .toList()

/**
 * 把新条目追加到文件末尾；一行都没有、或全都已经写过，返回 null。
 *
 * 只追加不改写：后台整理最容易出的错就是「整篇重写」，而那正是之前那次事故的形态。
 * 追加最坏只是多几行重复，不会把整篇抹掉。超长由仓库层的字数上限把关。
 */
internal fun mergeStoryLines(current: String, lines: List<String>): String? {
    if (lines.isEmpty()) return null
    val existing = current.lineSequence().map { it.trim() }.toSet()
    val fresh = lines.filter { it !in existing }
    if (fresh.isEmpty()) return null
    val separator = if (current.isEmpty() || current.endsWith("\n")) "" else "\n"
    return current + separator + fresh.joinToString("\n") + "\n"
}

/** 前情提要只要正文：模型偶尔会自带标题或「前情提要」字样，去掉，长度也压到上限内 */
internal fun cleanRecapText(raw: String): String = raw
    .lineSequence()
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .dropWhile { it == "前情提要" || it.startsWith("# ") }
    .joinToString("\n")
    .trim()
    .let { if (it.length > RECAP_MAX_CHARS) it.take(RECAP_MAX_CHARS) else it }

/** 固化时给模型看的输入：编号 + 当天 + 梗概，按时间正序 */
internal fun buildRecapInput(batch: List<StorySlice>): String = buildString {
    appendLine("下面是已经不在最近上下文窗口里的剧情梗概，按时间从旧到新排列。")
    appendLine()
    batch.forEach { slice ->
        appendLine("- ${slice.id}（${slice.date}）${slice.digest}")
    }
}

/** 切片和梗概已经落盘、但对应的块还没翻状态时，用这个判断它有没有被消化过 */
internal fun hasStoryDigest(files: List<MemoryFile>, block: String): Boolean =
    files.any { it.path == digestPathOf(block) }
