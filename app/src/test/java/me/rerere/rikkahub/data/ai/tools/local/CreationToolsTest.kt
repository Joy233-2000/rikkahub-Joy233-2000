package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CreationToolsTest {

    private fun settings(assistant: Assistant = Assistant(name = "角色")) =
        Settings(
            init = true,
            assistants = listOf(assistant),
            modeInjections = emptyList(),
        )

    @Test
    fun `new lorebook entries use the agreed conservative defaults`() {
        val entry = newCreationLorebookEntry(
            id = Uuid.random(),
            name = "药铺",
            keywords = listOf("药铺"),
            content = "镇东头的药铺，掌柜姓周。",
        )

        assertEquals(100, entry.priority)
        assertEquals(InjectionPosition.AT_DEPTH, entry.position)
        assertEquals(2, entry.injectDepth)
        assertEquals(2, entry.scanDepth)
        assertEquals(MessageRole.USER, entry.role)
        assertFalse(entry.useRegex)
        assertFalse(entry.caseSensitive)
        assertFalse(entry.constantActive)
        assertTrue(entry.enabled)
        assertEquals(listOf("药铺"), entry.keywords)
    }

    @Test
    fun `new mode injections use the agreed defaults`() {
        val injection = newCreationModeInjection(
            id = Uuid.random(),
            name = "角色语气",
            content = "说话简短克制。",
        )

        assertEquals(100, injection.priority)
        assertEquals(InjectionPosition.AFTER_SYSTEM_PROMPT, injection.position)
        assertEquals(MessageRole.USER, injection.role)
        assertTrue(injection.enabled)
    }

    @Test
    fun `new items stay out of every assistant and default to not enabled`() {
        val base = settings()
        val quick = upsertCreationQuickMessage(base, null, "问好", "你好。")
        val mode = upsertCreationModeInjection(quick.settings, null, "语气", "说话简短。")
        val book = upsertCreationLorebook(mode.settings, null, "雾港", "港口城市设定。")
        val entry = upsertCreationLorebookEntry(
            book.settings,
            bookRef = "雾港",
            entryRef = null,
            name = "药铺",
            keywords = listOf("药铺"),
            content = "镇东头的药铺。",
        )

        assertTrue(quick.created && mode.created && book.created && entry.created)
        val final = entry.settings
        assertEquals(1, final.quickMessages.size)
        assertEquals(1, final.modeInjections.size)
        assertEquals(1, final.lorebooks.size)
        assertEquals(1, final.lorebooks.single().entries.size)
        // 一个都没挂到助手下
        val assistant = final.assistants.single()
        assertTrue(assistant.quickMessageIds.isEmpty())
        assertTrue(assistant.modeInjectionIds.isEmpty())
        assertTrue(assistant.lorebookIds.isEmpty())
    }

    @Test
    fun `editing a lorebook entry only touches creative fields and keeps tuned rules`() {
        val bookId = Uuid.random()
        val entryId = Uuid.random()
        val tuned = PromptInjection.RegexInjection(
            id = entryId,
            name = "旧标题",
            enabled = false,
            priority = 7,
            position = InjectionPosition.BOTTOM_OF_CHAT,
            content = "旧正文",
            injectDepth = 9,
            role = MessageRole.ASSISTANT,
            keywords = listOf("旧词"),
            useRegex = true,
            caseSensitive = true,
            scanDepth = 12,
            constantActive = true,
        )
        val base = settings().copy(
            lorebooks = listOf(
                Lorebook(id = bookId, name = "旧书", description = "简介", entries = listOf(tuned))
            )
        )

        val edit = upsertCreationLorebookEntry(
            settings = base,
            bookRef = "旧书",
            entryRef = "旧标题",
            name = "新标题",
            keywords = listOf("新词", " 新词 ", "另一个"),
            content = "新正文",
        )

        assertNull(edit.error)
        val result = edit.item
        assertNotNull(result)
        requireNotNull(result)
        assertEquals("新标题", result.name)
        assertEquals(listOf("新词", "另一个"), result.keywords)
        assertEquals("新正文", result.content)
        // 用户手调过的规则原样保留
        assertEquals(7, result.priority)
        assertEquals(InjectionPosition.BOTTOM_OF_CHAT, result.position)
        assertEquals(9, result.injectDepth)
        assertEquals(MessageRole.ASSISTANT, result.role)
        assertTrue(result.useRegex)
        assertTrue(result.caseSensitive)
        assertEquals(12, result.scanDepth)
        assertTrue(result.constantActive)
        assertFalse(result.enabled)
    }

    @Test
    fun `editing a mode injection only touches name and content`() {
        val id = Uuid.random()
        val tuned = PromptInjection.ModeInjection(
            id = id,
            name = "旧名称",
            enabled = false,
            priority = 7,
            position = InjectionPosition.BEFORE_SYSTEM_PROMPT,
            content = "旧正文",
            injectDepth = 9,
            role = MessageRole.ASSISTANT,
        )
        val base = settings().copy(modeInjections = listOf(tuned))

        val edit = upsertCreationModeInjection(base, id, "新名称", "新正文")

        assertNull(edit.error)
        val result = edit.item
        assertNotNull(result)
        requireNotNull(result)
        assertEquals("新名称", result.name)
        assertEquals("新正文", result.content)
        assertEquals(7, result.priority)
        assertEquals(InjectionPosition.BEFORE_SYSTEM_PROMPT, result.position)
        assertEquals(9, result.injectDepth)
        assertEquals(MessageRole.ASSISTANT, result.role)
        assertFalse(result.enabled)
    }

    @Test
    fun `duplicate names and missing targets are rejected with clear errors`() {
        val base = settings()
        val book = upsertCreationLorebook(base, null, "雾港", null).settings
        assertNotNull(upsertCreationLorebook(book, null, "雾港", null).error)

        val entry = upsertCreationLorebookEntry(book, "雾港", null, "药铺", listOf("药铺"), "正文").settings
        assertNotNull(upsertCreationLorebookEntry(entry, "雾港", null, "药铺", listOf("药铺"), "正文").error)
        assertNotNull(upsertCreationLorebookEntry(entry, "不存在", null, "码头", listOf("码头"), "正文").error)
        assertNotNull(upsertCreationLorebookEntry(entry, "雾港", null, "码头", emptyList(), "正文").error)
    }

    @Test
    fun `deleting an item also clears it from assistants`() {
        val quick = upsertCreationQuickMessage(settings(), null, "问好", "你好。").item!!
        val mode = newCreationModeInjection(Uuid.random(), "语气", "说话简短。")
        val book = Lorebook(
            id = Uuid.random(),
            name = "雾港",
            entries = listOf(newCreationLorebookEntry(Uuid.random(), "药铺", listOf("药铺"), "正文")),
        )
        val assistant = Assistant(
            name = "角色",
            quickMessageIds = setOf(quick.id),
            modeInjectionIds = setOf(mode.id),
            lorebookIds = setOf(book.id),
        )
        val base = Settings(
            init = true,
            assistants = listOf(assistant),
            quickMessages = listOf(quick),
            modeInjections = listOf(mode),
            lorebooks = listOf(book),
        )

        val afterQuick = deleteCreationQuickMessage(base, quick.id)
        assertNull(afterQuick.error)
        assertTrue(afterQuick.settings.quickMessages.isEmpty())
        assertTrue(afterQuick.settings.assistants.single().quickMessageIds.isEmpty())

        val afterMode = deleteCreationModeInjection(afterQuick.settings, mode.id)
        assertNull(afterMode.error)
        assertTrue(afterMode.settings.modeInjections.isEmpty())
        assertTrue(afterMode.settings.assistants.single().modeInjectionIds.isEmpty())

        val afterBook = deleteCreationLorebook(afterMode.settings, "雾港")
        assertNull(afterBook.error)
        assertTrue(afterBook.settings.lorebooks.isEmpty())
        assertTrue(afterBook.settings.assistants.single().lorebookIds.isEmpty())
    }
}
