package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.MemoryFile
import java.time.LocalDate

/**
 * 剧情梗概：后台把总结「经过」按事件段切开，每段一条约原文 15%、不超过 120 字的梗概。
 *
 * 段落由压缩提示词负责分（一个场景一段、段间空行），程序只按空行切，不再让模型切切片。
 * 梗概文件里只存梗概，不存原文——原文还在 `/diary/<块名>.md` 里，需要时按编号对回去读。
 *
 * 梗概是剧情模式的长期记忆主体。它按「从新到旧」填进一个固定预算，填不下的溢出去固化
 * 成前情提要段（[StoryRecap]）。溢出的条目**不删**，只是不再注入——前情提要写错了还能
 * 对照原始条目重写。
 *
 * 编号 `S-0007` 由程序在落盘时分配，全局递增。它有两个用处：注入时挂在梗概行尾，
 * 模型拿它去读那一小段原文；固化的批次也靠它划范围。
 */

/** 梗概窗口的 token 预算：从新到旧往这个数里填 */
internal const val DIGEST_WINDOW_TOKENS = 3000

/** 溢出的梗概累计到这个数、且至少 [DIGEST_RECAP_MIN_ENTRIES] 条，就固化成一段前情提要 */
internal const val DIGEST_RECAP_BATCH_TOKENS = 3000

/** 固化一批的下限：刚溢出几条就固化，前情提要会碎成一地 */
internal const val DIGEST_RECAP_MIN_ENTRIES = 20

/** 梗概长度的建议区间；只是给后台提示词的口径，硬上限在 StoryConsolidation */
internal const val DIGEST_MIN_CHARS = 20
internal const val DIGEST_MAX_CHARS = 120

internal const val DIGEST_DIR = "/digest"
internal const val RECAP_DIR = "/recap"

/** 一条梗概条目 */
data class StoryDigestEntry(
    val id: String,
    /** 产出它的压缩块名（`2026-12-08-083015`） */
    val block: String,
    /** 全局序号，越大越新。窗口和批次都按它排 */
    val order: Int,
    /** 这一段的梗概，约原文 15%、最多 120 字 */
    val digest: String,
) {
    val date: LocalDate get() = blockDateOf(block)
}

/**
 * 一个块切出的全部条目。
 *
 * 一个块一个文件：`/digest/<块名>.md`。顺序、编号由程序管——这类结构化的事交给模型
 * 自己写文件，顺序和格式一定会乱。
 */
data class StoryDigestFile(
    val path: String,
    val block: String,
    val entries: List<StoryDigestEntry>,
)

// 正文里的条目分隔：`## S-0007`
private val DIGEST_HEADING = Regex("(?m)^## (S-\\d+)\\s*$")
private const val DIGEST_MARKER = "梗概："
private const val LEGACY_SLICE_MARKER = "切片："

/** `/diary/2026-12-08-083015.md` 里的日期；解析不出来时退回今天，排序不至于崩 */
private fun blockDateOf(block: String): LocalDate =
    runCatching { LocalDate.parse(block.take(10)) }.getOrDefault(LocalDate.MIN)

/** 块名对应的日期，界面上显示用 */
internal fun blockDate(block: String): LocalDate = blockDateOf(block)

/**
 * 解析一个梗概文件；不是梗概目录下的文件、或者一条都解析不出来时返回 null。
 *
 * 解析不出来就整个跳过而不是只跳过坏条目：文件被手工改坏时，宁可这一段不进上下文，
 * 也不要注入半截。
 */
internal fun MemoryFile.toStoryDigest(): StoryDigestFile? {
    if (!path.startsWith("$DIGEST_DIR/")) return null
    val block = meta("block") ?: name
    val body = body
    val matches = DIGEST_HEADING.findAll(body).toList()
    if (matches.isEmpty()) return null
    val entries = matches.mapIndexedNotNull { index, match ->
        val id = match.groupValues[1]
        val order = id.removePrefix("S-").toIntOrNull() ?: return@mapIndexedNotNull null
        val end = matches.getOrNull(index + 1)?.range?.first ?: body.length
        val section = body.substring(match.range.last + 1, end)
        // 旧格式把切片原文也写在同一节里，从「切片：」往后不算梗概
        val head = section.substringBefore(LEGACY_SLICE_MARKER)
        val digest = head
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .removePrefix(DIGEST_MARKER)
            .trim()
        if (digest.isEmpty()) return@mapIndexedNotNull null
        StoryDigestEntry(id = id, block = block, order = order, digest = digest)
    }
    if (entries.isEmpty()) return null
    return StoryDigestFile(path = path, block = block, entries = entries)
}

/** 拼出一个块的梗概文件；[digests] 按下标对应「经过」里从前往后的段落 */
internal fun composeStoryDigest(
    block: String,
    baseOrder: Int,
    digests: List<String>,
): String = buildString {
    appendLine("---")
    appendLine("name: digest-$block")
    appendLine("title: ${block.take(10)} 剧情梗概")
    appendLine("description: $block 那次压缩切出的 ${digests.size} 条剧情梗概")
    appendLine("block: $block")
    appendLine("base: $baseOrder")
    appendLine("---")
    digests.forEachIndexed { index, digest ->
        appendLine()
        appendLine("## ${digestIdOf(baseOrder + index)}")
        appendLine()
        appendLine(digest.trim())
    }
}

internal fun digestIdOf(order: Int): String = "S-" + order.toString().padStart(4, '0')

/** 所有块的全部梗概条目，按新到旧排好 */
internal fun List<MemoryFile>.allStoryDigests(): List<StoryDigestEntry> =
    mapNotNull { it.toStoryDigest() }
        .flatMap { it.entries }
        .sortedByDescending { it.order }

/** 下一个可用编号：现有最大序号 + 1 */
internal fun nextDigestOrder(files: List<MemoryFile>): Int =
    (files.allStoryDigests().maxOfOrNull { it.order } ?: 0) + 1

private val STORY_HEADING = Regex("""(?m)^#{1,3}\s*(.+?)\s*$""")

/**
 * 从总结里取出「经过」的各个事件段：只读 `## 经过`，整节跳过 `## 此刻`。
 *
 * 段按空行切。模型没按标题写时退一步：有「此刻」就拿它之前的部分，再没有就整篇按段切——
 * 宁可切得粗一点，也不要把这次压缩的记忆整篇丢掉。
 */
internal fun storyPassagesOf(summary: String): List<String> {
    val text = summary.trim()
    if (text.isEmpty()) return emptyList()
    val headings = STORY_HEADING.findAll(text).toList()
    val jingguo = headings.indexOfFirst { it.groupValues[1].startsWith("经过") }
    val section = if (jingguo >= 0) {
        val start = headings[jingguo].range.last + 1
        val end = headings.getOrNull(jingguo + 1)?.range?.first ?: text.length
        text.substring(start, end)
    } else {
        val cike = headings.indexOfFirst { it.groupValues[1].startsWith("此刻") }
        if (cike >= 0) text.substring(0, headings[cike].range.first) else text
    }
    return section.split(Regex("""\n\s*\n"""))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
}

/**
 * 去掉总结里的「此刻」一节，只留「经过」。
 *
 * 多篇总结一起注入时只给最新的一篇保留「此刻」：那时的人物状态和关系早过时了，
 * 留着不止白占 token，还会和最新状态打架，让模型分不清哪个才是现在。
 */
internal fun withoutCurrentState(summary: String): String {
    val text = summary.trim()
    val headings = STORY_HEADING.findAll(text).toList()
    val cike = headings.indexOfFirst { it.groupValues[1].startsWith("此刻") }
    if (cike < 0) return text
    val start = headings[cike].range.first
    val end = headings.getOrNull(cike + 1)?.range?.first ?: text.length
    return text.removeRange(start, end).trim()
}

/**
 * 剧情模式整篇注入的块：最新的两块，加上所有还没整理成梗概的块（兜底，防止漏记）。
 *
 * 返回按块名正序（旧到新）。整篇注入的块不列梗概，免得同一段内容在上下文里出现两次。
 */
internal fun List<MemoryFile>.roleplayFullBlocks(): List<MemoryBlock> {
    val blocks = mapNotNull { MemoryBlock.parse(it) }.sortedBy { it.name }
    val latest = blocks.takeLast(ROLEPLAY_FULL_BLOCKS).map { it.name }.toSet()
    return blocks.filter { it.name in latest || it.isPending }
}

/**
 * 剧情模式实际整篇注入的块和正文，按旧到新排。
 *
 * 只有最新一篇保留「此刻」，更早的只留「经过」；空总结跳过。
 * 提示词和记忆页的注入统计共用这一份，免得一边算实际给的内容、一边套日常模式的截断预算。
 */
internal fun List<MemoryFile>.roleplayInjectedSummaries(): List<Pair<MemoryBlock, String>> {
    val visible = roleplayFullBlocks().filter { it.summary.isNotBlank() }
    return visible.mapIndexed { index, block ->
        val text = if (index == visible.lastIndex) block.summary.trim() else withoutCurrentState(block.summary)
        block to text
    }.filter { it.second.isNotBlank() }
}

/** 最新几块整篇给：两块是一整段戏的量，再多就把上下文撑满了 */
internal const val ROLEPLAY_FULL_BLOCKS = 2

/**
 * 这次注入哪些梗概、哪些溢出了。
 *
 * 从新到旧累加，装不下就停——不做「跳过这一条再塞下一条」，那会让时间线出现空洞。
 * [excludeBlocks] 的条目整块跳过：这些块已经整篇注入，它们的梗概再列一遍就是重复。
 */
data class DigestWindow(
    /** 进上下文的条目，已按时间正序排好 */
    val injected: List<StoryDigestEntry>,
    /** 没进上下文的条目，按时间正序 */
    val overflow: List<StoryDigestEntry>,
) {
    val isEmpty: Boolean get() = injected.isEmpty()
}

internal fun List<MemoryFile>.digestWindow(
    budgetTokens: Int = DIGEST_WINDOW_TOKENS,
    excludeBlocks: Set<String> = emptySet(),
): DigestWindow {
    val newestFirst = allStoryDigests().filter { it.block !in excludeBlocks }
    val injectedNewestFirst = mutableListOf<StoryDigestEntry>()
    var used = 0
    var cut = newestFirst.size
    for ((index, entry) in newestFirst.withIndex()) {
        val cost = estimateTokens(entry.digest)
        if (injectedNewestFirst.isNotEmpty() && used + cost > budgetTokens) {
            cut = index
            break
        }
        injectedNewestFirst += entry
        used += cost
    }
    val injected = injectedNewestFirst.reversed()
    val overflow = newestFirst.drop(cut).reversed()
    return DigestWindow(injected = injected, overflow = overflow)
}

/** 剧情模式的梗概窗口：整篇注入的块（最新两块 + 待整理）从窗口里排除 */
internal fun List<MemoryFile>.roleplayDigestWindow(
    budgetTokens: Int = DIGEST_WINDOW_TOKENS,
): DigestWindow = digestWindow(
    budgetTokens = budgetTokens,
    excludeBlocks = roleplayFullBlocks().map { it.name }.toSet(),
)

/**
 * 攒够一批可以固化的溢出条目；还不到一批时返回空。
 *
 * 从最旧的开始取，够 [batchTokens] 就停（至少 [minEntries] 条），
 * 剩下的等下一次做梦接着固化。取的是「最旧的那一段连续条目」，前情提要才不会跳着写。
 */
internal fun storyRecapBatch(
    overflow: List<StoryDigestEntry>,
    absorbedUpTo: Int,
    batchTokens: Int = DIGEST_RECAP_BATCH_TOKENS,
    minEntries: Int = DIGEST_RECAP_MIN_ENTRIES,
): List<StoryDigestEntry> {
    val pending = overflow.filter { it.order > absorbedUpTo }.sortedBy { it.order }
    if (pending.size < minEntries) return emptyList()
    val batch = mutableListOf<StoryDigestEntry>()
    var used = 0
    for (entry in pending) {
        used += estimateTokens(entry.digest)
        batch += entry
        if (used >= batchTokens && batch.size >= minEntries) return batch
    }
    // 攒到末尾还没够一批：等后面的条目，先不固化
    return emptyList()
}
