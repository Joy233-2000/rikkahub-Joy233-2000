package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import kotlin.uuid.Uuid

/**
 * 「创造模式」的工具：让一个专门用来辅助创作的助手，在对话里把角色设定、世界观写成
 * 快捷消息、世界书、模式注入。
 *
 * 几条边界：
 * - 只写公共素材库，不碰任何助手的启用/关联开关。新建的东西默认对谁都不生效，
 *   由用户到对应角色助手的扩展里手动开启。
 * - 模型只写标题、名称、关键词、正文。注入位置、优先级、触发方式全部由下面这套保守默认值
 *   兜底；改旧条目时也原样保留用户手调过的规则，不会被覆盖回默认。
 * - 删除，以及修改/删除已被某个助手启用的条目，都走工具审批让用户确认。
 */

internal const val CREATION_DEFAULT_PRIORITY = 100
internal const val CREATION_DEFAULT_WORLDBOOK_INJECT_DEPTH = 2
internal const val CREATION_DEFAULT_WORLDBOOK_SCAN_DEPTH = 2

private const val MAX_CREATION_NAME_CHARS = 200
internal const val MAX_CREATION_CONTENT_CHARS = 20_000
private const val MAX_CREATION_DESCRIPTION_CHARS = 2_000
private const val MAX_CREATION_KEYWORDS = 30
private const val MAX_CREATION_KEYWORD_CHARS = 100

private const val CREATED_NOTE =
    "已保存到公共素材库，未挂到任何助手，也还没有对任何角色生效；需要到对应角色助手的扩展里手动开启。"
private const val UPDATED_NOTE = "已更新公共素材库中的内容。"

/** 一次纯设置改动：成功时 [item] 是新增/更新后的对象，失败时 [error] 是给模型看的原因 */
internal data class CreationEdit<T>(
    val settings: Settings,
    val item: T? = null,
    val created: Boolean = false,
    val error: String? = null,
)

/** 新建世界书条目的保守默认：普通关键词、非常驻、在指定深度以用户身份注入 */
internal fun newCreationLorebookEntry(
    id: Uuid,
    name: String,
    keywords: List<String>,
    content: String,
): PromptInjection.RegexInjection = PromptInjection.RegexInjection(
    id = id,
    name = name,
    enabled = true,
    priority = CREATION_DEFAULT_PRIORITY,
    position = InjectionPosition.AT_DEPTH,
    content = content,
    injectDepth = CREATION_DEFAULT_WORLDBOOK_INJECT_DEPTH,
    role = MessageRole.USER,
    keywords = keywords,
    useRegex = false,
    caseSensitive = false,
    scanDepth = CREATION_DEFAULT_WORLDBOOK_SCAN_DEPTH,
    constantActive = false,
)

/** 新建模式注入的默认：普通优先级、系统提示词之后，以用户身份插入 */
internal fun newCreationModeInjection(
    id: Uuid,
    name: String,
    content: String,
): PromptInjection.ModeInjection = PromptInjection.ModeInjection(
    id = id,
    name = name,
    enabled = true,
    priority = CREATION_DEFAULT_PRIORITY,
    position = InjectionPosition.AFTER_SYSTEM_PROMPT,
    content = content,
    injectDepth = 4,
    role = MessageRole.USER,
)

internal fun upsertCreationQuickMessage(
    settings: Settings,
    id: Uuid?,
    title: String,
    content: String,
): CreationEdit<QuickMessage> {
    val cleanTitle = title.trim()
    val cleanContent = content.trim()
    if (cleanTitle.isEmpty()) return CreationEdit(settings, error = "标题不能为空")
    if (cleanTitle.length > MAX_CREATION_NAME_CHARS) {
        return CreationEdit(settings, error = "标题不能超过 $MAX_CREATION_NAME_CHARS 字")
    }
    if (cleanContent.isEmpty()) return CreationEdit(settings, error = "正文不能为空")
    if (cleanContent.length > MAX_CREATION_CONTENT_CHARS) {
        return CreationEdit(settings, error = "正文不能超过 $MAX_CREATION_CONTENT_CHARS 字")
    }
    if (id != null) {
        val existing = settings.quickMessages.firstOrNull { it.id == id }
            ?: return CreationEdit(settings, error = "找不到这条快捷消息，可能已经被删除了")
        val updated = existing.copy(title = cleanTitle, content = cleanContent)
        return CreationEdit(
            settings = settings.copy(
                quickMessages = settings.quickMessages.map { if (it.id == id) updated else it }
            ),
            item = updated,
        )
    }
    val item = QuickMessage(id = Uuid.random(), title = cleanTitle, content = cleanContent)
    return CreationEdit(
        settings = settings.copy(quickMessages = settings.quickMessages + item),
        item = item,
        created = true,
    )
}

internal fun appendCreationQuickMessage(
    settings: Settings,
    id: Uuid,
    addition: String,
): CreationEdit<QuickMessage> {
    val extra = addition.trim()
    if (extra.isEmpty()) return CreationEdit(settings, error = "追加的正文不能为空")
    val existing = settings.quickMessages.firstOrNull { it.id == id }
        ?: return CreationEdit(settings, error = "找不到这条快捷消息，可能已经被删除了")
    val merged = appendContent(existing.content, extra)
    if (merged.length > MAX_CREATION_CONTENT_CHARS) {
        return CreationEdit(settings, error = "追加后正文超过 $MAX_CREATION_CONTENT_CHARS 字")
    }
    val updated = existing.copy(content = merged)
    return CreationEdit(
        settings = settings.copy(
            quickMessages = settings.quickMessages.map { if (it.id == id) updated else it }
        ),
        item = updated,
    )
}

internal fun appendCreationModeInjection(
    settings: Settings,
    id: Uuid,
    addition: String,
): CreationEdit<PromptInjection.ModeInjection> {
    val extra = addition.trim()
    if (extra.isEmpty()) return CreationEdit(settings, error = "追加的正文不能为空")
    val existing = settings.modeInjections.firstOrNull { it.id == id }
        ?: return CreationEdit(settings, error = "找不到这条模式注入，可能已经被删除了")
    val merged = appendContent(existing.content, extra)
    if (merged.length > MAX_CREATION_CONTENT_CHARS) {
        return CreationEdit(settings, error = "追加后正文超过 $MAX_CREATION_CONTENT_CHARS 字")
    }
    // 只改正文：名称、位置、优先级、角色等原样保留
    val updated = existing.copy(content = merged)
    return CreationEdit(
        settings = settings.copy(
            modeInjections = settings.modeInjections.map { if (it.id == id) updated else it }
        ),
        item = updated,
    )
}

/** 追加正文时只在已有内容后面补分隔，不改动原有文字 */
private fun appendContent(current: String, addition: String): String = when {
    current.isBlank() -> addition
    current.endsWith("\n\n") -> current + addition
    current.endsWith("\n") -> current + "\n" + addition
    else -> current + "\n\n" + addition
}

internal fun deleteCreationQuickMessage(
    settings: Settings,
    id: Uuid,
): CreationEdit<QuickMessage> {
    val existing = settings.quickMessages.firstOrNull { it.id == id }
        ?: return CreationEdit(settings, error = "找不到这条快捷消息，可能已经被删除了")
    return CreationEdit(
        settings = settings.copy(
            quickMessages = settings.quickMessages - existing,
            assistants = settings.assistants.map { assistant ->
                if (id in assistant.quickMessageIds) {
                    assistant.copy(quickMessageIds = assistant.quickMessageIds - id)
                } else {
                    assistant
                }
            },
        ),
        item = existing,
    )
}

internal fun upsertCreationModeInjection(
    settings: Settings,
    id: Uuid?,
    name: String,
    content: String,
): CreationEdit<PromptInjection.ModeInjection> {
    val cleanName = name.trim()
    val cleanContent = content.trim()
    if (cleanName.isEmpty()) return CreationEdit(settings, error = "名称不能为空")
    if (cleanName.length > MAX_CREATION_NAME_CHARS) {
        return CreationEdit(settings, error = "名称不能超过 $MAX_CREATION_NAME_CHARS 字")
    }
    if (cleanContent.isEmpty()) return CreationEdit(settings, error = "正文不能为空")
    if (cleanContent.length > MAX_CREATION_CONTENT_CHARS) {
        return CreationEdit(settings, error = "正文不能超过 $MAX_CREATION_CONTENT_CHARS 字")
    }
    if (id != null) {
        val existing = settings.modeInjections.firstOrNull { it.id == id }
            ?: return CreationEdit(settings, error = "找不到这条模式注入，可能已经被删除了")
        // 只改名称和正文：位置、优先级、角色等规则是用户手调的，不能被改回默认
        val updated = existing.copy(name = cleanName, content = cleanContent)
        return CreationEdit(
            settings = settings.copy(
                modeInjections = settings.modeInjections.map { if (it.id == id) updated else it }
            ),
            item = updated,
        )
    }
    val item = newCreationModeInjection(id = Uuid.random(), name = cleanName, content = cleanContent)
    return CreationEdit(
        settings = settings.copy(modeInjections = settings.modeInjections + item),
        item = item,
        created = true,
    )
}

internal fun deleteCreationModeInjection(
    settings: Settings,
    id: Uuid,
): CreationEdit<PromptInjection.ModeInjection> {
    val existing = settings.modeInjections.firstOrNull { it.id == id }
        ?: return CreationEdit(settings, error = "找不到这条模式注入，可能已经被删除了")
    return CreationEdit(
        settings = settings.copy(
            modeInjections = settings.modeInjections - existing,
            assistants = settings.assistants.map { assistant ->
                if (id in assistant.modeInjectionIds) {
                    assistant.copy(modeInjectionIds = assistant.modeInjectionIds - id)
                } else {
                    assistant
                }
            },
        ),
        item = existing,
    )
}

internal fun resolveCreationLorebook(settings: Settings, ref: String): Lorebook? {
    val key = ref.trim()
    if (key.isEmpty()) return null
    settings.lorebooks.firstOrNull { it.id.toString() == key }?.let { return it }
    return settings.lorebooks.filter { it.name.trim() == key }.singleOrNull()
}

internal fun resolveCreationLorebookEntry(
    book: Lorebook,
    ref: String,
): PromptInjection.RegexInjection? {
    val key = ref.trim()
    if (key.isEmpty()) return null
    book.entries.firstOrNull { it.id.toString() == key }?.let { return it }
    return book.entries.filter { it.name.trim() == key }.singleOrNull()
}

internal fun upsertCreationLorebook(
    settings: Settings,
    id: Uuid?,
    name: String,
    description: String?,
): CreationEdit<Lorebook> {
    val cleanName = name.trim()
    if (cleanName.isEmpty()) return CreationEdit(settings, error = "书名不能为空")
    if (cleanName.length > MAX_CREATION_NAME_CHARS) {
        return CreationEdit(settings, error = "书名不能超过 $MAX_CREATION_NAME_CHARS 字")
    }
    val cleanDescription = description?.trim()
    if (cleanDescription != null && cleanDescription.length > MAX_CREATION_DESCRIPTION_CHARS) {
        return CreationEdit(settings, error = "简介不能超过 $MAX_CREATION_DESCRIPTION_CHARS 字")
    }
    if (id != null) {
        val existing = settings.lorebooks.firstOrNull { it.id == id }
            ?: return CreationEdit(settings, error = "找不到这本世界书，可能已经被删除了")
        if (settings.lorebooks.any { it.id != id && it.name.trim() == cleanName }) {
            return CreationEdit(settings, error = "已经有同名的世界书了，请换一个名字")
        }
        val updated = existing.copy(
            name = cleanName,
            description = cleanDescription ?: existing.description,
        )
        return CreationEdit(
            settings = settings.copy(
                lorebooks = settings.lorebooks.map { if (it.id == id) updated else it }
            ),
            item = updated,
        )
    }
    if (settings.lorebooks.any { it.name.trim() == cleanName }) {
        return CreationEdit(settings, error = "已经有同名的世界书了，可以直接往里加条目，或换一个名字")
    }
    val item = Lorebook(
        id = Uuid.random(),
        name = cleanName,
        description = cleanDescription.orEmpty(),
        enabled = true,
    )
    return CreationEdit(
        settings = settings.copy(lorebooks = settings.lorebooks + item),
        item = item,
        created = true,
    )
}

internal fun upsertCreationLorebookEntry(
    settings: Settings,
    bookRef: String,
    entryRef: String?,
    name: String,
    keywords: List<String>,
    content: String,
): CreationEdit<PromptInjection.RegexInjection> {
    val book = resolveCreationLorebook(settings, bookRef)
        ?: return CreationEdit(settings, error = "找不到这本世界书（重名时请用编号，可先用 list_creation_library 查看）")
    val cleanName = name.trim()
    if (cleanName.isEmpty()) return CreationEdit(settings, error = "条目标题不能为空")
    if (cleanName.length > MAX_CREATION_NAME_CHARS) {
        return CreationEdit(settings, error = "条目标题不能超过 $MAX_CREATION_NAME_CHARS 字")
    }
    val cleanContent = content.trim()
    if (cleanContent.isEmpty()) return CreationEdit(settings, error = "条目正文不能为空")
    if (cleanContent.length > MAX_CREATION_CONTENT_CHARS) {
        return CreationEdit(settings, error = "条目正文不能超过 $MAX_CREATION_CONTENT_CHARS 字")
    }
    val cleanKeywords = keywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (cleanKeywords.isEmpty()) return CreationEdit(settings, error = "关键词至少填一个")
    if (cleanKeywords.size > MAX_CREATION_KEYWORDS) {
        return CreationEdit(settings, error = "关键词最多 $MAX_CREATION_KEYWORDS 个")
    }
    if (cleanKeywords.any { it.length > MAX_CREATION_KEYWORD_CHARS }) {
        return CreationEdit(settings, error = "单个关键词不能超过 $MAX_CREATION_KEYWORD_CHARS 字")
    }
    if (entryRef != null) {
        val existing = resolveCreationLorebookEntry(book, entryRef)
            ?: return CreationEdit(settings, error = "找不到这本世界书里的条目（重名时请用编号）")
        if (book.entries.any { it.id != existing.id && it.name.trim() == cleanName }) {
            return CreationEdit(settings, error = "这本世界书里已有同名条目，请换一个标题或修改那一条")
        }
        // 只改标题、关键词、正文：触发方式、位置等规则保持用户手调的值
        val updated = existing.copy(
            name = cleanName,
            keywords = cleanKeywords,
            content = cleanContent,
        )
        val updatedBook = book.copy(
            entries = book.entries.map { if (it.id == existing.id) updated else it }
        )
        return CreationEdit(
            settings = settings.copy(
                lorebooks = settings.lorebooks.map { if (it.id == book.id) updatedBook else it }
            ),
            item = updated,
        )
    }
    if (book.entries.any { it.name.trim() == cleanName }) {
        return CreationEdit(settings, error = "这本世界书里已有同名条目；要修改它请传 entry（编号或名称）")
    }
    val entry = newCreationLorebookEntry(
        id = Uuid.random(),
        name = cleanName,
        keywords = cleanKeywords,
        content = cleanContent,
    )
    val updatedBook = book.copy(entries = book.entries + entry)
    return CreationEdit(
        settings = settings.copy(
            lorebooks = settings.lorebooks.map { if (it.id == book.id) updatedBook else it }
        ),
        item = entry,
        created = true,
    )
}

internal fun deleteCreationLorebookEntry(
    settings: Settings,
    bookRef: String,
    entryRef: String,
): CreationEdit<PromptInjection.RegexInjection> {
    val book = resolveCreationLorebook(settings, bookRef)
        ?: return CreationEdit(settings, error = "找不到这本世界书（重名时请用编号）")
    val entry = resolveCreationLorebookEntry(book, entryRef)
        ?: return CreationEdit(settings, error = "找不到这本世界书里的条目（重名时请用编号）")
    val updatedBook = book.copy(entries = book.entries - entry)
    return CreationEdit(
        settings = settings.copy(
            lorebooks = settings.lorebooks.map { if (it.id == book.id) updatedBook else it }
        ),
        item = entry,
    )
}

internal fun deleteCreationLorebook(
    settings: Settings,
    bookRef: String,
): CreationEdit<Lorebook> {
    val book = resolveCreationLorebook(settings, bookRef)
        ?: return CreationEdit(settings, error = "找不到这本世界书（重名时请用编号）")
    return CreationEdit(
        settings = settings.copy(
            lorebooks = settings.lorebooks - book,
            assistants = settings.assistants.map { assistant ->
                if (book.id in assistant.lorebookIds) {
                    assistant.copy(lorebookIds = assistant.lorebookIds - book.id)
                } else {
                    assistant
                }
            },
        ),
        item = book,
    )
}

/**
 * 创造模式的全部工具。只在助手打开「创造模式」时由 [LocalTools.getTools] 加入，
 * 关掉就整套消失：没有工具定义、没有下面的说明，模型不知道也不占 token。
 */
fun buildCreationTools(settingsStore: SettingsStore): List<Tool> = listOf(
    listCreationLibraryTool(settingsStore),
    readCreationItemTool(settingsStore),
    saveQuickMessageTool(settingsStore),
    appendQuickMessageTool(settingsStore),
    deleteQuickMessageTool(settingsStore),
    saveModeInjectionTool(settingsStore),
    appendModeInjectionTool(settingsStore),
    deleteModeInjectionTool(settingsStore),
    readLorebookTool(settingsStore),
    saveLorebookTool(settingsStore),
    saveLorebookEntryTool(settingsStore),
    deleteLorebookItemTool(settingsStore),
)

private const val CREATION_SYSTEM_PROMPT = """
<creation_mode>
你还可以帮用户整理创作素材：快捷消息、世界书、模式注入。它们都放在公共素材库里。

- 只有用户明确让你写、改或删时才动这些工具；平时不要主动保存，也不要改用户没提到的东西。
- 新建的内容只进公共素材库，不会挂到任何助手，也还没有对任何角色生效。写完要告诉用户：已保存，需要到对应角色助手的扩展里手动开启。
- 你只负责标题、名称、关键词和正文。注入位置、优先级、触发方式等规则由系统用保守默认值处理，不要自己选，也不要改。用户问起可以告诉他去提示词管理里调整。
- 改已有内容前先看清楚当前内容：快捷消息和模式注入先用 list_creation_library 看到标题和编号（列表里不含正文），需要看正文或整体重写时用 read_creation_item 只读那一条；世界书条目的正文用 read_lorebook。
- 只是往已有快捷消息或模式注入里增加一段文字时，用 append_quick_message / append_mode_injection 直接追加，不要先读全文再整篇重写。
- 已经被某个角色启用的条目，修改、追加或删除会弹确认；用户没同意就不要重试或换路径硬改。
</creation_mode>
""".trimIndent()

private fun listCreationLibraryTool(settingsStore: SettingsStore): Tool = Tool(
    name = "list_creation_library",
    description = """
        List items in the shared creation library for locating one by title. kind=quick_messages returns
        id and title only; kind=mode_injections returns id and name only (content is omitted to save
        context: use read_creation_item for one item's content); kind=lorebooks returns books with entry
        ids, titles and keywords (entry content is omitted, use read_lorebook for it).
    """.trimIndent().replace("\n", " "),
    systemPrompt = { _, _ -> CREATION_SYSTEM_PROMPT },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("kind", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("quick_messages")
                        add("mode_injections")
                        add("lorebooks")
                    })
                    put("description", "Which part of the shared library to list.")
                })
            },
            required = listOf("kind"),
        )
    },
    execute = { args ->
        val kind = args.jsonObject.reqString("kind")
        val settings = settingsStore.settingsFlow.value
        val items = buildJsonArray {
            when (kind) {
                "quick_messages" -> settings.quickMessages.forEach { item ->
                    add(buildJsonObject {
                        put("id", item.id.toString())
                        put("title", item.title)
                    })
                }

                "mode_injections" -> settings.modeInjections.forEach { item ->
                    add(buildJsonObject {
                        put("id", item.id.toString())
                        put("name", item.name)
                    })
                }

                "lorebooks" -> settings.lorebooks.forEach { book ->
                    add(buildJsonObject {
                        put("id", book.id.toString())
                        put("name", book.name)
                        put("description", book.description)
                        put("entries", buildJsonArray {
                            book.entries.forEach { entry ->
                                add(buildJsonObject {
                                    put("id", entry.id.toString())
                                    put("name", entry.name)
                                    put("keywords", buildJsonArray { entry.keywords.forEach { add(it) } })
                                })
                            }
                        })
                    })
                }

                else -> error("kind 只能是 quick_messages、mode_injections 或 lorebooks")
            }
        }
        toolJson(buildJsonObject {
            put("kind", kind)
            put("items", items)
        }.toString())
    },
)

private fun readCreationItemTool(settingsStore: SettingsStore): Tool = Tool(
    name = "read_creation_item",
    description = """
        Read one quick message or mode injection by id, including its full content. Use this after
        list_creation_library when you need the current text to rewrite an item. For lorebooks use read_lorebook.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("kind", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("quick_messages")
                        add("mode_injections")
                    })
                    put("description", "Which kind of item to read.")
                })
                put("id", requiredString("Id returned by list_creation_library."))
            },
            required = listOf("kind", "id"),
        )
    },
    execute = { args ->
        val kind = args.jsonObject.reqString("kind")
        val id = args.jsonObject.optId("id") ?: return@Tool jsonError("缺少 id")
        val settings = settingsStore.settingsFlow.value
        when (kind) {
            "quick_messages" -> {
                val item = settings.quickMessages.firstOrNull { it.id == id }
                    ?: return@Tool jsonError("找不到这条快捷消息，可能已经被删除了")
                toolJson(buildJsonObject {
                    put("kind", kind)
                    put("id", item.id.toString())
                    put("title", item.title)
                    put("content", item.content)
                }.toString())
            }

            "mode_injections" -> {
                val item = settings.modeInjections.firstOrNull { it.id == id }
                    ?: return@Tool jsonError("找不到这条模式注入，可能已经被删除了")
                toolJson(buildJsonObject {
                    put("kind", kind)
                    put("id", item.id.toString())
                    put("name", item.name)
                    put("content", item.content)
                }.toString())
            }

            else -> jsonError("kind 只能是 quick_messages 或 mode_injections")
        }
    },
)

private fun saveQuickMessageTool(settingsStore: SettingsStore): Tool = Tool(
    name = "save_quick_message",
    description = """
        Create or update a quick message in the shared library. Omit id to create a new one;
        pass id to update the title and content of an existing one. Only title and content are editable.
        To add text to an existing item without rewriting its current content, use append_quick_message instead.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", optionalString("Id of the quick message to update; omit to create a new one."))
                put("title", requiredString("Short title shown in the quick message list."))
                put("content", requiredString("Text that will be sent when the user taps it."))
            },
            required = listOf("title", "content"),
        )
    },
    needsApproval = { args ->
        runCatching {
            val id = args.jsonObject.optString("id")?.let { Uuid.parse(it) } ?: return@runCatching false
            settingsStore.settingsFlow.value.assistants.any { id in it.quickMessageIds }
        }.getOrDefault(false)
    },
    execute = { args ->
        val id = args.jsonObject.optId("id")
        val title = args.jsonObject.reqString("title")
        val content = args.jsonObject.reqString("content")
        var edit: CreationEdit<QuickMessage>? = null
        settingsStore.update { current ->
            upsertCreationQuickMessage(current, id, title, content).also { edit = it }.settings
        }
        val result = requireNotNull(edit)
        result.error?.let { return@Tool jsonError(it) }
        val item = requireNotNull(result.item)
        toolJson(buildJsonObject {
            put("ok", true)
            put("id", item.id.toString())
            put("title", item.title)
            put("created", result.created)
            put("message", if (result.created) CREATED_NOTE else UPDATED_NOTE)
        }.toString())
    },
)

private fun appendQuickMessageTool(settingsStore: SettingsStore): Tool = Tool(
    name = "append_quick_message",
    description = """
        Append a new paragraph to the end of an existing quick message without reading or rewriting
        its current content. Pass the id from list_creation_library and the text to add.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", requiredString("Id of the quick message to append to."))
                put("content", requiredString("Text to append to the end of the quick message."))
            },
            required = listOf("id", "content"),
        )
    },
    needsApproval = { args ->
        runCatching {
            val id = args.jsonObject.optString("id")?.let { Uuid.parse(it) } ?: return@runCatching false
            settingsStore.settingsFlow.value.assistants.any { id in it.quickMessageIds }
        }.getOrDefault(false)
    },
    execute = { args ->
        val id = args.jsonObject.optId("id") ?: return@Tool jsonError("缺少 id")
        val content = args.jsonObject.reqString("content")
        var edit: CreationEdit<QuickMessage>? = null
        settingsStore.update { current ->
            appendCreationQuickMessage(current, id, content).also { edit = it }.settings
        }
        val result = requireNotNull(edit)
        result.error?.let { return@Tool jsonError(it) }
        val item = requireNotNull(result.item)
        toolJson(buildJsonObject {
            put("ok", true)
            put("id", item.id.toString())
            put("title", item.title)
            put("message", "已追加到快捷消息「${item.title}」。")
        }.toString())
    },
)

private fun deleteQuickMessageTool(settingsStore: SettingsStore): Tool = Tool(
    name = "delete_quick_message",
    description = "Delete a quick message from the shared library by id. Requires user confirmation.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", requiredString("Id of the quick message to delete."))
            },
            required = listOf("id"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val id = args.jsonObject.optId("id") ?: return@Tool jsonError("缺少或无效的 id")
        var edit: CreationEdit<QuickMessage>? = null
        settingsStore.update { current ->
            deleteCreationQuickMessage(current, id).also { edit = it }.settings
        }
        val result = requireNotNull(edit)
        result.error?.let { return@Tool jsonError(it) }
        val item = requireNotNull(result.item)
        toolJson(buildJsonObject {
            put("ok", true)
            put("deleted_id", item.id.toString())
            put("message", "已删除快捷消息「${item.title}」。")
        }.toString())
    },
)

private fun saveModeInjectionTool(settingsStore: SettingsStore): Tool = Tool(
    name = "save_mode_injection",
    description = """
        Create or update a mode injection in the shared library. Omit id to create a new one;
        pass id to update the name and content of an existing one. Only name and content are editable;
        injection position, priority and role stay at their defaults when created and are preserved when updated.
        To add text to an existing item without rewriting its current content, use append_mode_injection instead.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", optionalString("Id of the mode injection to update; omit to create a new one."))
                put("name", requiredString("Display name of the mode injection."))
                put("content", requiredString("Text to inject into the conversation."))
            },
            required = listOf("name", "content"),
        )
    },
    needsApproval = { args ->
        runCatching {
            val id = args.jsonObject.optString("id")?.let { Uuid.parse(it) } ?: return@runCatching false
            settingsStore.settingsFlow.value.assistants.any { id in it.modeInjectionIds }
        }.getOrDefault(false)
    },
    execute = { args ->
        val id = args.jsonObject.optId("id")
        val name = args.jsonObject.reqString("name")
        val content = args.jsonObject.reqString("content")
        var edit: CreationEdit<PromptInjection.ModeInjection>? = null
        settingsStore.update { current ->
            upsertCreationModeInjection(current, id, name, content).also { edit = it }.settings
        }
        val result = requireNotNull(edit)
        result.error?.let { return@Tool jsonError(it) }
        val item = requireNotNull(result.item)
        toolJson(buildJsonObject {
            put("ok", true)
            put("id", item.id.toString())
            put("name", item.name)
            put("created", result.created)
            put("message", if (result.created) CREATED_NOTE else UPDATED_NOTE)
        }.toString())
    },
)

private fun appendModeInjectionTool(settingsStore: SettingsStore): Tool = Tool(
    name = "append_mode_injection",
    description = """
        Append a new paragraph to the end of an existing mode injection without reading or rewriting
        its current content. Pass the id from list_creation_library and the text to add. Name, position,
        priority and role are left untouched.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", requiredString("Id of the mode injection to append to."))
                put("content", requiredString("Text to append to the end of the mode injection."))
            },
            required = listOf("id", "content"),
        )
    },
    needsApproval = { args ->
        runCatching {
            val id = args.jsonObject.optString("id")?.let { Uuid.parse(it) } ?: return@runCatching false
            settingsStore.settingsFlow.value.assistants.any { id in it.modeInjectionIds }
        }.getOrDefault(false)
    },
    execute = { args ->
        val id = args.jsonObject.optId("id") ?: return@Tool jsonError("缺少 id")
        val content = args.jsonObject.reqString("content")
        var edit: CreationEdit<PromptInjection.ModeInjection>? = null
        settingsStore.update { current ->
            appendCreationModeInjection(current, id, content).also { edit = it }.settings
        }
        val result = requireNotNull(edit)
        result.error?.let { return@Tool jsonError(it) }
        val item = requireNotNull(result.item)
        toolJson(buildJsonObject {
            put("ok", true)
            put("id", item.id.toString())
            put("name", item.name)
            put("message", "已追加到模式注入「${item.name}」。")
        }.toString())
    },
)

private fun deleteModeInjectionTool(settingsStore: SettingsStore): Tool = Tool(
    name = "delete_mode_injection",
    description = "Delete a mode injection from the shared library by id. Requires user confirmation.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", requiredString("Id of the mode injection to delete."))
            },
            required = listOf("id"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val id = args.jsonObject.optId("id") ?: return@Tool jsonError("缺少或无效的 id")
        var edit: CreationEdit<PromptInjection.ModeInjection>? = null
        settingsStore.update { current ->
            deleteCreationModeInjection(current, id).also { edit = it }.settings
        }
        val result = requireNotNull(edit)
        result.error?.let { return@Tool jsonError(it) }
        val item = requireNotNull(result.item)
        toolJson(buildJsonObject {
            put("ok", true)
            put("deleted_id", item.id.toString())
            put("message", "已删除模式注入「${item.name}」。")
        }.toString())
    },
)

private fun readLorebookTool(settingsStore: SettingsStore): Tool = Tool(
    name = "read_lorebook",
    description = """
        Read a lorebook from the shared library. Pass only book to get the book with all entries
        including their keywords and full content. Pass entry (id or exact entry title) to read just
        that entry. The book can be referenced by id or exact name; use id when names repeat.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("book", requiredString("Lorebook id or exact name."))
                put("entry", optionalString("Optional entry id or exact entry title within the book."))
            },
            required = listOf("book"),
        )
    },
    execute = { args ->
        val bookRef = args.jsonObject.reqString("book")
        val entryRef = args.jsonObject.optString("entry")
        val settings = settingsStore.settingsFlow.value
        val book = resolveCreationLorebook(settings, bookRef)
            ?: return@Tool jsonError("找不到这本世界书（重名时请用编号）")
        if (entryRef != null) {
            val entry = resolveCreationLorebookEntry(book, entryRef)
                ?: return@Tool jsonError("找不到这本世界书里的条目（重名时请用编号）")
            return@Tool toolJson(buildJsonObject {
                put("book_id", book.id.toString())
                put("id", entry.id.toString())
                put("name", entry.name)
                put("keywords", buildJsonArray { entry.keywords.forEach { add(it) } })
                put("content", entry.content)
            }.toString())
        }
        toolJson(buildJsonObject {
            put("id", book.id.toString())
            put("name", book.name)
            put("description", book.description)
            put("entries", buildJsonArray {
                book.entries.forEach { entry ->
                    add(buildJsonObject {
                        put("id", entry.id.toString())
                        put("name", entry.name)
                        put("keywords", buildJsonArray { entry.keywords.forEach { add(it) } })
                        put("content", entry.content)
                    })
                }
            })
        }.toString())
    },
)

private fun saveLorebookTool(settingsStore: SettingsStore): Tool = Tool(
    name = "save_lorebook",
    description = """
        Create or update a lorebook in the shared library. Omit id to create a new book with name and
        optional description; pass id to rename or change the description of an existing book.
        Entries are managed with save_lorebook_entry. The book is not enabled for any assistant.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", optionalString("Id of the lorebook to update; omit to create a new one."))
                put("name", requiredString("Book title."))
                put("description", optionalString("Optional one-line description of what this book covers."))
            },
            required = listOf("name"),
        )
    },
    execute = { args ->
        val id = args.jsonObject.optId("id")
        val name = args.jsonObject.reqString("name")
        val description = args.jsonObject.optString("description")
        var edit: CreationEdit<Lorebook>? = null
        settingsStore.update { current ->
            upsertCreationLorebook(current, id, name, description).also { edit = it }.settings
        }
        val result = requireNotNull(edit)
        result.error?.let { return@Tool jsonError(it) }
        val item = requireNotNull(result.item)
        toolJson(buildJsonObject {
            put("ok", true)
            put("id", item.id.toString())
            put("name", item.name)
            put("description", item.description)
            put("created", result.created)
            put("message", if (result.created) CREATED_NOTE else UPDATED_NOTE)
        }.toString())
    },
)

private fun saveLorebookEntryTool(settingsStore: SettingsStore): Tool = Tool(
    name = "save_lorebook_entry",
    description = """
        Create or update an entry in a lorebook. Pass book (id or exact name). Omit entry to add a new
        entry; pass entry (id or exact title) to update an existing entry's title, keywords and content.
        New entries use conservative defaults: plain keyword matching, not always active, case-insensitive,
        scanning the last 2 messages, priority 100, injected at depth 2 as the user; regex and always-active
        stay off. Only title, keywords and content are editable; trigger rules of existing entries are preserved.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("book", requiredString("Lorebook id or exact name."))
                put("entry", optionalString("Entry id or exact title to update; omit to add a new entry."))
                put("name", requiredString("Entry title."))
                put("keywords", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Keywords that trigger this entry; at least one, up to 30.")
                })
                put("content", requiredString("Text injected when the entry triggers."))
            },
            required = listOf("book", "name", "keywords", "content"),
        )
    },
    needsApproval = { args ->
        runCatching {
            val ref = args.jsonObject.optString("book") ?: return@runCatching false
            val settings = settingsStore.settingsFlow.value
            val book = resolveCreationLorebook(settings, ref) ?: return@runCatching false
            settings.assistants.any { book.id in it.lorebookIds }
        }.getOrDefault(false)
    },
    execute = { args ->
        val bookRef = args.jsonObject.reqString("book")
        val entryRef = args.jsonObject.optString("entry")
        val name = args.jsonObject.reqString("name")
        val keywords = args.jsonObject.stringList("keywords")
        val content = args.jsonObject.reqString("content")
        var edit: CreationEdit<PromptInjection.RegexInjection>? = null
        settingsStore.update { current ->
            upsertCreationLorebookEntry(current, bookRef, entryRef, name, keywords, content)
                .also { edit = it }.settings
        }
        val result = requireNotNull(edit)
        result.error?.let { return@Tool jsonError(it) }
        val item = requireNotNull(result.item)
        toolJson(buildJsonObject {
            put("ok", true)
            put("id", item.id.toString())
            put("name", item.name)
            put("keywords", buildJsonArray { item.keywords.forEach { add(it) } })
            put("created", result.created)
            put("message", if (result.created) CREATED_NOTE else UPDATED_NOTE)
        }.toString())
    },
)

private fun deleteLorebookItemTool(settingsStore: SettingsStore): Tool = Tool(
    name = "delete_lorebook_item",
    description = """
        Delete an entry from a lorebook, or delete a whole lorebook when entry is omitted.
        Pass book and entry as id or exact names. Requires user confirmation.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("book", requiredString("Lorebook id or exact name."))
                put("entry", optionalString("Entry id or exact title to delete; omit to delete the whole book."))
            },
            required = listOf("book"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val bookRef = args.jsonObject.reqString("book")
        val entryRef = args.jsonObject.optString("entry")
        if (entryRef != null) {
            var edit: CreationEdit<PromptInjection.RegexInjection>? = null
            settingsStore.update { current ->
                deleteCreationLorebookEntry(current, bookRef, entryRef).also { edit = it }.settings
            }
            val result = requireNotNull(edit)
            result.error?.let { return@Tool jsonError(it) }
            val item = requireNotNull(result.item)
            toolJson(buildJsonObject {
                put("ok", true)
                put("deleted_id", item.id.toString())
                put("message", "已删除世界书条目「${item.name}」。")
            }.toString())
        } else {
            var edit: CreationEdit<Lorebook>? = null
            settingsStore.update { current ->
                deleteCreationLorebook(current, bookRef).also { edit = it }.settings
            }
            val result = requireNotNull(edit)
            result.error?.let { return@Tool jsonError(it) }
            val item = requireNotNull(result.item)
            toolJson(buildJsonObject {
                put("ok", true)
                put("deleted_id", item.id.toString())
                put("message", "已删除世界书「${item.name}」。")
            }.toString())
        }
    },
)

private fun JsonObject.reqString(key: String): String =
    optString(key) ?: error("缺少参数 $key")

private fun JsonObject.optString(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonObject.optId(key: String): Uuid? {
    val raw = optString(key) ?: return null
    return runCatching { Uuid.parse(raw) }.getOrNull() ?: error("$key 不是有效的编号：$raw")
}

/** 关键词支持数组，也接受用逗号/顿号/换行分隔的字符串，免得模型格式写偏就整组丢空 */
private fun JsonObject.stringList(key: String): List<String> {
    val element: JsonElement = this[key] ?: return emptyList()
    return when (element) {
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> element.contentOrNull?.split(',', '，', '、', '\n', '\r') ?: emptyList()
        else -> emptyList()
    }.map { it.trim() }.filter { it.isNotEmpty() }
}

private fun requiredString(description: String) = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun optionalString(description: String) = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun toolJson(json: String): List<UIMessagePart> = listOf(UIMessagePart.Text(json))

private fun jsonError(message: String): List<UIMessagePart> = toolJson(
    buildJsonObject {
        put("ok", false)
        put("error", message)
    }.toString()
)
