package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.MemoryFile

/** 记忆页「剧情时间线」的一行：一个 story 块，总结和梗概配在一起 */
data class StoryTimelineEntry(
    val block: String,
    val sequence: Int,
    /** `/diary/story-0005.md`；手动删过总结时为 null */
    val summaryPath: String?,
    /** `/digest/story-0005.md`；还没切梗概或被删时为 null */
    val digestPath: String?,
    val pending: Boolean,
    val digestCount: Int,
    /** 这次请求是否整篇注入（最新两块或待整理） */
    val injected: Boolean,
)

/** 按编号切出的一段故事（每 [STORY_TIMELINE_SEGMENT_SIZE] 块一段），段内从新到旧 */
data class StoryTimelineSegment(
    val key: Int,
    val startSequence: Int,
    val endSequence: Int,
    val entries: List<StoryTimelineEntry>,
)

/** 前情提要按段序号切出的一段，段内从新到旧 */
data class RecapTimelineSegment(
    val key: Int,
    val startSeq: Int,
    val endSeq: Int,
    val recaps: List<StoryRecap>,
)

internal const val STORY_TIMELINE_SEGMENT_SIZE = 20

/**
 * 把日记和梗概按 story 编号配成同一行。
 *
 * 只有一边存在的块也保留：待整理的块只有总结，手动删了总结的块只剩梗概，
 * 都得让用户看得见、能处理。段按编号每 [segmentSize] 块切一段，最新的段在最前。
 */
internal fun List<MemoryFile>.storyTimeline(
    injectedPaths: Set<String>,
    segmentSize: Int = STORY_TIMELINE_SEGMENT_SIZE,
): List<StoryTimelineSegment> {
    val summaries = HashMap<Int, MemoryFile>()
    val digests = HashMap<Int, MemoryFile>()
    forEach { file ->
        val diarySeq = MemoryFile.diarySequenceOf(file.path)
        if (diarySeq != null) summaries[diarySeq] = file
        if (file.path.startsWith("$DIGEST_DIR/") && file.path.endsWith(".md")) {
            MemoryFile.blockSequenceOf(file.name)?.let { digests[it] = file }
        }
    }
    val entries = (summaries.keys + digests.keys).distinct().sortedDescending().map { seq ->
        val block = MemoryFile.blockNameOf(seq)
        val summary = summaries[seq]
        val digest = digests[seq]
        StoryTimelineEntry(
            block = block,
            sequence = seq,
            summaryPath = summary?.path,
            digestPath = digest?.path,
            pending = summary != null && MemoryBlock.parse(summary)?.isPending == true,
            digestCount = digest?.toStoryDigest()?.entries?.size ?: 0,
            injected = summary != null && summary.path in injectedPaths,
        )
    }
    return entries
        .groupBy { (it.sequence - 1) / segmentSize }
        .toSortedMap(reverseOrder())
        .map { (key, list) ->
            StoryTimelineSegment(
                key = key,
                startSequence = list.minOf { it.sequence },
                endSequence = list.maxOf { it.sequence },
                entries = list,
            )
        }
}

/** 前情提要按段序号分段（最新段在最前），段内从新到旧 */
internal fun List<MemoryFile>.recapTimeline(
    segmentSize: Int = STORY_TIMELINE_SEGMENT_SIZE,
): List<RecapTimelineSegment> =
    allStoryRecaps()
        .sortedByDescending { it.seq }
        .chunked(segmentSize)
        .map { chunk ->
            RecapTimelineSegment(
                key = (chunk.first().seq - 1) / segmentSize,
                startSeq = chunk.minOf { it.seq },
                endSeq = chunk.maxOf { it.seq },
                recaps = chunk,
            )
        }

/**
 * 输入是不是一个「就是想知道第几块」的块编号：`6`、`story-0006`、`/diary/story-0006.md`。
 *
 * 要整串都对上才算——搜索框里输入「药铺 2」不能把 2 当成块号跳走。
 * 认不出就返回 null，交给搜索去按剧情内容找。
 */
internal fun parseStoryBlockReference(raw: String): Int? {
    val text = raw.trim()
    val match = Regex("^(?:(?:/diary/)?story-(\\d+)(?:\\.md)?|(\\d+))$", RegexOption.IGNORE_CASE)
        .matchEntire(text) ?: return null
    val digits = match.groupValues[1].ifEmpty { match.groupValues[2] }
    return digits.toIntOrNull()?.takeIf { it > 0 }
}
