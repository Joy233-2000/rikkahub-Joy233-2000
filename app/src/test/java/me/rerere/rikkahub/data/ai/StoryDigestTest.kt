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
        val digest = digestOf("story-0001", base = 7, count = 3)
        val parsed = digest.toStoryDigest()
        assertNotNull(parsed)
        requireNotNull(parsed)

        assertEquals("story-0001", parsed.block)
        assertEquals(3, parsed.entries.size)
        assertEquals(listOf("S-0007", "S-0008", "S-0009"), parsed.entries.map { it.id })
        assertEquals(listOf(7, 8, 9), parsed.entries.map { it.order })
        assertEquals("第0条梗概$chunk", parsed.entries[0].digest)
        // 原文不再抄进梗概文件，只留一句话
        assertTrue(!digest.content.contains("原文"))
    }

    @Test
    fun `files outside the digest directory are ignored`() {
        assertNull(file("/diary/story-0001.md", "## S-0001").toStoryDigest())
        assertNull(file("/topics/food.md", "## S-0001").toStoryDigest())
    }

    @Test
    fun `unabsorbed digests are all entries outside full blocks after the absorbed prefix`() {
        fun diary(name: String, pending: Boolean = false) = file(
            "/diary/$name.md",
            "---\nname: $name\nstatus: ${if (pending) "pending" else "digested"}\n---\n$name 的总结",
        )
        val files = listOf(
            diary("story-0001"),
            diary("story-0002"),
            diary("story-0003"),
            diary("story-0004", pending = true),
            digestOf("story-0001", base = 1, count = 2), // S-0001 已被吸收，S-0002 仍在窗口
            digestOf("story-0002", base = 3, count = 1), // S-0003 不在整篇块里，仍在窗口
            digestOf("story-0003", base = 4, count = 1), // S-0004 属于最新整篇块，不列梗概
            file(recapPathOf(1), composeStoryRecap(1, fromOrder = 1, toOrder = 1, count = 1, text = "最早一段。")),
        )

        assertEquals(listOf("S-0002", "S-0003"), files.unabsorbedStoryDigests().map { it.id })
    }

    @Test
    fun `roleplay full blocks are the latest two plus whatever is still pending`() {
        fun block(name: String, pending: Boolean) = file(
            "/diary/$name.md",
            "---\nname: $name\nstatus: ${if (pending) "pending" else "digested"}\n---\n$name 的总结",
        )
        val files = listOf(
            block("story-0001", pending = true),
            block("story-0002", pending = false),
            block("story-0003", pending = false),
            block("story-0004", pending = false),
        )
        val full = files.roleplayFullBlocks().map { it.name }
        // 旧的待整理块兜底保住；最新两块整篇注入
        assertEquals(listOf("story-0001", "story-0003", "story-0004"), full)

        // 排除后，这三块的梗概都不进窗口
        val digests = listOf(
            digestOf("story-0001", base = 1, count = 1),
            digestOf("story-0003", base = 2, count = 1),
            digestOf("story-0004", base = 3, count = 1),
            digestOf("story-0002", base = 4, count = 1),
        )
        assertEquals(listOf("S-0004"), (files + digests).unabsorbedStoryDigests().map { it.id })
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
            block("story-0002", olderBody),
            block("story-0003", newerBody),
        )

        val injected = files.roleplayInjectedSummaries()
        assertEquals(listOf("story-0002", "story-0003"), injected.map { it.first.name })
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
    fun `a batch is sealed by tokens and only fires once the unabsorbed window is over budget`() {
        assertEquals(5000, DIGEST_WINDOW_TOKENS)
        assertEquals(2000, DIGEST_RECAP_BATCH_TOKENS)
        val files = listOf(digestOf("story-0002", base = 1, count = 10))

        // 总量没超过窗口预算，先不固化
        assertTrue(files.storyRecapBatch(windowTokens = entryTokens * 20, batchTokens = entryTokens * 2).isEmpty())
        // 超过窗口预算后，从最旧的开始整条取，攒到约一批的量
        val batch = files.storyRecapBatch(windowTokens = entryTokens * 5, batchTokens = entryTokens * 2)
        assertEquals(listOf("S-0001", "S-0002"), batch.map { it.id })
        // 最后一条允许让总量略超，不切半条
        val over = files.storyRecapBatch(windowTokens = entryTokens * 5, batchTokens = entryTokens * 2 + 5)
        assertEquals(listOf("S-0001", "S-0002", "S-0003"), over.map { it.id })
    }

    @Test
    fun `full block and already absorbed digests do not count toward the window`() {
        // 整篇注入的块：梗概再多也不进窗口、不触发固化
        val full = listOf(
            file("/diary/story-0002.md", "---\nname: story-0002\nstatus: pending\n---\n总结"),
            digestOf("story-0002", base = 1, count = 10),
        )
        assertTrue(full.storyRecapBatch(windowTokens = entryTokens * 5, batchTokens = entryTokens * 2).isEmpty())

        // 已被前情提要吸收的条目不重复参与
        val absorbed = listOf(
            digestOf("story-0002", base = 1, count = 10),
            file(recapPathOf(1), composeStoryRecap(1, fromOrder = 1, toOrder = 8, count = 8, text = "旧事提要。")),
        )
        // 只剩 S-0009、S-0010 两条，没超过窗口预算
        assertTrue(absorbed.storyRecapBatch(windowTokens = entryTokens * 5, batchTokens = entryTokens * 2).isEmpty())

        val partly = listOf(
            digestOf("story-0002", base = 1, count = 10),
            file(recapPathOf(1), composeStoryRecap(1, fromOrder = 1, toOrder = 3, count = 3, text = "旧事提要。")),
        )
        // 剩 7 条超过预算，从第一条未吸收的 S-0004 开始取
        val batch = partly.storyRecapBatch(windowTokens = entryTokens * 5, batchTokens = entryTokens * 2)
        assertEquals(listOf("S-0004", "S-0005"), batch.map { it.id })
    }

    @Test
    fun `repeated oldest batches bring the window back into the 3000 to 5000 band`() {
        val windowTokens = entryTokens * 5
        val batchTokens = entryTokens * 2
        var files = listOf(digestOf("story-0002", base = 1, count = 12))
        var recaps = 0
        while (true) {
            val batch = files.storyRecapBatch(windowTokens = windowTokens, batchTokens = batchTokens)
            if (batch.isEmpty()) break
            recaps++
            files = files + file(
                recapPathOf(recaps),
                composeStoryRecap(recaps, batch.first().order, batch.last().order, batch.size, "提要$recaps"),
            )
        }
        // 12 条每次固化最旧 2 条：固化 4 次后剩 4 条，落在 3-5 条的预算区间里
        assertEquals(4, recaps)
        val remaining = files.unabsorbedStoryDigests()
        assertEquals(listOf("S-0009", "S-0010", "S-0011", "S-0012"), remaining.map { it.id })
        val total = remaining.sumOf { estimateTokens(it.digest) }
        assertTrue(total in (windowTokens - batchTokens)..windowTokens)
    }

    @Test
    fun `each digest id maps to its own passage of the diary`() {
        val summary = "## 经过\n\n第一场：雨夜相遇。\n\n第二场：药铺争执。\n\n第三场：独自回家。\n\n## 此刻\n\n场景：深夜。"
        val files = listOf(
            file(
                "/diary/story-0001.md",
                "---\nname: story-0001\nstatus: digested\n---\n$summary",
            ),
            file(
                "/digest/story-0001.md",
                composeStoryDigest("story-0001", baseOrder = 1, digests = listOf("雨夜相遇", "药铺争执", "独自回家")),
            ),
        )

        val passages = files.allStoryPassages()
        assertEquals(listOf("S-0001", "S-0002", "S-0003"), passages.map { it.id })
        assertEquals(listOf(0, 1, 2), passages.map { it.index })
        assertEquals("第一场：雨夜相遇。", passages[0].text)
        assertEquals("第二场：药铺争执。", passages[1].text)
        assertEquals("药铺争执", passages[1].digest)
        assertEquals("第三场：独自回家。", files.storyPassageOf("S-0003")?.text)

        // 「此刻」不进段落；编号不存在、不是编号都返回 null
        assertTrue(passages.none { it.text.contains("深夜") })
        assertNull(files.storyPassageOf("S-0099"))
        assertNull(files.storyPassageOf("/diary/story-0001.md"))
        assertTrue(isStoryPassageId("S-0007"))
        assertTrue(isStoryPassageId(" s-0007 "))
        assertTrue(!isStoryPassageId("story-0007"))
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
        val files = listOf(digestOf("story-0002", base = 1, count = 3))
        assertEquals(0, files.absorbedDigestOrder())
        assertEquals(4, nextDigestOrder(files))
    }
}
