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
    private val entryTokens = estimateTokens("第0条梗概$chunk")

    private fun digestOf(block: String, base: Int, count: Int) = file(
        path = "$DIGEST_DIR/$block.md",
        content = composeStoryDigest(
            block = block,
            baseOrder = base,
            digests = List(count) { "第${it}条梗概$chunk" },
        ),
    )

    @Test
    fun `digest file round trips with ids and digests only`() {
        val digest = digestOf("2026-12-08-083015", base = 7, count = 3)
        val parsed = digest.toStoryDigest()
        assertNotNull(parsed)
        requireNotNull(parsed)

        assertEquals("2026-12-08-083015", parsed.block)
        assertEquals(3, parsed.entries.size)
        assertEquals(listOf("S-0007", "S-0008", "S-0009"), parsed.entries.map { it.id })
        assertEquals(listOf(7, 8, 9), parsed.entries.map { it.order })
        assertEquals("第0条梗概$chunk", parsed.entries[0].digest)
        // 原文不再抄进梗概文件，只留一句话
        assertTrue(!digest.content.contains("原文"))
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
        val window = files.digestWindow(budgetTokens = entryTokens * 3)

        assertEquals(listOf("S-0006", "S-0007", "S-0008"), window.injected.map { it.id })
        assertEquals(listOf("S-0001", "S-0002", "S-0003", "S-0004", "S-0005"), window.overflow.map { it.id })
    }

    @Test
    fun `older blocks stay behind newer ones in the window`() {
        val files = listOf(
            digestOf("2026-12-01-090000", base = 1, count = 2),
            digestOf("2026-12-08-090000", base = 3, count = 2),
        )
        val window = files.digestWindow(budgetTokens = entryTokens * 4)

        // 注入按时间正序：旧的块在前
        assertEquals(listOf("S-0001", "S-0002", "S-0003", "S-0004"), window.injected.map { it.id })
        assertTrue(window.overflow.isEmpty())
    }

    @Test
    fun `entries from excluded blocks stay out of both injected and overflow`() {
        val files = listOf(
            digestOf("2026-12-01-090000", base = 1, count = 2),
            digestOf("2026-12-08-090000", base = 3, count = 2),
        )
        val window = files.digestWindow(excludeBlocks = setOf("2026-12-08-090000"))

        assertEquals(listOf("S-0001", "S-0002"), window.injected.map { it.id })
        assertTrue(window.overflow.isEmpty())
    }

    @Test
    fun `roleplay full blocks are the latest two plus whatever is still pending`() {
        fun block(name: String, pending: Boolean) = file(
            "/diary/$name.md",
            "---\nname: $name\nstatus: ${if (pending) "pending" else "digested"}\n---\n$name 的总结",
        )
        val files = listOf(
            block("2026-11-20-090000", pending = true),
            block("2026-12-01-090000", pending = false),
            block("2026-12-08-090000", pending = false),
            block("2026-12-10-090000", pending = false),
        )
        val full = files.roleplayFullBlocks().map { it.name }
        // 旧的待整理块兜底保住；最新两块整篇注入
        assertEquals(listOf("2026-11-20-090000", "2026-12-08-090000", "2026-12-10-090000"), full)

        // 排除后，这三块的梗概都不进窗口
        val digests = listOf(
            digestOf("2026-11-20-090000", base = 1, count = 1),
            digestOf("2026-12-08-090000", base = 2, count = 1),
            digestOf("2026-12-10-090000", base = 3, count = 1),
            digestOf("2026-12-01-090000", base = 4, count = 1),
        )
        val window = (files + digests).roleplayDigestWindow()
        assertEquals(listOf("S-0004"), window.injected.map { it.id })
        assertTrue(window.overflow.isEmpty())
    }

    @Test
    fun `passages come from the storyline section and skip the current state`() {
        val summary = """
            [前情]

            ## 经过

            澄在药店门口把伞塞给他，自己淋雨回了宿舍。

            第二天她去店里找他，发现他已经离开。

            ## 此刻

            场景：药店，傍晚。
            澄不知道他去了哪里。
        """.trimIndent()

        val passages = storyPassagesOf(summary)
        assertEquals(
            listOf(
                "澄在药店门口把伞塞给他，自己淋雨回了宿舍。",
                "第二天她去店里找他，发现他已经离开。",
            ),
            passages,
        )
    }

    @Test
    fun `a summary without headings still yields passages instead of losing memory`() {
        val summary = "第一段发生的事。\n\n第二段发生的事。"
        assertEquals(listOf("第一段发生的事。", "第二段发生的事。"), storyPassagesOf(summary))

        val withCurrent = "经过里的事。\n\n## 此刻\n\n不该进来的快照。"
        assertEquals(listOf("经过里的事。"), storyPassagesOf(withCurrent))
        assertTrue(storyPassagesOf("   ").isEmpty())
    }

    @Test
    fun `roleplay injected summaries strip only older current state and never truncate`() {
        val olderBody = "## 经过\n\n" + "旧".repeat(4000) + "\n\n## 此刻\n\n旧的快照。"
        val newerBody = "## 经过\n\n" + "新".repeat(4000) + "\n\n## 此刻\n\n新的快照。"
        fun block(name: String, body: String) = file(
            "/diary/$name.md",
            "---\nname: $name\nstatus: digested\n---\n$body",
        )
        val files = listOf(
            block("2026-12-01-090000", olderBody),
            block("2026-12-08-090000", newerBody),
        )

        val injected = files.roleplayInjectedSummaries()
        assertEquals(listOf("2026-12-01-090000", "2026-12-08-090000"), injected.map { it.first.name })
        // 旧篇去掉「此刻」，新篇保留；两篇正文都原样给出，没有按 token 截断
        assertEquals("## 经过\n\n" + "旧".repeat(4000), injected.first().second)
        assertTrue(injected.last().second.contains("新的快照。"))
        assertTrue(injected.last().second.contains("新".repeat(4000)))
    }

    @Test
    fun `stripping the current state keeps only what happened`() {
        val summary = "## 经过\n\n澄把伞塞给他。\n\n## 此刻\n\n场景：雨夜。\n澄还站在门口。"
        assertEquals("## 经过\n\n澄把伞塞给他。", withoutCurrentState(summary))
        // 本来就没有「此刻」的总结原样保留
        assertEquals("## 经过\n\n澄把伞塞给他。", withoutCurrentState("## 经过\n\n澄把伞塞给他。"))
    }

    @Test
    fun `a batch is only sealed once it is big enough`() {
        val few = listOf(digestOf("2026-12-01-090000", base = 1, count = 10))
        val overflow = few.digestWindow(budgetTokens = entryTokens).overflow
        // 不到 20 条不该固化，否则前情提要会碎成一地
        assertTrue(storyRecapBatch(overflow, absorbedUpTo = 0, batchTokens = 60, minEntries = 20).isEmpty())
    }

    @Test
    fun `a batch takes the oldest entries and stops at the token budget`() {
        val files = listOf(digestOf("2026-12-01-090000", base = 1, count = 30))
        val overflow = files.digestWindow(budgetTokens = entryTokens).overflow
        val batch = storyRecapBatch(overflow, absorbedUpTo = 0, batchTokens = entryTokens * 5, minEntries = 20)

        assertEquals(20, batch.size)
        assertEquals("S-0001", batch.first().id)
        assertEquals(20, batch.last().order)
    }

    @Test
    fun `entries already merged into a recap are not merged again`() {
        val files = listOf(digestOf("2026-12-01-090000", base = 1, count = 40))
        val overflow = files.digestWindow(budgetTokens = entryTokens).overflow

        val batch = storyRecapBatch(overflow, absorbedUpTo = 10, batchTokens = entryTokens * 5, minEntries = 20)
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

        assertEquals(20, listOf(recap).absorbedDigestOrder())
        assertEquals(2, nextRecapSeq(listOf(recap)))
    }

    @Test
    fun `nothing absorbed when there is no recap yet`() {
        val files = listOf(digestOf("2026-12-01-090000", base = 1, count = 3))
        assertEquals(0, files.absorbedDigestOrder())
        assertEquals(4, nextDigestOrder(files))
    }
}
