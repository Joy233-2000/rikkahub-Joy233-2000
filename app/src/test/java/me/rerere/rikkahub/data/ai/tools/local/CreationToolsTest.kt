package me.rerere.rikkahub.data.ai.tools.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CreationToolsTest {

    /** 纯内存的设置存储：测试里不落盘，避开 Windows 上 DataStore 写文件的环境问题 */
    private class MemoryPreferencesStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = runBlocking {
        storeScope.coroutineContext.job.cancelAndJoin()
    }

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

    @Test
    fun `appending to a mode injection adds a paragraph and keeps tuned rules`() {
        val id = Uuid.random()
        val tuned = PromptInjection.ModeInjection(
            id = id,
            name = "语气",
            enabled = false,
            priority = 7,
            position = InjectionPosition.BEFORE_SYSTEM_PROMPT,
            content = "说话简短。",
            injectDepth = 9,
            role = MessageRole.ASSISTANT,
        )
        val base = settings().copy(modeInjections = listOf(tuned))

        val edit = appendCreationModeInjection(base, id, "  别用感叹号。 ")

        assertNull(edit.error)
        val item = requireNotNull(edit.item)
        assertEquals("说话简短。\n\n别用感叹号。", item.content)
        assertEquals("语气", item.name)
        assertEquals(7, item.priority)
        assertEquals(InjectionPosition.BEFORE_SYSTEM_PROMPT, item.position)
        assertEquals(9, item.injectDepth)
        assertEquals(MessageRole.ASSISTANT, item.role)
        assertFalse(item.enabled)
    }

    @Test
    fun `appending to a quick message preserves existing text`() {
        val id = Uuid.random()
        val base = settings().copy(quickMessages = listOf(QuickMessage(id = id, title = "问好", content = "你好。")))

        val edit = appendCreationQuickMessage(base, id, "今天也辛苦了。")

        assertNull(edit.error)
        val item = requireNotNull(edit.item)
        assertEquals("你好。\n\n今天也辛苦了。", item.content)
        assertEquals("问好", item.title)
    }

    @Test
    fun `appending rejects blank additions, missing targets and overlong results`() {
        val id = Uuid.random()
        val base = settings().copy(
            quickMessages = listOf(QuickMessage(id = id, title = "长文", content = "字".repeat(MAX_CREATION_CONTENT_CHARS - 2)))
        )

        assertNotNull(appendCreationQuickMessage(base, id, "   ").error)
        assertNotNull(appendCreationQuickMessage(base, Uuid.random(), "再补一句").error)
        assertNotNull(appendCreationQuickMessage(base, id, "太长了").error)
    }

    @Test
    fun `listing hides content and reading returns only the chosen item`() = runBlocking {
        val store = SettingsStore(MemoryPreferencesStore(), storeScope)
        store.awaitLoaded()
        val quickId = Uuid.random()
        val modeId = Uuid.random()
        store.update {
            it.copy(
                quickMessages = listOf(QuickMessage(id = quickId, title = "问好", content = "快捷消息的正文")),
                modeInjections = listOf(newCreationModeInjection(modeId, "语气", "模式注入的正文")),
            )
        }
        val tools = buildCreationTools(store).associateBy { it.name }
        suspend fun call(name: String, args: JsonObjectBuilder.() -> Unit): JsonObject {
            val output = tools.getValue(name).execute(buildJsonObject(args))
            return Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject
        }

        val quickListed = call("list_creation_library") { put("kind", "quick_messages") }
            .getValue("items").jsonArray.single().jsonObject
        assertEquals(quickId.toString(), quickListed.getValue("id").jsonPrimitive.content)
        assertEquals("问好", quickListed.getValue("title").jsonPrimitive.content)
        assertNull(quickListed["content"])

        val modeListed = call("list_creation_library") { put("kind", "mode_injections") }
            .getValue("items").jsonArray.single().jsonObject
        assertEquals(modeId.toString(), modeListed.getValue("id").jsonPrimitive.content)
        assertEquals("语气", modeListed.getValue("name").jsonPrimitive.content)
        assertNull(modeListed["content"])

        val read = call("read_creation_item") {
            put("kind", "mode_injections")
            put("id", modeId.toString())
        }
        assertEquals("模式注入的正文", read.getValue("content").jsonPrimitive.content)

        val readMissing = call("read_creation_item") {
            put("kind", "quick_messages")
            put("id", Uuid.random().toString())
        }
        assertNotNull(readMissing["error"])

        val appended = call("append_mode_injection") {
            put("id", modeId.toString())
            put("content", "新加的一段。")
        }
        assertTrue(appended.getValue("ok").jsonPrimitive.content.toBoolean())
        val updated = store.settingsFlow.value.modeInjections.single()
        assertEquals("模式注入的正文\n\n新加的一段。", updated.content)
        assertEquals("语气", updated.name)
    }
}
