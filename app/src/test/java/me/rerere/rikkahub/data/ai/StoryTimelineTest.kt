package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.MemoryFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoryTimelineTest {

    private fun file(path: String, content: String) = MemoryFile(path, content, updatedAt = 0)

    private fun diary(name: String, pending: Boolean = false) = file(
        "/diary/$name.md",
        "---\nname: $name\nstatus: ${if (pending) "pending" else "digested"}\n---\n## 经过\n\n正文。",
    )

    @Test
    fun `a timeline row pairs the summary and digest of the same block`() {
        val files = listOf(
            diary("story-0001"),
            file("/digest/story-0001.md", composeStoryDigest("story-0001", 1, listOf("甲", "乙"))),
            diary("story-0002", pending = true),
            file("/digest/story-0003.md", composeStoryDigest("story-0003", 5, listOf("丙"))),
            file("/recap/0001.md", composeStoryRecap(1, fromOrder = 1, toOrder = 2, count = 2, text = "提要")),
            file("/topics/food.md", "- 爱吃面"),
        )

        val segments = files.storyTimeline(injectedPaths = setOf("/diary/story-0002.md"))

        val entries = segments.single().entries
        // 倒序：只有梗概的、待整理的、两边都有的
        assertEquals(listOf("story-0003", "story-0002", "story-0001"), entries.map { it.block })

        val digestOnly = entries[0]
        assertNull(digestOnly.summaryPath)
        assertEquals("/digest/story-0003.md", digestOnly.digestPath)
        assertEquals(1, digestOnly.digestCount)
        assertFalse(digestOnly.pending)
        assertFalse(digestOnly.injected)

        val pending = entries[1]
        assertEquals("/diary/story-0002.md", pending.summaryPath)
        assertNull(pending.digestPath)
        assertTrue(pending.pending)
        assertTrue(pending.injected)

        val paired = entries[2]
        assertEquals("/diary/story-0001.md", paired.summaryPath)
        assertEquals("/digest/story-0001.md", paired.digestPath)
        assertEquals(2, paired.digestCount)
        assertFalse(paired.injected)
    }

    @Test
    fun `old blocks are split into numbered segments of twenty`() {
        val files = (1..45).map { diary(MemoryFile.blockNameOf(it)) }

        val segments = files.storyTimeline(injectedPaths = emptySet())

        // 新段在前：story-0041..0045、0021..0040、0001..0020
        assertEquals(listOf(2, 1, 0), segments.map { it.key })
        assertEquals((45 downTo 41).toList(), segments[0].entries.map { it.sequence })
        assertEquals(5, segments[0].entries.size)
        assertEquals(41, segments[0].startSequence)
        assertEquals(45, segments[0].endSequence)
        assertEquals(20, segments[1].entries.size)
        assertEquals(21, segments[1].startSequence)
        assertEquals(40, segments[1].endSequence)
        assertEquals(1, segments[2].entries.last().sequence)
    }

    @Test
    fun `recaps also come newest first and are paged by twenty`() {
        val files = (1..25).map { seq ->
            file(recapPathOf(seq), composeStoryRecap(seq, fromOrder = seq, toOrder = seq, count = 1, text = "提要$seq"))
        }

        val segments = files.recapTimeline()

        // 第一段 25..6，第二段 5..1，都是新到旧
        assertEquals(2, segments.size)
        assertEquals(25, segments[0].recaps.first().seq)
        assertEquals(6, segments[0].recaps.last().seq)
        assertEquals(20, segments[0].recaps.size)
        assertEquals(5, segments[1].recaps.first().seq)
        assertEquals(1, segments[1].recaps.last().seq)
    }

    @Test
    fun `a block reference accepts a bare number, a block name or a path`() {
        assertEquals(6, parseStoryBlockReference("6"))
        assertEquals(7, parseStoryBlockReference(" story-0007 "))
        assertEquals(9, parseStoryBlockReference("/diary/story-0009.md"))
        assertEquals(12, parseStoryBlockReference("STORY-0012"))
        assertNull(parseStoryBlockReference("story"))
        assertNull(parseStoryBlockReference("story-0000"))
        assertNull(parseStoryBlockReference(""))
        // 夹着别的字就不算编号，交给关键词搜索，不能因为句子里有个数字就跳走
        assertNull(parseStoryBlockReference("药铺 2"))
        assertNull(parseStoryBlockReference("第 6 章"))
        assertNull(parseStoryBlockReference("story-0006 药铺"))
    }
}
