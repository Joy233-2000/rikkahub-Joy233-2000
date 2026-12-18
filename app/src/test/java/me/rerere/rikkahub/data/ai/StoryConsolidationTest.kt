package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 剧情后台整理的纯逻辑：模型输出怎么解、追加怎么去重、前情提要怎么洗。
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
    fun `appends are parsed into list lines`() {
        val raw = """
            <digest>梗概</digest>
            <profile_append>
            - 澄是镇上药店的学徒
            她和店长关系不好
            </profile_append>
            <preferences_append>
            - 希望第三人称、慢节奏
            </preferences_append>
        """.trimIndent()

        val appends = parseStoryAppendOutput(raw)
        assertEquals(
            listOf("- 澄是镇上药店的学徒", "- 她和店长关系不好"),
            appends.profile,
        )
        assertEquals(listOf("- 希望第三人称、慢节奏"), appends.preferences)
    }

    @Test
    fun `no append section means nothing to write`() {
        val appends = parseStoryAppendOutput("<digest>梗概</digest>")
        assertTrue(appends.isEmpty)
    }

    @Test
    fun `appending skips lines that are already there`() {
        val current = "- 澄是镇上药店的学徒\n"

        assertNull(mergeStoryLines(current, listOf("- 澄是镇上药店的学徒")))
        assertNull(mergeStoryLines(current, emptyList()))

        val merged = mergeStoryLines(current, listOf("- 澄是镇上药店的学徒", "- 店长姓周"))
        assertEquals("- 澄是镇上药店的学徒\n- 店长姓周\n", merged)
    }

    @Test
    fun `appending to a file without trailing newline keeps a line break`() {
        val merged = mergeStoryLines("- 澄是药店的学徒", listOf("- 店长姓周"))
        assertEquals("- 澄是药店的学徒\n- 店长姓周\n", merged)
    }

    @Test
    fun `recap text loses its heading and gets capped`() {
        assertEquals(
            "澄把伞给了对方。\n两人约在药店门口碰面。",
            cleanRecapText("前情提要\n\n澄把伞给了对方。\n两人约在药店门口碰面。"),
        )
        assertEquals("正文", cleanRecapText("# 前情提要\n正文"))

        val long = "字".repeat(RECAP_MAX_CHARS + 200)
        assertEquals(RECAP_MAX_CHARS, cleanRecapText(long).length)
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
}
