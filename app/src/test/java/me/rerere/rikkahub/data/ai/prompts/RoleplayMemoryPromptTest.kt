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

    private fun block(name: String, pending: Boolean, body: String) = file(
        "/diary/$name.md",
        "---\nname: $name\nstatus: ${if (pending) "pending" else "digested"}\n---\n$body",
    )

    /** 待整理的块：覆盖时间有真实日期，但文件名和注入内容里都不该露出来 */
    private fun pendingBlock(): MemoryFile {
        val at = java.time.LocalDate.of(2026, 12, 8)
            .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        return file(
            "/diary/story-0003.md",
            "---\nname: story-0003\nstatus: pending\nconversation: c-1\n" +
                "fromMs: $at\ntoMs: $at\n---\n## 经过\n澄把伞塞给了他。",
        )
    }

    private fun digest(block: String, base: Int, digests: List<String>) = file(
        "/digest/$block.md",
        composeStoryDigest(block = block, baseOrder = base, digests = digests),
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
    fun `recap, digest and the latest summary are all injected`() {
        val prompt = buildRoleplayMemoryPrompt(
            listOf(
                profile(),
                recap(),
                block("story-0001", pending = false, body = "更早的正文不该出现。"),
                digest("story-0001", 3, listOf("澄把伞塞给他，自己淋着回了宿舍")),
                block("story-0002", pending = false, body = "中间那块的正文。"),
                pendingBlock(),
            )
        )
        assertTrue(prompt.contains("更早的时候，两人刚认识。"))
        // 梗概带编号，模型靠它追溯原文；组上那一行给出原文文件（日记原文，不是梗概文件）
        assertTrue(prompt.contains("澄把伞塞给他，自己淋着回了宿舍"))
        assertTrue(prompt.contains("↳ S-0003"))
        assertTrue(prompt.contains("· /diary/story-0001.md"))
        assertFalse(prompt.contains("更早的正文不该出现。"))
        // 最新两块整篇给，每篇标签上都带块名，模型不用再靠顺序猜
        assertTrue(prompt.contains("<latest_summary block=\"story-0002\">"))
        assertTrue(prompt.contains("<latest_summary block=\"story-0003\">"))
        assertTrue(prompt.contains("中间那块的正文。"))
        assertTrue(prompt.contains("澄把伞塞给了他。"))
    }

    @Test
    fun `every whole summary carries its own block name, never a real date`() {
        val prompt = buildRoleplayMemoryPrompt(
            listOf(
                profile(),
                block("story-0004", pending = false, body = "## 经过\n\n第四块正文。"),
                pendingBlock(),
            )
        )

        // 两块整篇总结各自带块名（第四块 + 待整理的 story-0003）
        assertTrue(prompt.contains("<latest_summary block=\"story-0003\">"))
        assertTrue(prompt.contains("<latest_summary block=\"story-0004\">"))
        // 标签只写块名，不露真实日期
        assertFalse(prompt.contains("date=\""))
        assertFalse(prompt.contains("2026-"))
    }

    @Test
    fun `the latest two blocks are injected whole and their digests stay out of the window`() {
        val prompt = buildRoleplayMemoryPrompt(
            listOf(
                profile(),
                block("story-0001", pending = false, body = "最早那块的正文。"),
                digest("story-0001", 1, listOf("最早那块的一条梗概")),
                block("story-0002", pending = false, body = "最新前一块的正文。"),
                digest("story-0002", 2, listOf("不该出现的第二条梗概")),
                block("story-0003", pending = false, body = "最新那块的正文。"),
                digest("story-0003", 3, listOf("不该出现的第三条梗概")),
            )
        )
        assertTrue(prompt.contains("最新前一块的正文。"))
        assertTrue(prompt.contains("最新那块的正文。"))
        assertFalse(prompt.contains("最早那块的正文。"))
        // 最新两块的梗概从窗口排除，避免和整篇正文重复
        assertFalse(prompt.contains("不该出现的第二条梗概"))
        assertFalse(prompt.contains("不该出现的第三条梗概"))
        // 更早的块靠梗概代表
        assertTrue(prompt.contains("最早那块的一条梗概"))
        assertTrue(prompt.contains("↳ S-0001"))
    }

    @Test
    fun `only the newest summary keeps its current state section`() {
        val older = block(
            "story-0001",
            pending = false,
            body = "## 经过\n\n旧的经过。\n\n## 此刻\n\n旧的快照不该出现。",
        )
        val newer = block(
            "story-0002",
            pending = false,
            body = "## 经过\n\n新的经过。\n\n## 此刻\n\n新的快照要保留。",
        )
        val prompt = buildRoleplayMemoryPrompt(listOf(profile(), older, newer))

        assertTrue(prompt.contains("旧的经过。"))
        assertFalse(prompt.contains("旧的快照不该出现。"))
        assertTrue(prompt.contains("新的经过。"))
        assertTrue(prompt.contains("新的快照要保留。"))
        assertTrue(prompt.contains("只有最新一篇保留「此刻」"))
    }

    @Test
    fun `a pending block beyond the latest two is still injected whole as a fallback`() {
        val prompt = buildRoleplayMemoryPrompt(
            listOf(
                profile(),
                block("story-0001", pending = true, body = "很早以前没整理的正文。"),
                digest("story-0001", 1, listOf("这条梗概不该出现")),
                block("story-0002", pending = false, body = "中间块的正文。"),
                pendingBlock(),
            )
        )
        assertTrue(prompt.contains("很早以前没整理的正文。"))
        assertFalse(prompt.contains("这条梗概不该出现"))
    }

    @Test
    fun `the memory block never exposes real dates to the model`() {
        val prompt = buildRoleplayMemoryPrompt(
            listOf(
                profile(),
                recap(),
                block("story-0001", pending = false, body = "更早的正文。"),
                digest("story-0001", 3, listOf("更早的梗概")),
                block("story-0002", pending = false, body = "中间块的正文。"),
                pendingBlock(),
            )
        )
        assertFalse(prompt.contains("2026-"))
        assertFalse(prompt.contains("12-08"))
        assertFalse(prompt.contains("date=\""))
        assertTrue(prompt.contains("· /diary/story-0001.md"))
        assertTrue(prompt.contains("↳ S-0003"))
    }

    @Test
    fun `the model is told it may look things up on its own`() {
        val prompt = buildRoleplayMemoryPrompt(listOf(profile()))
        assertTrue(prompt.contains("不用等玩家开口"))
        assertTrue(prompt.contains("按编号读那一段"))
        assertTrue(prompt.contains("story_read"))
        assertTrue(prompt.contains("story_search"))
        assertTrue(prompt.contains("搜："))
        // 剧情模式没有清单，也没有「关于用户的记录」这种陪伴式说法
        assertFalse(prompt.contains("<memory_listing>"))
    }

    @Test
    fun `profile and preferences are player-written read-only files`() {
        val prompt = buildRoleplayMemoryPrompt(listOf(profile()))
        assertTrue(prompt.contains("玩家手写的长期设定"))
        assertTrue(prompt.contains("只读不改"))
        assertFalse(prompt.contains("由后台在整理剧情时维护"))
    }

    @Test
    fun `the roleplay prompt carries no memory write rules`() {
        val prompt = buildRoleplayMemoryPrompt(listOf(profile()))
        assertFalse(prompt.contains("memory_read"))
        assertFalse(prompt.contains("memory_write"))
        assertFalse(prompt.contains("memory_append"))
        assertFalse(prompt.contains("memory_str_replace"))
        assertFalse(prompt.contains("<memory_format>"))
        assertFalse(prompt.contains("什么时候写"))
    }

    @Test
    fun `empty memory still produces a usable block`() {
        val prompt = buildRoleplayMemoryPrompt(emptyList())
        assertTrue(prompt.contains("<profile version=\"new\">"))
        assertTrue(prompt.contains("</memory_system>"))
    }
}
