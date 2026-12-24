package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.prompts.STORY_DIGEST_PROMPT
import me.rerere.rikkahub.data.ai.prompts.STORY_RECAP_PROMPT
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.repository.FakeMemoryDAO
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 剧情后台整理的纯逻辑：模型输出怎么解、前情提要怎么洗、用户设定文件怎么自动补建。
 *
 * 这些逻辑最容易出的问题是「模型没按格式来时静默丢数据」，
 * 所以每条都盯住一个具体的坏输入。
 */
class StoryConsolidationTest {

    @Test
    fun `a digest tag is read and cleaned`() {
        val raw = """
            好的，下面是梗概。

            <digest>
            澄把伞塞给他，说自己用不上，然后淋雨回了宿舍。
            </digest>
        """.trimIndent()

        assertEquals("澄把伞塞给他，说自己用不上，然后淋雨回了宿舍。", parseStoryDigestOutput(raw))
        assertEquals("一句话", parseStoryDigestOutput("<digest>梗概：一句话</digest>"))
    }

    @Test
    fun `an output without a proper tag yields no digest`() {
        assertNull(parseStoryDigestOutput("模型没按格式来，写了一段散文"))
        assertNull(parseStoryDigestOutput("<digest></digest>"))
        assertNull(parseStoryDigestOutput("<digest>   </digest>"))
    }

    @Test
    fun `digests get cleaned and capped at one hundred twenty chars`() {
        assertEquals("澄把伞给了对方", normalizeDigest("梗概：澄把伞给了对方"))
        assertEquals("澄把伞给了对方", normalizeDigest("“澄把伞给了对方”"))
        assertEquals("澄把伞给了对方 然后走了", normalizeDigest("澄把伞给了对方\n然后走了"))

        val long = "字".repeat(STORY_DIGEST_MAX_CHARS + 50)
        assertEquals(STORY_DIGEST_MAX_CHARS, normalizeDigest(long).length)
        assertEquals(120, STORY_DIGEST_MAX_CHARS)
    }

    @Test
    fun `an overlong digest is cut at the last sentence end instead of mid-sentence`() {
        val long = "字".repeat(80) + "。" + "尾".repeat(60)
        val capped = normalizeDigest(long)
        assertEquals("字".repeat(80) + "。", capped)
        assertTrue(capped.length <= STORY_DIGEST_MAX_CHARS)
    }

    @Test
    fun `the digest prompt no longer asks the background model to edit user files`() {
        assertFalse(STORY_DIGEST_PROMPT.contains("profile_append"))
        assertFalse(STORY_DIGEST_PROMPT.contains("preferences_append"))
        assertTrue(STORY_DIGEST_PROMPT.contains("<digest>"))
    }

    @Test
    fun `enabling roleplay creates empty user files and leaves existing content alone`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())

        val created = ensureRoleplayUserFiles(repository, "assistant")
        assertEquals(listOf(MemoryFile.PROFILE_PATH, MemoryFile.PREFERENCES_PATH), created)
        assertTrue(repository.getFile("assistant", MemoryFile.PROFILE_PATH)!!.content.isEmpty())
        assertTrue(repository.getFile("assistant", MemoryFile.PREFERENCES_PATH)!!.content.isEmpty())

        // 已有内容一个字不动，只补缺的那份
        repository.writeFile("assistant", MemoryFile.PROFILE_PATH, "玩家是旅人\n")
        repository.deleteFile("assistant", MemoryFile.PREFERENCES_PATH)
        val refilled = ensureRoleplayUserFiles(repository, "assistant")
        assertEquals(listOf(MemoryFile.PREFERENCES_PATH), refilled)
        assertEquals("玩家是旅人\n", repository.getFile("assistant", MemoryFile.PROFILE_PATH)!!.content)
        assertTrue(repository.getFile("assistant", MemoryFile.PREFERENCES_PATH)!!.content.isEmpty())

        // 都齐了再调用不会重复建
        assertTrue(ensureRoleplayUserFiles(repository, "assistant").isEmpty())
    }

    @Test
    fun `recap text loses its heading and gets capped by tokens`() {
        assertEquals(
            "澄把伞给了对方。\n两人约在药店门口碰面。",
            cleanRecapText("前情提要\n\n澄把伞给了对方。\n两人约在药店门口碰面。"),
        )
        assertEquals("正文", cleanRecapText("# 前情提要\n正文"))

        val long = "字".repeat(5000)
        val cleaned = cleanRecapText(long)
        assertEquals(RECAP_MAX_TOKENS, estimateTokens(cleaned))
        assertTrue(estimateTokens(cleaned) <= 1000)
        // 按同一把估算尺，1000 token 上限允许的汉字比之前的 1000 字多
        assertTrue(cleaned.length > 1000)
    }

    @Test
    fun `the recap prompt asks for tokens instead of characters`() {
        assertTrue(STORY_RECAP_PROMPT.contains("1000 tokens 以内"))
        assertFalse(STORY_RECAP_PROMPT.contains("1000 字以内"))
    }

    @Test
    fun `the recap prompt organizes by events and drops states that go stale`() {
        // 按事情本身重新组织，可以合并零碎条目分段讲，但先后顺序不能乱
        assertTrue(STORY_RECAP_PROMPT.contains("按事件的来龙去脉重新组织"))
        assertTrue(STORY_RECAP_PROMPT.contains("可以分成几个自然段"))
        assertTrue(STORY_RECAP_PROMPT.contains("先后不能颠倒"))
        assertFalse(STORY_RECAP_PROMPT.contains("按时间顺序写"))
        // 会过期的状态不写：悬而未决、谁还不知道什么
        assertTrue(STORY_RECAP_PROMPT.contains("不要写「还悬着什么」"))
        assertFalse(STORY_RECAP_PROMPT.contains("没有了结的写清"))
        assertFalse(STORY_RECAP_PROMPT.contains("尚未知晓"))
    }

    @Test
    fun `recap input carries ids and digests without real dates`() {
        val input = buildRecapInput(
            listOf(
                StoryDigestEntry("S-0001", "story-0001", 1, "澄把伞塞给他。"),
                StoryDigestEntry("S-0002", "story-0002", 2, "第二天他走了。"),
            )
        )
        assertTrue(input.contains("- S-0001 澄把伞塞给他。"))
        assertTrue(input.contains("- S-0002 第二天他走了。"))
        assertFalse(input.contains("2026"))
        assertFalse(input.contains("（"))
    }

    @Test
    fun `story and daily stores both wait for two blocks`() {
        assertEquals(2, minBlocksFor(listOf(Assistant(roleplayMode = true))))
        assertEquals(2, minBlocksFor(listOf(Assistant())))
        assertEquals(2, minBlocksFor(listOf(Assistant(roleplayMode = true), Assistant())))
        assertEquals(2, minBlocksFor(emptyList()))
    }

    @Test
    fun `roleplay stores do not get an undo snapshot`() {
        assertFalse(rollbackAllowedFor(listOf(Assistant(roleplayMode = true))))
        assertFalse(rollbackAllowedFor(emptyList()))
        assertTrue(rollbackAllowedFor(listOf(Assistant())))
        // 混合库仍按日常管线走，会改长期文件，保留回滚
        assertTrue(rollbackAllowedFor(listOf(Assistant(roleplayMode = true), Assistant())))
    }

    @Test
    fun `story pending items are grouped from blocks without checking the conversation`() {
        val id = "11111111-2222-3333-4444-555555555555"
        fun block(name: String, conversation: String?) = MemoryBlock(
            path = "/diary/$name.md",
            name = name,
            status = MemoryBlock.Status.PENDING,
            conversationId = conversation,
            fromMs = 1L,
            toMs = 2L,
            summary = "## 经过\n\n正文。",
        )
        // story-0008 的来源对话字段读不出来：以前会被当成没有可整理的对话而悄悄漏掉
        val items = storyPendingItems(
            memoryId = "mem",
            blocks = listOf(block("story-0008", null), block("story-0009", id), block("story-0010", id)),
            automatic = true,
        )
        assertEquals(3, items.sumOf { it.blocks })
        assertEquals(setOf(1, 2), items.map { it.blocks }.toSet())
        assertEquals(0, items.sumOf { it.turns })
        assertTrue(items.all { it.automatic && it.memoryId == "mem" })
    }
}
