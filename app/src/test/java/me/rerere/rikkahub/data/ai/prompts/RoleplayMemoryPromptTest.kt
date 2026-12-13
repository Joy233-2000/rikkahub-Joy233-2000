package me.rerere.rikkahub.data.ai.prompts

import me.rerere.rikkahub.data.ai.composeStoryDigest
import me.rerere.rikkahub.data.ai.composeStoryRecap
import me.rerere.rikkahub.data.ai.recapPathOf
import me.rerere.rikkahub.data.model.MemoryFile
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class RoleplayMemoryPromptTest {

    private fun file(path: String, content: String) =
        MemoryFile(path = path, content = content, updatedAt = 0L)

    private fun profile() = file(
        "/profile.md",
        "---\nname: profile\ntitle: 玩家\n---\n玩家扮演一名在雨夜赶路的旅人。",
    )

    /** 块名带日期，覆盖范围的终点也落在同一天，注入时标出来的日期才对得上 */
    private fun pendingBlock(): MemoryFile {
        val at = java.time.LocalDate.of(2026, 12, 8)
            .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        return file(
            "/diary/2026-12-08-083015.md",
            "---\nname: 2026-12-08-083015\nstatus: pending\nconversation: c-1\n" +
                "fromMs: $at\ntoMs: $at\n---\n## 经过\n澄把伞塞给了他。",
        )
    }

    private fun digest() = file(
        "/digest/2026-12-01-090000.md",
        composeStoryDigest(
            block = "2026-12-01-090000",
            baseOrder = 3,
            pairs = listOf("澄在雨里把伞塞给他" to "澄把伞塞给他，自己淋着回了宿舍"),
        ),
    )

    private fun recap() = file(
        recapPathOf(1),
        composeStoryRecap(seq = 1, fromOrder = 1, toOrder = 2, count = 2, text = "更早的时候，两人刚认识。"),
    )

    @Test
    fun `the story block carries both long-term files in full`() {
        val prompt = buildRoleplayMemoryPrompt(listOf(profile(), pendingBlock()))
        assertTrue(prompt.contains("玩家扮演一名在雨夜赶路的旅人。"))
        assertTrue(prompt.contains("<profile version="))
        assertTrue(prompt.contains("<preferences version="))
    }

    @Test
    fun `recap, digest and the pending summary are all injected`() {
        val prompt = buildRoleplayMemoryPrompt(listOf(profile(), recap(), digest(), pendingBlock()))
        assertTrue(prompt.contains("更早的时候，两人刚认识。"))
        // 梗概带切片编号，模型靠它追溯原文；组上那一行给出原文文件，编号才不会是个死字符串
        assertTrue(prompt.contains("澄把伞塞给他，自己淋着回了宿舍"))
        assertTrue(prompt.contains("↳ S-0003"))
        assertTrue(prompt.contains("· /digest/2026-12-01-090000.md"))
        // 待整理的总结整篇给
        assertTrue(prompt.contains("<latest_summary date=\"2026-12-08\">"))
        assertTrue(prompt.contains("澄把伞塞给了他。"))
    }

    @Test
    fun `already digested blocks are represented by the digest, not repeated in full`() {
        val digested = file(
            "/diary/2026-11-20-090000.md",
            "---\nname: 2026-11-20-090000\nstatus: digested\n---\n这段正文不该再出现。",
        )
        val prompt = buildRoleplayMemoryPrompt(listOf(profile(), digested))
        assertFalse(prompt.contains("这段正文不该再出现。"))
    }

    @Test
    fun `the model is told it may look things up on its own`() {
        val prompt = buildRoleplayMemoryPrompt(listOf(profile()))
        assertTrue(prompt.contains("不用等玩家开口"))
        assertTrue(prompt.contains("按编号找原文"))
        assertTrue(prompt.contains("/digest/"))
        assertTrue(prompt.contains("搜："))
        // 剧情模式没有清单，也没有「关于用户的记录」这种陪伴式说法
        assertFalse(prompt.contains("<memory_listing>"))
    }

    @Test
    fun `empty memory still produces a usable block`() {
        val prompt = buildRoleplayMemoryPrompt(emptyList())
        assertTrue(prompt.contains("<profile version=\"new\">"))
        assertTrue(prompt.contains("</memory_system>"))
    }
}
