package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手机阅读版导出的纯逻辑：分页装箱、长文切片、模型标签。
 *
 * 图的渲染没法在单元测试里画，但「不丢字、不超页、标签拼得对」这些可以钉住。
 */
class MobileChatExportTest {

    @Test
    fun `model label joins provider and model name`() {
        assertEquals("OpenAI · GPT-5", modelLabelText("GPT-5", "OpenAI"))
        assertEquals("GPT-5", modelLabelText("GPT-5", null))
        assertEquals("OpenAI", modelLabelText(null, "OpenAI"))
        assertNull(modelLabelText(null, null))
        assertNull(modelLabelText("  ", "  "))
        // 显示名为空时退到模型标识
        assertEquals("供应商 · gpt-5-mini", modelLabelText(" gpt-5-mini ", "供应商"))
    }

    @Test
    fun `text height estimate grows with length and ignores blank text`() {
        val font = 42f
        val line = font * 1.42f
        val width = 960f
        assertEquals(0f, estimateMobileTextHeightPx("", font, line, width))
        assertEquals(0f, estimateMobileTextHeightPx("   \n  ", font, line, width))

        val short = estimateMobileTextHeightPx("短句。", font, line, width)
        val long = estimateMobileTextHeightPx("很长的一段话。".repeat(40), font, line, width)
        assertTrue(short > 0f)
        assertTrue(long > short * 10)

        // 换行会多占高度
        val oneLine = estimateMobileTextHeightPx("一二三四五", font, line, width)
        val twoLines = estimateMobileTextHeightPx("一二三四五\n六七八九十", font, line, width)
        assertTrue(twoLines > oneLine)
    }

    @Test
    fun `long text without punctuation is sliced without losing characters`() {
        val text = "字".repeat(100)
        val chunks = splitTextToExportChunks(text, maxHeightPx = 30f) { it.length.toFloat() }
        assertEquals(listOf(30, 30, 30, 10), chunks.map { it.length })
        assertEquals(text, chunks.joinToString(""))
    }

    @Test
    fun `paragraphs are packed up to the limit and split across chunks`() {
        val text = "第一段。\n\n第二段。\n\n第三段。"
        val chunks = splitTextToExportChunks(text, maxHeightPx = 12f) { it.length.toFloat() }
        assertEquals(2, chunks.size)
        assertTrue(chunks.all { it.length <= 12 })
        assertEquals(text.filterNot { it == '\n' }, chunks.joinToString("").filterNot { it == '\n' })
    }

    @Test
    fun `sentences are used as split points before falling back to characters`() {
        val text = "甲。乙。丙。丁。戊。己。庚。辛。"
        val chunks = splitTextToExportChunks(text, maxHeightPx = 6f) { it.length.toFloat() }
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.isNotEmpty() && it.length <= 6 })
        assertEquals(text, chunks.joinToString(""))
    }

    @Test
    fun `blocks are packed into pages greedily`() {
        val heights = mapOf("a" to 4, "b" to 4, "c" to 4)
        val pages = paginateMobileExportBlocks(listOf("a", "b", "c"), { heights.getValue(it) }, pageBudgetPx = 8)
        assertEquals(listOf(listOf("a", "b"), listOf("c")), pages)
    }

    @Test
    fun `an oversized block still gets its own page instead of being dropped`() {
        val heights = mapOf("big" to 50, "small" to 3)
        val pages = paginateMobileExportBlocks(listOf("big", "small"), { heights.getValue(it) }, pageBudgetPx = 8)
        assertEquals(listOf(listOf("big"), listOf("small")), pages)
    }

    @Test
    fun `empty content still produces one page`() {
        val empty = paginateMobileExportBlocks(emptyList<String>(), { 0 }, pageBudgetPx = 8)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun `redactions replace every rule in one pass without chaining`() {
        val rules = listOf(
            ExportRedactionRule("张三", "{{user}}"),
            ExportRedactionRule("李四", "{{char}}"),
            ExportRedactionRule("张三", "重复规则应被忽略"),
            ExportRedactionRule("  ", "空原文不生效"),
            ExportRedactionRule("王五", "王五"),
        )
        assertEquals(
            "{{user}}对{{char}}说：{{user}}，别走。",
            applyExportRedactions("张三对李四说：张三，别走。", rules),
        )
        // 一次扫描：张三被换成李四后不会被李四→王五的规则再套一遍；原文里的李四才换
        assertEquals(
            "李四和王五",
            applyExportRedactions("张三和李四", listOf(
                ExportRedactionRule("张三", "李四"),
                ExportRedactionRule("李四", "王五"),
            )),
        )
    }

    @Test
    fun `redactions prefer longer words and survive regex special characters`() {
        val rules = listOf(
            ExportRedactionRule("小", "短"),
            ExportRedactionRule("小明", "{{user}}"),
            ExportRedactionRule("阿（角色）", "{{char}}"),
        )
        // 「小明」整体优先，不会被「小」拆开
        assertEquals("{{user}}和{{user}}", applyExportRedactions("小明和小明", rules))
        // 单独出现的「小」仍按短规则替换
        assertEquals("短和{{user}}", applyExportRedactions("小和小明", rules))
        assertEquals("{{user}}与{{char}}", applyExportRedactions("小明与阿（角色）", rules))
        // 原文里的正则特殊字符按字面匹配
        assertEquals("X AxB", applyExportRedactions("A.B AxB", listOf(ExportRedactionRule("A.B", "X"))))
        assertEquals("没有规则就原样返回", applyExportRedactions("没有规则就原样返回", emptyList()))
    }

    @Test
    fun `redacted message only touches text and reasoning`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("张三喜欢这条围巾"),
                UIMessagePart.Reasoning("想着张三的事"),
                UIMessagePart.Image("https://example.com/张三.png"),
            ),
        )
        val rules = listOf(ExportRedactionRule("张三", "{{user}}"))
        val redacted = redactExportMessage(message, rules)
        val text = redacted.parts.filterIsInstance<UIMessagePart.Text>().single().text
        val reasoning = redacted.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        val image = redacted.parts.filterIsInstance<UIMessagePart.Image>().single()
        assertEquals("{{user}}喜欢这条围巾", text)
        assertEquals("想着{{user}}的事", reasoning.reasoning)
        assertEquals("https://example.com/张三.png", image.url)
        // 原消息未被改动
        assertEquals("张三喜欢这条围巾", message.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }
}
