package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryFile

/**
 * 剧情模式后台整理的纯逻辑：模型输出的解析、落盘格式的组装。
 *
 * 分成这一步是有意的：编号、顺序、切段这些是程序的事，不该交给模型。
 * 模型只负责「这一段讲的事写成一句话」和「挑出要追加的长期设定」。
 */

/** 一条梗概最多这么长：120 个字，够装下结果和情绪转折，再长就挤占窗口 */
internal const val STORY_DIGEST_MAX_CHARS = 120

/** 一次剧情整理最多消化几个块。每块按段落逐个调用，比日常整理贵，所以比 [MAX_BLOCKS_PER_RUN] 小得多 */
internal const val MAX_STORY_BLOCKS_PER_RUN = 2

/** 自动整理的块数门槛：攒两块再跑一次（剧情模式与日常模式统一） */
internal const val MIN_BLOCKS_TO_RUN = 2

/**
 * 这个记忆库自动整理的最低块数。
 *
 * 剧情模式和日常模式都是 2：最新的两块本来就会整篇注入，攒够两块一起整理，
 * 不必每来一块就单独跑一轮。混合库也按 2 走——剧情库不该和日常助手共用，界面上也拦了。
 */
@Suppress("UNUSED_PARAMETER")
internal fun minBlocksFor(assistants: List<Assistant>): Int = MIN_BLOCKS_TO_RUN

internal fun digestPathOf(block: String): String = "$DIGEST_DIR/$block.md"

private val DIGEST_TAG = Regex("""<digest>\s*(.*?)\s*</digest>""", RegexOption.DOT_MATCHES_ALL)
private val PROFILE_TAG = Regex("""<profile_append>\s*(.*?)\s*</profile_append>""", RegexOption.DOT_MATCHES_ALL)
private val PREFERENCES_TAG = Regex("""<preferences_append>\s*(.*?)\s*</preferences_append>""", RegexOption.DOT_MATCHES_ALL)

/**
 * 从一次逐段调用的输出里取出一条梗概；没按标签写或者写成空时返回 null。
 *
 * 返回 null 时调用方不给这个块盖章，整块留到下一轮重做——编号要和段落顺序一一对应，
 * 缺一段就会让后面的编号全部错位。
 */
internal fun parseStoryDigestOutput(raw: String): String? {
    val body = DIGEST_TAG.find(raw)?.groupValues?.get(1) ?: return null
    return normalizeDigest(body).ifEmpty { null }
}

/** 去掉模型爱加的「梗概：」前缀、包着的引号，压掉换行，超长的在句末截断 */
internal fun normalizeDigest(raw: String): String {
    val clean = raw
        .lineSequence()
        .joinToString(" ") { it.trim() }
        .trim()
        .removePrefix("梗概：")
        .removePrefix("梗概:")
        .trim()
        .trim('“', '”', '"', '「', '」')
        .trim()
    return capDigest(clean, STORY_DIGEST_MAX_CHARS)
}

/** 超长时尽量在最后一个句末标点处收尾，别把结尾的结果和转折拦腰砍掉 */
private fun capDigest(text: String, max: Int): String {
    if (text.length <= max) return text
    val head = text.take(max)
    val cut = head.indexOfLast { it in "。！？；…" }
    // 标点太靠前（不到一半）就别按它截，否则会丢掉大半条内容
    return if (cut >= max / 2) head.substring(0, cut + 1).trimEnd() else head.trimEnd()
}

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
internal fun buildRecapInput(batch: List<StoryDigestEntry>): String = buildString {
    appendLine("下面是已经不在最近上下文窗口里的剧情梗概，按时间从旧到新排列。")
    appendLine()
    batch.forEach { entry ->
        appendLine("- ${entry.id}（${entry.date}）${entry.digest}")
    }
}

/** 梗概已经落盘、但对应的块还没翻状态时，用这个判断它有没有被消化过 */
internal fun hasStoryDigest(files: List<MemoryFile>, block: String): Boolean =
    files.any { it.path == digestPathOf(block) }
