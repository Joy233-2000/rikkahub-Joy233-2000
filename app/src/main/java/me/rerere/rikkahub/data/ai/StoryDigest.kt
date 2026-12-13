package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.MemoryFile
import java.time.LocalDate

/**
 * 剧情梗概：后台把一篇总结切成若干片，每片一条 50–100 字的梗概。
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

/** 梗概长度；只是给后台提示词的约束，不在这里拦 */
internal const val DIGEST_MIN_CHARS = 50
internal const val DIGEST_MAX_CHARS = 100

internal const val DIGEST_DIR = "/digest"
internal const val RECAP_DIR = "/recap"

/** 一条梗概条目 */
data class StorySlice(
    val id: String,
    /** 产出它的压缩块名（`2026-12-08-083015`） */
    val block: String,
    /** 全局序号，越大越新。窗口和批次都按它排 */
    val order: Int,
    /** 50–100 字的梗概 */
    val digest: String,
    /** 这一片的原文，从总结里照抄 */
    val text: String,
) {
    val date: LocalDate get() = blockDateOf(block)
}

/**
 * 一个块切出的全部条目。
 *
 * 一个块一个文件：`/digest/<块名>.md`。切片和梗概成对存在同一个文件里，
 * 顺序、编号由程序管——这类结构化的事交给模型自己写文件，顺序和格式一定会乱。
 */
data class StoryDigestFile(
    val path: String,
    val block: String,
    val slices: List<StorySlice>,
)

// 正文里的条目分隔：`## S-0007`
private val SLICE_HEADING = Regex("(?m)^## (S-\\d+)\\s*$")
private const val DIGEST_MARKER = "梗概："
private const val SLICE_MARKER = "切片："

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
    val matches = SLICE_HEADING.findAll(body).toList()
    if (matches.isEmpty()) return null
    val slices = matches.mapIndexedNotNull { index, match ->
        val id = match.groupValues[1]
        val order = id.removePrefix("S-").toIntOrNull() ?: return@mapIndexedNotNull null
        val end = matches.getOrNull(index + 1)?.range?.first ?: body.length
        val section = body.substring(match.range.last + 1, end)
        val digest = section.lineSequence()
            .firstOrNull { it.trimStart().startsWith(DIGEST_MARKER) }
            ?.trimStart()?.removePrefix(DIGEST_MARKER)?.trim()
            .orEmpty()
        val sliceIndex = section.indexOf(SLICE_MARKER)
        val text = if (sliceIndex < 0) {
            ""
        } else {
            section.substring(sliceIndex + SLICE_MARKER.length).trim()
        }
        if (digest.isEmpty()) return@mapIndexedNotNull null
        StorySlice(id = id, block = block, order = order, digest = digest, text = text)
    }
    if (slices.isEmpty()) return null
    return StoryDigestFile(path = path, block = block, slices = slices)
}

/** 拼出一个块的梗概文件；[pairs] 是（切片原文，梗概）按顺序 */
internal fun composeStoryDigest(
    block: String,
    baseOrder: Int,
    pairs: List<Pair<String, String>>,
): String = buildString {
    appendLine("---")
    appendLine("name: digest-$block")
    appendLine("title: ${block.take(10)} 剧情梗概")
    appendLine("description: $block 那次压缩切出的 ${pairs.size} 条剧情梗概")
    appendLine("block: $block")
    appendLine("base: $baseOrder")
    appendLine("---")
    pairs.forEachIndexed { index, (text, digest) ->
        appendLine()
        appendLine("## ${sliceIdOf(baseOrder + index)}")
        appendLine()
        appendLine(DIGEST_MARKER + digest.trim())
        appendLine()
        appendLine(SLICE_MARKER)
        appendLine(text.trim())
    }
}

internal fun sliceIdOf(order: Int): String = "S-" + order.toString().padStart(4, '0')

/** 所有块的全部分片，按新到旧排好 */
internal fun List<MemoryFile>.allStorySlices(): List<StorySlice> =
    mapNotNull { it.toStoryDigest() }
        .flatMap { it.slices }
        .sortedByDescending { it.order }

/** 下一个可用编号：现有最大序号 + 1 */
internal fun nextSliceOrder(files: List<MemoryFile>): Int =
    (files.allStorySlices().maxOfOrNull { it.order } ?: 0) + 1

/**
 * 这次注入哪些梗概、哪些溢出了。
 *
 * 从新到旧累加，装不下就停——不做「跳过这一条再塞下一条」，那会让时间线出现空洞。
 */
data class DigestWindow(
    /** 进上下文的条目，已按时间正序排好 */
    val injected: List<StorySlice>,
    /** 没进上下文的条目，按时间正序 */
    val overflow: List<StorySlice>,
) {
    val isEmpty: Boolean get() = injected.isEmpty()
}

internal fun List<MemoryFile>.digestWindow(budgetTokens: Int = DIGEST_WINDOW_TOKENS): DigestWindow {
    val newestFirst = allStorySlices()
    val injectedNewestFirst = mutableListOf<StorySlice>()
    var used = 0
    var cut = newestFirst.size
    for ((index, slice) in newestFirst.withIndex()) {
        val cost = estimateTokens(slice.digest)
        if (injectedNewestFirst.isNotEmpty() && used + cost > budgetTokens) {
            cut = index
            break
        }
        injectedNewestFirst += slice
        used += cost
    }
    val injected = injectedNewestFirst.reversed()
    val overflow = newestFirst.drop(cut).reversed()
    return DigestWindow(injected = injected, overflow = overflow)
}

/**
 * 攒够一批可以固化的溢出条目；还不到一批时返回空。
 *
 * 从最旧的开始取，够 [batchTokens] 就停（至少 [minEntries] 条），
 * 剩下的等下一次做梦接着固化。取的是「最旧的那一段连续条目」，前情提要才不会跳着写。
 */
internal fun storyRecapBatch(
    overflow: List<StorySlice>,
    absorbedUpTo: Int,
    batchTokens: Int = DIGEST_RECAP_BATCH_TOKENS,
    minEntries: Int = DIGEST_RECAP_MIN_ENTRIES,
): List<StorySlice> {
    val pending = overflow.filter { it.order > absorbedUpTo }.sortedBy { it.order }
    if (pending.size < minEntries) return emptyList()
    val batch = mutableListOf<StorySlice>()
    var used = 0
    for (slice in pending) {
        used += estimateTokens(slice.digest)
        batch += slice
        if (used >= batchTokens && batch.size >= minEntries) return batch
    }
    // 攒到末尾还没够一批：等后面的条目，先不固化
    return emptyList()
}
