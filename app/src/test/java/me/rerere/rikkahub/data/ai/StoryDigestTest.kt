package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.MemoryFile
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class StoryDigestTest {

    private fun file(path: String, content: String) =
        MemoryFile(path = path, content = content, updatedAt = 0L)

    private val chunk = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十"

    /** 一条梗概实际占多少 token，预算都按它推，免得手算字符数 */
    private val sliceTokens = estimateTokens("第0条梗概$chunk")

    private fun digestOf(block: String, base: Int, count: Int) = file(
        path = "$DIGEST_DIR/$block.md",
        content = composeStoryDigest(
            block = block,
            baseOrder = base,
            pairs = List(count) { "第${it}片原文$chunk" to "第${it}条梗概$chunk" },
        ),
    )

    @Test
    fun `digest file round trips with ids and slice text`() {
        val digest = digestOf("2026-12-08-083015", base = 7, count = 3)
        val parsed = digest.toStoryDigest()
        assertNotNull(parsed)
        requireNotNull(parsed)

        assertEquals("2026-12-08-083015", parsed.block)
        assertEquals(3, parsed.slices.size)
        assertEquals(listOf("S-0007", "S-0008", "S-0009"), parsed.slices.map { it.id })
        assertEquals(listOf(7, 8, 9), parsed.slices.map { it.order })
        // 梗概和切片各归各位：切片是原文，梗概是压缩后的那条
        assertTrue(parsed.slices[0].digest.startsWith("第0条梗概"))
        assertTrue(parsed.slices[0].text.startsWith("第0片原文"))
    }

    @Test
    fun `files outside the digest directory are ignored`() {
        assertNull(file("/diary/2026-12-08-083015.md", "## S-0001").toStoryDigest())
        assertNull(file("/topics/food.md", "## S-0001").toStoryDigest())
    }

    @Test
    fun `the window fills from newest to oldest and never leaves a hole`() {
        // 8 条各 20 token，预算 60：正好装下最新的 3 条
        val files = listOf(digestOf("2026-12-01-090000", base = 1, count = 8))
        val window = files.digestWindow(budgetTokens = sliceTokens * 3)

        assertEquals(listOf("S-0006", "S-0007", "S-0008"), window.injected.map { it.id })
        assertEquals(listOf("S-0001", "S-0002", "S-0003", "S-0004", "S-0005"), window.overflow.map { it.id })
    }

    @Test
    fun `older blocks stay behind newer ones in the window`() {
        val files = listOf(
            digestOf("2026-12-01-090000", base = 1, count = 2),
            digestOf("2026-12-08-090000", base = 3, count = 2),
        )
        val window = files.digestWindow(budgetTokens = sliceTokens * 4)

        // 注入按时间正序：旧的块在前
        assertEquals(listOf("S-0001", "S-0002", "S-0003", "S-0004"), window.injected.map { it.id })
        assertTrue(window.overflow.isEmpty())
    }

    @Test
    fun `a batch is only sealed once it is big enough`() {
        val few = listOf(digestOf("2026-12-01-090000", base = 1, count = 10))
        val overflow = few.digestWindow(budgetTokens = sliceTokens).overflow
        // 不到 20 条不该固化，否则前情提要会碎成一地
        assertTrue(storyRecapBatch(overflow, absorbedUpTo = 0, batchTokens = 60, minEntries = 20).isEmpty())
    }

    @Test
    fun `a batch takes the oldest entries and stops at the token budget`() {
        val files = listOf(digestOf("2026-12-01-090000", base = 1, count = 30))
        val overflow = files.digestWindow(budgetTokens = sliceTokens).overflow
        val batch = storyRecapBatch(overflow, absorbedUpTo = 0, batchTokens = sliceTokens * 5, minEntries = 20)

        assertEquals(20, batch.size)
        assertEquals("S-0001", batch.first().id)
        assertEquals(20, batch.last().order)
    }

    @Test
    fun `entries already merged into a recap are not merged again`() {
        val files = listOf(digestOf("2026-12-01-090000", base = 1, count = 40))
        val overflow = files.digestWindow(budgetTokens = sliceTokens).overflow

        val batch = storyRecapBatch(overflow, absorbedUpTo = 10, batchTokens = sliceTokens * 5, minEntries = 20)
        assertTrue(batch.all { it.order > 10 })
        assertEquals(11, batch.first().order)
    }

    @Test
    fun `recap round trips and reports how far it absorbed`() {
        val recap = file(
            path = recapPathOf(1),
            content = composeStoryRecap(seq = 1, fromOrder = 1, toOrder = 20, count = 20, text = "这一段的前情。"),
        )
        val parsed = recap.toStoryRecap()
        assertNotNull(parsed)
        requireNotNull(parsed)
        assertEquals(1, parsed.seq)
        assertEquals(20, parsed.toOrder)
        assertEquals("这一段的前情。", parsed.text)

        assertEquals(20, listOf(recap).absorbedSliceOrder())
        assertEquals(2, nextRecapSeq(listOf(recap)))
    }

    @Test
    fun `nothing absorbed when there is no recap yet`() {
        val files = listOf(digestOf("2026-12-01-090000", base = 1, count = 3))
        assertEquals(0, files.absorbedSliceOrder())
        assertEquals(4, nextSliceOrder(files))
    }
}
