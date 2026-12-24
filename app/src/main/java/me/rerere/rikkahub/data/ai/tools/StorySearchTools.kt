package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.MemoryBlock
import me.rerere.rikkahub.data.ai.StoryPassage
import me.rerere.rikkahub.data.ai.StorySearchCallTrace
import me.rerere.rikkahub.data.ai.StorySearchHitTrace
import me.rerere.rikkahub.data.ai.StorySearchTraceRecorder
import me.rerere.rikkahub.data.ai.StoryVectorStore
import me.rerere.rikkahub.data.ai.allStoryPassages
import me.rerere.rikkahub.data.ai.isStoryPassageId
import me.rerere.rikkahub.data.ai.roleplayVisiblePassageIds
import me.rerere.rikkahub.data.ai.storyPassageOf
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.repository.MemoryRepository

object StorySearchToolNames {
    const val SEARCH = "story_search"
    const val READ = "story_read"
}

private const val DEFAULT_LIMIT = 5
private const val MAX_LIMIT = 10
private const val MAX_QUERIES = 5
private const val MAX_READ_IDS = 20
private const val MAX_READ_BLOCKS = 4

/** 记忆页搜索框一次展示几条命中 */
internal const val STORY_MEMORY_SEARCH_LIMIT = 8

/**
 * 剧情模式主对话的全部记忆工具：只有只读的搜索和按编号/整块读取。
 *
 * 剧情模式的 profile 与 preferences 由后台整理维护，主对话不再挂 `memory_read`
 * / `memory_write` 等原生读写工具，免得模型把“改记忆文件”当成动手的首选。
 */
fun buildRoleplayMemoryTools(
    repository: MemoryRepository,
    assistantId: String,
    vectorStore: StoryVectorStore?,
    vectorEnabled: Boolean,
    /** 检索明细收集器；不传就不记，工具行为不变 */
    traceRecorder: StorySearchTraceRecorder? = null,
): List<Tool> = listOf(
    buildStorySearchTool(repository, assistantId, vectorStore, vectorEnabled, traceRecorder),
    buildStoryReadTool(repository, assistantId),
)

/**
 * 按剧情片段编号读原文，或按块读整篇总结（只读）。
 *
 * - `ids`：梗概行尾的 `S-xxxx`，只返回「经过」里对应的那一段原文，不把整篇读进来。
 * - `blocks`：块名（`story-0001`）或路径（`/diary/story-0001.md`），返回该块总结正文；
 *   只给正文，不返回 frontmatter 里的起止时间戳，避免真实日期干扰剧情时间感。
 */
fun buildStoryReadTool(
    repository: MemoryRepository,
    assistantId: String,
): Tool = Tool(
    name = StorySearchToolNames.READ,
    description = "Read story material from the compressed diary (read-only). " +
        "Pass ids (S-xxxx from story_search or a digest line) to read only those passages of the summary. " +
        "Pass blocks (e.g. story-0001 or /diary/story-0001.md) to read that whole summary.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("ids", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Digest passage ids such as [\"S-0007\"]. Reads only those passages.")
                })
                put("blocks", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Summary blocks such as [\"story-0001\"] or [\"/diary/story-0001.md\"].")
                })
            },
        )
    },
    execute = { args ->
        val ids = args.jsonObject.stringList("ids").take(MAX_READ_IDS)
        val blockInputs = args.jsonObject.stringList("blocks").take(MAX_READ_BLOCKS)
        if (ids.isEmpty() && blockInputs.isEmpty()) error("ids or blocks is required")

        val files = repository.getFiles(assistantId)
        val notFound = mutableListOf<String>()

        val passages = ids.mapNotNull { raw ->
            if (!isStoryPassageId(raw)) {
                notFound.add(raw)
                return@mapNotNull null
            }
            val passage = files.storyPassageOf(raw)
            if (passage == null) notFound.add(raw)
            passage
        }

        val blocks = blockInputs.mapNotNull { raw ->
            val name = raw.trim().let {
                if (it.startsWith("${MemoryFile.DIARY_DIR}/")) {
                    it.removePrefix("${MemoryFile.DIARY_DIR}/").removeSuffix(".md")
                } else {
                    it.removeSuffix(".md")
                }
            }
            if (MemoryFile.blockSequenceOf(name) == null) {
                notFound.add(raw)
                return@mapNotNull null
            }
            val file = files.find { it.path == MemoryFile.blockPathOf(name) }
            val block = file?.let { MemoryBlock.parse(it) }
            if (block == null || block.summary.isBlank()) {
                notFound.add(raw)
                return@mapNotNull null
            }
            name to block
        }

        val json = buildJsonObject {
            put("passages", buildJsonArray {
                passages.forEach { passage ->
                    add(buildJsonObject {
                        put("id", passage.id)
                        put("block", passage.block)
                        put("file", MemoryFile.blockPathOf(passage.block))
                        put("content", passage.text)
                    })
                }
            })
            if (blocks.isNotEmpty()) {
                put("blocks", buildJsonArray {
                    blocks.forEach { (name, block) ->
                        add(buildJsonObject {
                            put("block", name)
                            put("file", MemoryFile.blockPathOf(name))
                            put("content", block.summary.trim())
                        })
                    }
                })
            }
            if (notFound.isNotEmpty()) {
                put("not_found", buildJsonArray { notFound.distinct().forEach { add(it) } })
            }
        }.toString()
        listOf(UIMessagePart.Text(json))
    },
)

/** 接受字符串数组，也容忍模型直接传单个字符串 */
private fun kotlinx.serialization.json.JsonObject.stringList(key: String): List<String> =
    when (val value = this[key]) {
        is JsonArray -> value.mapNotNull { element ->
            when (element) {
                is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                else -> null
            }
        }.distinct()

        is JsonPrimitive -> listOfNotNull(value.contentOrNull?.trim()?.takeIf { it.isNotEmpty() })
        else -> emptyList()
    }

/**
 * 剧情原文切片的只读搜索（仅剧情模式挂）：按关键词或几句话找回相关段落。
 *
 * - 一次可以给多条不同角度的查询（`queries`，也兼容单条 `query`），每条各自打分，
 *   同一段取最高分合并排序。
 * - 已经放进当前上下文的段落（整篇注入的最新块、梗概窗口里列出的条目）直接跳过，
 *   免得模型把眼前已有的内容再捞回来；结果缩到空时给一句说明，提示它看上下文。
 * - 只返回 `S-xxxx` 编号、所属块、文件和梗概，不返回整段原文——模型选定编号后再用
 *   `story_read` 按编号取那一段。和 conversation_search 分工：那边搜原始聊天记录，
 *   这边搜压缩总结的切片。没有向量索引时退回关键词匹配，不会阻塞对话。
 */
fun buildStorySearchTool(
    repository: MemoryRepository,
    assistantId: String,
    vectorStore: StoryVectorStore?,
    vectorEnabled: Boolean,
    /** 检索明细收集器；不传就不记，工具行为不变 */
    traceRecorder: StorySearchTraceRecorder? = null,
): Tool = Tool(
    name = StorySearchToolNames.SEARCH,
    description = "Search the saved story passages (compressed diary) outside what is already in your context. " +
        "Pass one query, or several queries from different angles (a name, an event, a place, a line once said); " +
        "results are merged and ranked by best match. Returns matching digest ids (S-xxxx) with block, file and " +
        "one-line summary; pass an id to story_read to read that passage's full text. Passages already shown in " +
        "recap, digest or latest summaries are skipped. Raw chat history is conversation_search.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("queries", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put(
                        "description",
                        "1-$MAX_QUERIES queries from different angles. Use several when unsure which words " +
                            "the old text would use; results are merged by best score.",
                    )
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Shorthand for a single query, e.g. a character, event or what was said.")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "How many passages to return (1-$MAX_LIMIT, default $DEFAULT_LIMIT).")
                })
            },
        )
    },
    execute = { args ->
        val queries = (args.jsonObject.stringList("queries") + args.jsonObject.stringList("query"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_QUERIES)
        if (queries.isEmpty()) error("query or queries is required")
        val limit = (args.jsonObject["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: DEFAULT_LIMIT)
            .coerceIn(1, MAX_LIMIT)
        val files = repository.getFiles(assistantId)
        val allPassages = files.allStoryPassages()
        val visibleIds = files.roleplayVisiblePassageIds(allPassages)
        val passages = allPassages.filterNot { it.id in visibleIds }
        val cosinesByQuery = if (vectorEnabled && vectorStore != null && passages.isNotEmpty()) {
            queries.map { query ->
                runCatching { vectorStore.cosines(assistantId, query, passages.map { it.text }) }.getOrNull()
            }
        } else {
            emptyList()
        }
        val ranking = if (passages.isEmpty()) {
            StorySearchRanking(emptyList(), vectorUsed = false)
        } else {
            scoreStoryPassagesForQueries(passages, queries, cosinesByQuery)
        }
        val hits = ranking.scored.take(limit)
        traceRecorder?.record(
            StorySearchCallTrace(
                queries = queries,
                candidates = passages.size,
                skippedVisible = visibleIds.size,
                vectorUsed = ranking.vectorUsed,
                limit = limit,
                hits = hits.map { scored ->
                    StorySearchHitTrace(
                        id = scored.passage.id,
                        block = scored.passage.block,
                        digest = scored.passage.digest,
                        score = scored.score,
                        cosine = scored.cosine,
                        lexical = scored.lexical,
                    )
                },
                belowLimit = (ranking.scored.size - hits.size).coerceAtLeast(0),
                zeroScore = (passages.size - ranking.scored.size).coerceAtLeast(0),
            )
        )
        val json = buildJsonObject {
            put("queries", buildJsonArray { queries.forEach { add(it) } })
            put("results", buildJsonArray {
                hits.forEach { scored ->
                    val passage = scored.passage
                    add(buildJsonObject {
                        put("id", passage.id)
                        put("block", passage.block)
                        put("file", MemoryFile.blockPathOf(passage.block))
                        put("digest", passage.digest)
                    })
                }
            })
            if (hits.isEmpty() && visibleIds.isNotEmpty()) {
                put(
                    "note",
                    "No matches outside what is already in your context; passages already shown in " +
                        "recap, digest or latest summaries are skipped.",
                )
            }
        }.toString()
        listOf(UIMessagePart.Text(json))
    },
)

/** 单条查询排序：等价于只有一条 query 的多查询版本 */
internal fun rankStoryPassages(
    passages: List<StoryPassage>,
    query: String,
    cosines: DoubleArray? = null,
    limit: Int = DEFAULT_LIMIT,
): List<StoryPassage> = rankStoryPassagesForQueries(passages, listOf(query), listOf(cosines), limit)

/**
 * 多条查询给段落排序取前 [limit] 条。
 *
 * 每条查询各自打分，同一段取所有查询里的最高分合并——几条不同角度的查询互为补充，
 * 不会因为其中一条跑偏就把别的结果挤掉。
 *
 * 有可用的向量时以余弦为主、关键词命中做小幅加分；一条向量都没有（开关关着、
 * 索引还没建好、嵌入器未就绪）就纯靠关键词命中。关键词只用来找候选，
 * 不做停用词之类的重度处理——这里搜的是剧情，专名和原话往往就是靠子串命中。
 */
internal fun rankStoryPassagesForQueries(
    passages: List<StoryPassage>,
    queries: List<String>,
    cosinesByQuery: List<DoubleArray?> = emptyList(),
    limit: Int = DEFAULT_LIMIT,
): List<StoryPassage> {
    if (limit <= 0) return emptyList()
    return scoreStoryPassagesForQueries(passages, queries, cosinesByQuery).scored
        .take(limit)
        .map { it.passage }
}

/** 一段的排序结果：总分以及向量/关键词各自的贡献，排序和检索明细共用 */
internal data class StoryScoredPassage(
    val passage: StoryPassage,
    val score: Double,
    val cosine: Double?,
    val lexical: Double,
)

/** 一次检索的完整打分：所有有分的段落（已排序、未截断）以及是否真的用上了向量分 */
internal data class StorySearchRanking(
    val scored: List<StoryScoredPassage>,
    val vectorUsed: Boolean,
)

/**
 * 被 [rankStoryPassagesForQueries] 和检索明细共用的打分核心。
 *
 * 一条段落同时被几条查询打分时，取最高的那一份，连同它的向量分/关键词分一起留下——
 * 明细里展示的分数必须和排序用的分数是同一个来源，不然就对不上。
 */
internal fun scoreStoryPassagesForQueries(
    passages: List<StoryPassage>,
    queries: List<String>,
    cosinesByQuery: List<DoubleArray?> = emptyList(),
): StorySearchRanking {
    if (passages.isEmpty() || queries.isEmpty()) return StorySearchRanking(emptyList(), vectorUsed = false)
    val prepared = queries.mapIndexedNotNull { index, raw ->
        val query = raw.trim()
        if (query.isEmpty()) return@mapIndexedNotNull null
        val cosines = cosinesByQuery.getOrNull(index)?.takeIf { it.size == passages.size }
        val hasVector = cosines != null && cosines.any { !it.isNaN() }
        QueryScore(queryTerms(query), if (hasVector) cosines else null)
    }
    if (prepared.isEmpty()) return StorySearchRanking(emptyList(), vectorUsed = false)
    val anyVector = prepared.any { it.cosines != null }
    val best = DoubleArray(passages.size)
    val bestCosine = DoubleArray(passages.size) { Double.NaN }
    val bestLexical = DoubleArray(passages.size)
    var vectorUsed = false
    for (scored in prepared) {
        for (index in passages.indices) {
            val lexical = lexicalScore(passages[index], scored.terms)
            val cos = scored.cosines?.get(index)
            val hasCos = cos != null && !cos.isNaN()
            if (hasCos) vectorUsed = true
            val score = when {
                hasCos -> cos!!.coerceAtLeast(0.0) + lexical * 0.02
                anyVector -> lexical * 0.02
                else -> lexical
            }
            if (score > best[index]) {
                best[index] = score
                bestCosine[index] = if (hasCos) cos!! else Double.NaN
                bestLexical[index] = lexical
            }
        }
    }
    val scored = passages.indices
        .filter { best[it] > 0.0 }
        .sortedWith(
            compareByDescending<Int> { best[it] }
                .thenByDescending { passages[it].id.removePrefix("S-").toIntOrNull() ?: 0 }
        )
        .map { index ->
            StoryScoredPassage(
                passage = passages[index],
                score = best[index],
                cosine = bestCosine[index].takeIf { !it.isNaN() },
                lexical = bestLexical[index],
            )
        }
    return StorySearchRanking(scored, vectorUsed)
}

private class QueryScore(val terms: List<String>, val cosines: DoubleArray?)

/** 关键词打分：梗概里命中权重高一点（它是这件事的浓缩），原文里命中也算 */
private fun lexicalScore(passage: StoryPassage, terms: List<String>): Double {
    if (terms.isEmpty()) return 0.0
    var score = 0.0
    for (term in terms) {
        if (passage.digest.contains(term, ignoreCase = true)) score += 2.0
        else if (passage.text.contains(term, ignoreCase = true)) score += 1.0
    }
    return score
}

/**
 * 查询词：拉丁词/数字按词切，中文连续段切成单字和二元组（没有分词器时也能命中）。
 */
private fun queryTerms(query: String): List<String> {
    val normalized = query.lowercase()
    val terms = LinkedHashSet<String>()
    Regex("""[a-z0-9_]+""").findAll(normalized).forEach { terms += it.value }
    Regex("""[\u3400-\u9fff]+""").findAll(normalized).forEach { match ->
        val run = match.value
        if (run.length == 1) {
            terms += run
        } else {
            for (i in 0 until run.length - 1) terms += run.substring(i, i + 2)
        }
    }
    terms.removeAll { it.isBlank() }
    return terms.toList()
}
