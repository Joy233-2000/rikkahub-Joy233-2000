package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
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
    fun `slices and digests pair up in order`() {
        val raw = """
            好的，下面是切片。

            <slice>
            澄把伞塞给了他，说自己用不上。
            </slice>
            <digest>
            澄把伞给了对方，理由是对方有伞，她自己用不上。
            </digest>

            <slice>
            两人约在药店门口碰面。
            </slice>
            <digest>
            澄和对方约定在药店门口碰面。
            </digest>
        """.trimIndent()

        val drafts = parseStoryDigestOutput(raw)
        assertEquals(2, drafts.size)
        assertEquals("澄把伞塞给了他，说自己用不上。", drafts[0].text)
        assertTrue(drafts[0].digest.startsWith("澄把伞给了对方"))
        assertEquals("两人约在药店门口碰面。", drafts[1].text)
    }

    @Test
    fun `a digest written before its slice still pairs by order`() {
        // 模型偶尔把 digest 提到 slice 前面写；两路分别抓再按顺序配对，所以不会错位
        val raw = """
            <digest>第一件事的梗概</digest>
            <slice>第一件事的原文</slice>
            <digest>第二件事的梗概</digest>
            <slice>第二件事的原文</slice>
        """.trimIndent()

        val drafts = parseStoryDigestOutput(raw)
        assertEquals(2, drafts.size)
        assertEquals("第一件事的原文", drafts[0].text)
        assertEquals("第一件事的梗概", drafts[0].digest)
        assertEquals("第二件事的原文", drafts[1].text)
    }

    @Test
    fun `unpaired tags are dropped instead of shifting the rest`() {
        val raw = """
            <slice>有原文但没梗概</slice>
            <slice>第二片原文</slice>
            <digest>第二片梗概</digest>
            <slice>第三片只有原文</slice>
        """.trimIndent()

        // 3 片原文、1 条梗概：按顺序配对只会成功一对，剩下的尾巴丢掉。
        // 宁可少一条，也不要把第三片的原文配到第一片的梗概上
        val drafts = parseStoryDigestOutput(raw)
        assertEquals(1, drafts.size)
        assertEquals("有原文但没梗概", drafts[0].text)
        assertEquals("第二片梗概", drafts[0].digest)
    }

    @Test
    fun `digests get cleaned and capped`() {
        assertEquals("澄把伞给了对方", normalizeDigest("梗概：澄把伞给了对方"))
        assertEquals("澄把伞给了对方", normalizeDigest("“澄把伞给了对方”"))
        assertEquals("澄把伞给了对方 然后走了", normalizeDigest("澄把伞给了对方\n然后走了"))

        val long = "字".repeat(STORY_DIGEST_MAX_CHARS + 50)
        assertEquals(STORY_DIGEST_MAX_CHARS, normalizeDigest(long).length)
    }

    @Test
    fun `nothing usable in the output yields no slices`() {
        assertTrue(parseStoryDigestOutput("模型没按格式来，写了一段散文").isEmpty())
        assertTrue(parseStoryDigestOutput("<slice></slice><digest></digest>").isEmpty())
    }

    @Test
    fun `appends are parsed into list lines`() {
        val raw = """
            <slice>原文</slice>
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
        val appends = parseStoryAppendOutput("<slice>原文</slice><digest>梗概</digest>")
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
    fun `story stores cut one block at a time`() {
        assertEquals(1, minBlocksFor(listOf(Assistant(roleplayMode = true))))
        // 日常模式攒两块再跑，省一次重发记忆库
        assertEquals(2, minBlocksFor(listOf(Assistant())))
        // 混合库按日常走：剧情库不该和日常助手共用
        assertEquals(2, minBlocksFor(listOf(Assistant(roleplayMode = true), Assistant())))
        assertEquals(2, minBlocksFor(emptyList()))
    }
}
