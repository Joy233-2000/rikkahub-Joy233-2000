package me.rerere.rikkahub.ui.pages.assistant.detail

import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.MemoryConsolidationStatus
import me.rerere.rikkahub.data.ai.MemorySnapshot
import me.rerere.rikkahub.data.ai.MemorySnapshotStore
import me.rerere.rikkahub.data.ai.OnnxEmbedder
import me.rerere.rikkahub.data.ai.RecallVectorStore
import me.rerere.rikkahub.data.ai.StoryPassage
import me.rerere.rikkahub.data.ai.StoryVectorStore
import me.rerere.rikkahub.data.ai.allStoryPassages
import me.rerere.rikkahub.data.ai.ensureRoleplayUserFiles
import me.rerere.rikkahub.data.ai.tools.STORY_MEMORY_SEARCH_LIMIT
import me.rerere.rikkahub.data.ai.tools.rankStoryPassages
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.withSharedMemoryPolicy
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import kotlin.uuid.Uuid

private const val TAG = "AssistantDetailVM"

class AssistantDetailVM(
    private val id: String,
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val memorySnapshotStore: MemorySnapshotStore,
    private val onnxEmbedder: OnnxEmbedder,
    private val recallVectorStore: RecallVectorStore,
    private val storyVectorStore: StoryVectorStore,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
) : ViewModel() {
    private val assistantId = Uuid.parse(id)

    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _skills.value = skillManager.listSkills()
        }
    }

    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    val mcpServerConfigs = settingsStore
        .settingsFlow.map { settings ->
            settings.mcpServers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val assistant: StateFlow<Assistant> = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistants.find { it.id == assistantId } ?: Assistant()
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = Assistant()
        )

    val memories = assistant
        .flatMapLatest { currentAssistant ->
            memoryRepository.getFilesFlow(memoryIdOf(currentAssistant))
        }
        .stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val memoryConsolidation: StateFlow<MemoryConsolidationStatus> = assistant
        .flatMapLatest { currentAssistant ->
            memoryConsolidationScheduler.statusOf(memoryIdOf(currentAssistant))
        }
        .stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = MemoryConsolidationStatus()
        )

    init {
        // 做梦结束、换助手都重新读一次：撤销入口只在该出现的时候出现。
        // 读的是私有目录里的一个小文件，代价可以忽略
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                assistant.map { memoryIdOf(it) to it.roleplayMode }.distinctUntilChanged(),
                memoryConsolidation,
            ) { target, _ -> target }.collect { (id, roleplay) ->
                // 剧情模式不提供撤销：写梗概没有「回到做梦前」这种明确语义
                _memorySnapshot.value = if (roleplay) null else memorySnapshotStore.load(id)
            }
        }
    }

    init {
        // 剧情模式的 profile / preferences 是玩家手写的长期设定，后台和主对话模型都不再编辑：
        // 打开助手页面（含刚打开剧情模式）时保证两个文件存在，缺的补成空白，已有的内容不动
        viewModelScope.launch(Dispatchers.IO) {
            assistant
                .map { it.roleplayMode to memoryIdOf(it) }
                .distinctUntilChanged()
                .collect { (roleplay, memoryId) ->
                    if (roleplay) ensureRoleplayUserFiles(memoryRepository, memoryId)
                }
        }
    }

    /** /recall.md 向量检索的嵌入器状态：开关打开时 UI 据此显示下载进度/就绪/失败 */
    val embedderState: StateFlow<OnnxEmbedder.State> = onnxEmbedder.state

    /** 立即做梦前留下的那份快照；为 null 时记忆页不显示撤销入口 */
    private val _memorySnapshot = MutableStateFlow<MemorySnapshot?>(null)
    val memorySnapshot: StateFlow<MemorySnapshot?> = _memorySnapshot.asStateFlow()

    /** 撤销失败的说明。成功或重新点一次时清空 */
    private val _rollbackFailed = MutableStateFlow(false)
    val rollbackFailed: StateFlow<Boolean> = _rollbackFailed.asStateFlow()

    val providers = settingsStore
        .settingsFlow
        .map { settings ->
            settings.providers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val tags = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistantTags
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val workspaces: StateFlow<List<WorkspaceEntity>> = workspaceRepository
        .listFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList(),
        )

    fun updateTags(tagIds: List<Uuid>, tags: List<Tag>) {
        viewModelScope.launch {
            settingsStore.update { it.copy(assistantTags = tags) }
            update(
                assistant.value.copy(
                    tags = tagIds.toList()
                )
            )
            Log.d(TAG, "updateTags: ${tagIds.joinToString(",")}")
            cleanupUnusedTags()
        }
    }

    fun cleanupUnusedTags() {
        viewModelScope.launch {
            settingsStore.update { settings ->
                val validTagIds = settings.assistantTags.map { it.id }.toSet()

                // 清理 assistant 中的无效 tag id
                val cleanedAssistants = settings.assistants.map { assistant ->
                    val validTags = assistant.tags.filter { tagId ->
                        validTagIds.contains(tagId)
                    }
                    if (validTags.size != assistant.tags.size) {
                        assistant.copy(tags = validTags)
                    } else {
                        assistant
                    }
                }

                // 获取清理后的 assistant 中使用的 tag id
                val usedTagIds = cleanedAssistants.flatMap { it.tags }.toSet()

                // 清理未使用的 tags
                val cleanedTags = settings.assistantTags.filter { tag ->
                    usedTagIds.contains(tag.id)
                }

                // 检查是否需要更新
                val needUpdateAssistants = cleanedAssistants != settings.assistants
                val needUpdateTags = cleanedTags.size != settings.assistantTags.size

                if (needUpdateAssistants || needUpdateTags) {
                    settings.copy(
                        assistants = cleanedAssistants,
                        assistantTags = cleanedTags
                    )
                } else {
                    settings
                }
            }
        }
    }

    fun update(assistant: Assistant) {
        viewModelScope.launch {
            var replaced: Assistant? = null
            settingsStore.update { settings ->
                replaced = settings.assistants.firstOrNull { it.id == assistant.id }
                // 全局记忆下，整理开关是整库共用的：改一个，库里其他助手跟着改
                settings.withSharedMemoryPolicy(assistant)
            }
            replaced?.let { old ->
                checkAvatarDelete(old = old, new = assistant) // 删除旧头像
                checkBackgroundDelete(old = old, new = assistant) // 删除旧背景
                // 刚打开自动整理：立刻查一次有没有攒够的块，不用等下一轮对话或切后台
                if (!old.autoConsolidateMemory && assistant.autoConsolidateMemory && assistant.enableMemory) {
                    memoryConsolidationScheduler.checkNow(memoryIdOf(assistant))
                }
            }
        }
    }

    // 助手还没加载出来时 assistant 是个占位对象，记忆库要按页面拿到的 assistantId 来定位
    private fun memoryIdOf(assistant: Assistant) = if (assistant.useGlobalMemory) {
        MemoryRepository.GLOBAL_MEMORY_ID
    } else {
        assistantId.toString()
    }

    /** 当前助手读写的记忆库 */
    val memoryId: String get() = memoryIdOf(assistant.value)

    /**
     * 记忆页搜索框：在全部剧情梗概段落里找和 [query] 最相关的几条。
     *
     * 打分复用 RP 模型 story_search 的同一套（关键词 + 向量，向量开关开着且索引可用时），
     * 但不像工具那样跳过上下文里已有的段落——用户就是想翻任何一段。
     * 向量没就绪或失败时自动退回纯关键词，不抛出。
     */
    suspend fun searchStory(query: String): List<StoryPassage> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val id = memoryId
        val passages = memoryRepository.getFiles(id).allStoryPassages()
        if (passages.isEmpty()) return emptyList()
        val cosines = if (settingsStore.settingsFlow.value.vectorRecallEnabled) {
            runCatching { storyVectorStore.cosines(id, q, passages.map { it.text }) }.getOrNull()
        } else {
            null
        }
        return rankStoryPassages(passages, q, cosines, STORY_MEMORY_SEARCH_LIMIT)
    }

    /** 整理所有待整理的对话，并把整个记忆库清理一遍 */
    fun organizeMemory() {
        memoryConsolidationScheduler.organize(memoryId)
    }

    /**
     * 撤销上一次立即做梦：把长期文件整份写回做梦前的样子。
     *
     * 抢整理那把锁再动手——梦正在跑的时候撤，后台那一轮紧接着又写回来，等于白撤。
     * 召回库和压缩块不在快照里，撤不动它们，也不该撤。
     */
    fun rollbackMemory() {
        // 剧情模式没有撤销入口，也拒绝任何残留入口或旧快照被写回
        if (assistant.value.roleplayMode) return
        val id = memoryId
        _rollbackFailed.value = false
        viewModelScope.launch(Dispatchers.IO) {
            val restored = memoryConsolidationScheduler.withRunLock(id) {
                memorySnapshotStore.restore(id)
            }
            if (restored) {
                // 只留一版：撤回旧的那份就作废了，入口跟着消失
                memorySnapshotStore.clear(id)
            } else {
                // 事务整体回退过，记忆一个字节都没被改；入口留着让用户再试
                _rollbackFailed.value = true
            }
            _memorySnapshot.value = memorySnapshotStore.load(id)
        }
    }

    /** 开关 /recall.md 向量检索；打开时后台准备嵌入器（缺模型就下载），就绪后预嵌当前召回库 */
    fun setVectorRecall(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsStore.update { it.copy(vectorRecallEnabled = enabled) }
            if (!enabled) return@launch
            val ok = onnxEmbedder.prepare()
            if (ok) {
                runCatching { recallVectorStore.syncAfterConsolidation(memoryId) }
            }
        }
    }

    /** 关掉后每轮不再检索 /recall.md（向量与词法都不跑）；向量索引的维护不受影响 */
    fun setRecallEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsStore.update { it.copy(recallEnabled = enabled) }
        }
    }

    /** 陪衬词整表替换：加词、删词都走这里，顺序按用户加的先后保留 */
    fun setRecallFillerWords(words: List<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsStore.update { it.copy(recallFillerWords = words) }
        }
    }

    fun deleteMemory(memory: MemoryFile) {
        viewModelScope.launch {
            val current = assistant.value
            val memoryId = memoryIdOf(current)
            memoryRepository.deleteFile(memoryId, memory.path)
            // 剧情助手的两个设定文件是稳定入口：删掉后立刻补回空白，不让入口消失
            if (current.roleplayMode) ensureRoleplayUserFiles(memoryRepository, memoryId)
        }
    }

    fun setMemoryPinned(memory: MemoryFile, pinned: Boolean) {
        viewModelScope.launch {
            memoryRepository.setPinned(memoryIdOf(assistant.value), memory.path, pinned)
        }
    }

    fun checkAvatarDelete(old: Assistant, new: Assistant) {
        if (old.avatar is Avatar.Image && old.avatar != new.avatar) {
            filesManager.deleteChatFiles(listOf(old.avatar.url.toUri()))
        }
    }

    fun checkBackgroundDelete(old: Assistant, new: Assistant) {
        val oldBackground = old.background
        val newBackground = new.background

        if (oldBackground != null && oldBackground != newBackground) {
            try {
                val oldUri = oldBackground.toUri()
                if (oldUri.scheme == "content" || oldUri.scheme == "file") {
                    filesManager.deleteChatFiles(listOf(oldUri))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete background file: $oldBackground", e)
            }
        }
    }
}
