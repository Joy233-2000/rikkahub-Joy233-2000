package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.MemoryFile

/**
 * 前情提要段：未固化梗概总量超出窗口预算时，从最旧的开始取出一批合并写的浓缩叙述，
 * **一段只写一次，之后不再改动**。
 *
 * 不做滚动重写是有意的：每次做梦都把旧提要重写一遍，跑上一年就是上百次重写，
 * 每写一次丢一点、错一点，最后提要和真实剧情对不上，而且没有任何原始材料能对照。
 * 现在被并入的条目编号记在文件头，真要重写也能照着原始条目重来。
 *
 * 段全部注入、不设上限。真的顶到上下文上限时，那是「该开新局」的信号，
 * 不自动合并——自动合并就又回到滚动重写了。
 */
data class StoryRecap(
    val path: String,
    /** 段序号，越大越新；注入按它正序 */
    val seq: Int,
    /** 覆盖的条目范围，用于判断哪些溢出条目已经被吸收 */
    val fromOrder: Int,
    val toOrder: Int,
    val count: Int,
    val text: String,
)

internal const val RECAP_MAX_TOKENS = 1000

internal fun recapPathOf(seq: Int): String = "$RECAP_DIR/" + seq.toString().padStart(4, '0') + ".md"

/** 解析一段前情提要；不是提要目录下的文件时返回 null */
internal fun MemoryFile.toStoryRecap(): StoryRecap? {
    if (!path.startsWith("$RECAP_DIR/")) return null
    val seq = metaLong("seq")?.toInt() ?: return null
    val from = metaLong("from")?.toInt() ?: return null
    val to = metaLong("to")?.toInt() ?: from
    val text = body.trim()
    if (text.isEmpty()) return null
    return StoryRecap(
        path = path,
        seq = seq,
        fromOrder = from,
        toOrder = to,
        count = metaLong("count")?.toInt() ?: 0,
        text = text,
    )
}

internal fun composeStoryRecap(
    seq: Int,
    fromOrder: Int,
    toOrder: Int,
    count: Int,
    text: String,
): String = buildString {
    appendLine("---")
    appendLine("name: recap-" + seq.toString().padStart(4, '0'))
    appendLine("title: 前情提要 ${seq.toString().padStart(2, '0')}")
    appendLine("description: 覆盖 " + digestIdOf(fromOrder) + " 到 " + digestIdOf(toOrder) + "，共 $count 条")
    appendLine("seq: $seq")
    appendLine("from: $fromOrder")
    appendLine("to: $toOrder")
    appendLine("count: $count")
    appendLine("---")
    appendLine()
    append(text.trim())
}

/** 全部前情提要，按段序号正序（旧到新） */
internal fun List<MemoryFile>.allStoryRecaps(): List<StoryRecap> =
    mapNotNull { it.toStoryRecap() }.sortedBy { it.seq }

/** 已经被前情提要吸收到哪一条；没有提要时是 0 */
internal fun List<MemoryFile>.absorbedDigestOrder(): Int =
    allStoryRecaps().maxOfOrNull { it.toOrder } ?: 0

/** 下一段的序号 */
internal fun nextRecapSeq(files: List<MemoryFile>): Int =
    (files.allStoryRecaps().maxOfOrNull { it.seq } ?: 0) + 1
