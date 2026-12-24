package me.rerere.rikkahub.ui.pages.assistant.detail

import java.time.LocalDate
import java.time.ZoneId
import me.rerere.rikkahub.data.ai.MemoryBlock
import me.rerere.rikkahub.data.ai.composeStoryDigest
import me.rerere.rikkahub.data.ai.composeStoryRecap
import me.rerere.rikkahub.data.ai.estimateTokens
import me.rerere.rikkahub.data.ai.recapPathOf
import me.rerere.rikkahub.data.model.MemoryFile
import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantMemoryInjectionTest {

    private fun file(path: String, content: String) = MemoryFile(path = path, content = content, updatedAt = 0L)

    private fun diary(name: String, body: String) = file(
        "/diary/$name.md",
        "---\nname: $name\nstatus: digested\n---\n$body",
    )

    private fun digest(block: String, base: Int, digests: List<String>) = file(
        "/digest/$block.md",
        composeStoryDigest(block = block, baseOrder = base, digests = digests),
    )

    private fun recap(seq: Int, from: Int, to: Int, count: Int, text: String) = file(
        recapPathOf(seq),
        composeStoryRecap(seq = seq, fromOrder = from, toOrder = to, count = count, text = text),
    )

    private fun block(name: String, day: LocalDate): MemoryBlock {
        val from = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val file = MemoryFile(
            "/diary/$name.md",
            "---\nname: $name\nstatus: digested\nfromMs: $from\ntoMs: ${from + 3_600_000}\n---\n正文",
            updatedAt = 0,
        )
        return MemoryBlock.parse(file)!!
    }

    @Test
    fun `story blocks are labelled by story name, not by real date`() {
        val blocks = listOf(
            block("story-0003", LocalDate.of(2026, 12, 20)),
            block("story-0002", LocalDate.of(2026, 12, 19)),
        )

        assertEquals("story-0002、story-0003", injectionBlockLabels(blocks, roleplay = true))
    }

    @Test
    fun `daily blocks keep being labelled by their dates`() {
        val blocks = listOf(
            block("story-0002", LocalDate.of(2026, 12, 19)),
            block("story-0003", LocalDate.of(2026, 12, 20)),
        )

        assertEquals("12-19、12-20", injectionBlockLabels(blocks, roleplay = false))
    }

    @Test
    fun `roleplay injected tokens add summaries, digest list and recaps but not the user cards`() {
        // 三块总结：最新两块整篇注入（story-0002、story-0003），story-0001 的梗概进列表
        val base = listOf(
            diary("story-0001", "第一块正文。"),
            digest("story-0001", base = 1, digests = listOf("第一条梗概", "第二条梗概", "第三条梗概", "第四条梗概")),
            diary("story-0002", "第二块正文。"),
            // 整篇注入的块，它的梗概不进列表、也不该算进 token
            digest("story-0002", base = 5, digests = listOf("不该算的梗概")),
            diary("story-0003", "第三块正文。"),
            // 前两条已被前情提要吸收，S-0003、S-0004 仍列在梗概列表里
            recap(1, from = 1, to = 2, count = 2, text = "更早的提要。"),
        )
        val expected = estimateTokens("第二块正文。") +
            estimateTokens("第三块正文。") +
            estimateTokens("· /diary/story-0001.md\n  - 第三条梗概  ↳ S-0003\n  - 第四条梗概  ↳ S-0004\n") +
            estimateTokens("更早的提要。\n\n")
        assertEquals(expected, roleplayInjectionTokens(base))

        // profile / preferences 是玩家手写的设定，不参与统计
        val withCards = base + listOf(
            file("/profile.md", "---\nname: profile\n---\n" + "很长的角色卡。".repeat(200)),
            file("/preferences.md", "---\nname: preferences\n---\n" + "很长的偏好说明。".repeat(200)),
        )
        assertEquals(expected, roleplayInjectionTokens(withCards))
    }

    @Test
    fun `roleplay tokens count recaps even when there are no digests left in the list`() {
        val files = listOf(
            diary("story-0001", "第一块正文。"),
            digest("story-0001", base = 1, digests = listOf("唯一一条梗概")),
            recap(1, from = 1, to = 1, count = 1, text = "旧事的提要。"),
        )
        // 唯一一条梗概已被吸收，列表为空；两块总结有一块是 story-0001（最新两块含它）
        assertEquals(
            estimateTokens("第一块正文。") + estimateTokens("旧事的提要。\n\n"),
            roleplayInjectionTokens(files),
        )
    }
}
