package me.rerere.rikkahub.data.ai

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 一轮回复里 `story_search` 的检索明细：每次调用搜了什么、哪些段落得了多少分、其余为什么没入选。
 *
 * 只给界面看（和日常模式的召回明细一个用处），不参与请求组装。调相似度相关参数时靠它：
 * 看命中段的向量分是多少、关键词帮了多少、多少段因为已经在上文被跳过、多少段干脆没分。
 */
@Serializable
data class StorySearchTrace(
    val calls: List<StorySearchCallTrace> = emptyList(),
) {
    val isEmpty: Boolean get() = calls.isEmpty()

    fun encode(): String = json.encodeToString(this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** 老消息没有这份数据、或者格式对不上时返回 null，界面按「没有明细」处理 */
        fun decode(raw: String?): StorySearchTrace? {
            if (raw.isNullOrBlank()) return null
            return runCatching { json.decodeFromString<StorySearchTrace>(raw) }.getOrNull()
        }
    }
}

/** 一次 `story_search` 调用：几条查询、打了多少段的分、取回哪几条、其余去向 */
@Serializable
data class StorySearchCallTrace(
    val queries: List<String>,
    /** 参与打分的段落数（已经扣掉上文中已有的） */
    val candidates: Int,
    /** 因为已经出现在当前上下文里而直接跳过的段落数 */
    val skippedVisible: Int,
    /** 这次有没有真的用上向量分（开关关着、索引没建好、嵌入器未就绪时为 false） */
    val vectorUsed: Boolean,
    /** 这次最多取几条 */
    val limit: Int,
    /** 返回给模型的段落，按分数从高到低 */
    val hits: List<StorySearchHitTrace> = emptyList(),
    /** 有分但排名落在 [limit] 之外的段落数 */
    val belowLimit: Int = 0,
    /** 完全没分的段落数（关键词没中，也没有可用的向量分） */
    val zeroScore: Int = 0,
)

/** 命中一条：段落编号、所属块、梗概、总分以及向量/关键词各贡献了多少 */
@Serializable
data class StorySearchHitTrace(
    val id: String,
    val block: String,
    val digest: String,
    val score: Double,
    val cosine: Double? = null,
    val lexical: Double = 0.0,
)

/**
 * 一轮对话内的明细收集器：`story_search` 每调用一次追加一条，生成结束后由对话服务挂到消息上。
 * 工具可能在多个线程上执行，写入与读取都加锁。
 */
class StorySearchTraceRecorder {
    private val calls = mutableListOf<StorySearchCallTrace>()

    @Synchronized
    fun record(call: StorySearchCallTrace) {
        calls += call
    }

    @Synchronized
    fun snapshot(): StorySearchTrace = StorySearchTrace(calls.toList())
}
