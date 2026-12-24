package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.StoryPassage
import me.rerere.rikkahub.data.ai.StorySearchTrace
import me.rerere.rikkahub.data.ai.StorySearchTraceRecorder
import me.rerere.rikkahub.data.ai.allStoryPassages
import me.rerere.rikkahub.data.ai.composeStoryDigest
import me.rerere.rikkahub.data.ai.composeStoryRecap
import me.rerere.rikkahub.data.ai.digestPathOf
import me.rerere.rikkahub.data.ai.roleplayVisiblePassageIds
import me.rerere.rikkahub.data.repository.FakeMemoryDAO
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StorySearchTest {

    private fun JsonObject.string(key: String) = this[key]?.jsonPrimitive?.content

    private suspend fun seedStory(repository: MemoryRepository) {
        repository.writeFile(
            "assistant",
            "/diary/story-0001.md",
            "---\nname: story-0001\nstatus: digested\nfromMs: 1796668800000\ntoMs: 1796672400000\n---\n" +
                "## 经过\n\n第一场：雨夜相遇。\n\n第二场：药铺争执。\n\n## 此刻\n\n场景：深夜。",
        )
        repository.writeFile(
            "assistant",
            "/digest/story-0001.md",
            composeStoryDigest("story-0001", baseOrder = 1, digests = listOf("雨夜相遇", "药铺争执")),
        )
    }

    @Test
    fun `roleplay only gets read-only story tools, no native memory tools`() {
        val repository = MemoryRepository(FakeMemoryDAO())
        val names = buildRoleplayMemoryTools(
            repository = repository,
            assistantId = "assistant",
            vectorStore = null,
            vectorEnabled = false,
        ).map { it.name }

        assertEquals(listOf(StorySearchToolNames.SEARCH, StorySearchToolNames.READ), names)
        assertTrue(names.none { it.startsWith("memory_") })
    }

    @Test
    fun `story_read returns only the requested passage by S id`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())
        seedStory(repository)
        val tool = buildStoryReadTool(repository, "assistant")

        val output = tool.execute(
            buildJsonObject {
                put("ids", buildJsonArray { add("S-0002"); add("S-0099") })
            }
        )
        val json = Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject

        val passage = json.getValue("passages").jsonArray.single().jsonObject
        assertEquals("S-0002", passage.string("id"))
        assertEquals("story-0001", passage.string("block"))
        assertEquals("/diary/story-0001.md", passage.string("file"))
        assertTrue(passage.string("content")!!.contains("第二场：药铺争执。"))
        assertFalse(passage.string("content")!!.contains("第一场"))
        assertFalse(passage.string("content")!!.contains("场景：深夜"))
        assertEquals(listOf("S-0099"), json.getValue("not_found").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `story_read can read a whole summary block without its metadata`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())
        seedStory(repository)
        val tool = buildStoryReadTool(repository, "assistant")

        val output = tool.execute(
            buildJsonObject {
                put("blocks", buildJsonArray { add("story-0001"); add("/diary/story-0099.md") })
            }
        )
        val json = Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject

        val block = json.getValue("blocks").jsonArray.single().jsonObject
        assertEquals("story-0001", block.string("block"))
        assertEquals("/diary/story-0001.md", block.string("file"))
        val content = block.string("content")!!
        assertTrue(content.contains("第一场：雨夜相遇。"))
        assertTrue(content.contains("第二场：药铺争执。"))
        assertTrue(content.contains("场景：深夜"))
        // 只给总结正文，不把 frontmatter 和真实时间戳露给模型
        assertFalse(content.contains("status:"))
        assertFalse(content.contains("fromMs"))
        assertFalse(content.contains("1796668800000"))
        assertEquals(
            listOf("/diary/story-0099.md"),
            json.getValue("not_found").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    private fun passage(id: String, digest: String, text: String) =
        StoryPassage(id = id, block = "story-0001", index = id.removePrefix("S-").toInt() - 1, digest = digest, text = text)

    @Test
    fun `keyword search ranks digest hits above text-only hits`() {
        val passages = listOf(
            passage("S-0001", "药铺里争执", "第二场：两人在药铺里吵了起来。"),
            passage("S-0002", "雨夜相遇", "第一场：雨夜，两人在药铺门口第一次见面。"),
            passage("S-0003", "独自回家", "第三场：他一个人走回家。"),
        )

        val hits = rankStoryPassages(passages, "药铺", limit = 5)

        assertEquals(listOf("S-0001", "S-0002"), hits.map { it.id })
        // 只命中原文、没命中梗概的排后面
        assertTrue(passages.none { it.id == "S-0003" && it in hits })
    }

    @Test
    fun `a latin word query hits both digests and passages`() {
        val passages = listOf(
            passage("S-0001", "meeting at dusk", "They met at the station."),
            passage("S-0002", "雨夜相遇", "第一场：雨夜相遇。"),
        )
        assertEquals(listOf("S-0001"), rankStoryPassages(passages, "station").map { it.id })
    }

    @Test
    fun `vectors take priority when available`() {
        val passages = listOf(
            passage("S-0001", "雨夜相遇", "第一场：雨夜相遇。"),
            passage("S-0002", "药铺争执", "第二场：药铺争执。"),
        )

        val hits = rankStoryPassages(passages, "上次去的地方", doubleArrayOf(0.1, 0.8), limit = 5)

        assertEquals(listOf("S-0002", "S-0001"), hits.map { it.id })
    }

    @Test
    fun `all-missing vectors fall back to keywords`() {
        val passages = listOf(
            passage("S-0001", "雨夜相遇", "第一场：雨夜相遇。"),
            passage("S-0002", "药铺争执", "第二场：药铺争执。"),
        )

        val hits = rankStoryPassages(passages, "药铺", doubleArrayOf(Double.NaN, Double.NaN), limit = 5)

        assertEquals(listOf("S-0002"), hits.map { it.id })
    }

    @Test
    fun `no match returns nothing`() {
        val passages = listOf(passage("S-0001", "雨夜相遇", "第一场：雨夜相遇。"))
        assertTrue(rankStoryPassages(passages, "完全无关的事").isEmpty())
        assertTrue(rankStoryPassages(passages, "   ").isEmpty())
        assertTrue(rankStoryPassages(emptyList(), "雨夜").isEmpty())
    }

    @Test
    fun `the tool returns ids and digests only, not the full passage text`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())
        seedSearchableStory(repository)
        val tool = buildStorySearchTool(repository, "assistant", vectorStore = null, vectorEnabled = false)

        val output = tool.execute(
            buildJsonObject {
                put("query", JsonPrimitive("药铺"))
                put("limit", JsonPrimitive(3))
            }
        )
        val text = (output.single() as UIMessagePart.Text).text
        val json = Json.parseToJsonElement(text).jsonObject

        assertEquals(listOf("药铺"), json.getValue("queries").jsonArray.map { it.jsonPrimitive.content })
        val result = json.getValue("results").jsonArray.single().jsonObject
        assertEquals("S-0002", result.getValue("id").jsonPrimitive.content)
        assertEquals("story-0001", result.getValue("block").jsonPrimitive.content)
        assertEquals("/diary/story-0001.md", result.getValue("file").jsonPrimitive.content)
        assertEquals("药铺争执", result.getValue("digest").jsonPrimitive.content)
        // 只回编号和梗概，原文要按编号再读
        assertFalse(text.contains("第二场：药铺争执"))
    }

    @Test
    fun `visible passages are the full blocks plus the digest window entries`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())
        seedSearchableStory(repository)
        val files = repository.getFiles("assistant")
        val passages = files.allStoryPassages()

        assertEquals(listOf("S-0001", "S-0002", "S-0003", "S-0004"), passages.map { it.id })
        // S-0003 在梗概窗口里可见，S-0004 属于最新整篇注入的块；S-0001/S-0002 已溢出窗口
        assertEquals(setOf("S-0003", "S-0004"), files.roleplayVisiblePassageIds(passages))
    }

    @Test
    fun `the tool merges several queries and skips already visible passages`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())
        seedSearchableStory(repository)
        val tool = buildStorySearchTool(repository, "assistant", vectorStore = null, vectorEnabled = false)

        val output = tool.execute(
            buildJsonObject {
                put("queries", buildJsonArray { add("药铺"); add("雨夜") })
            }
        )
        val json = Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject

        assertEquals(
            listOf("药铺", "雨夜"),
            json.getValue("queries").jsonArray.map { it.jsonPrimitive.content },
        )
        val results = json.getValue("results").jsonArray.map { it.jsonObject }
        assertEquals(listOf("S-0002", "S-0001"), results.map { it.getValue("id").jsonPrimitive.content })
        assertEquals(listOf("药铺争执", "雨夜相遇"), results.map { it.getValue("digest").jsonPrimitive.content })
        // 每条结果都标明来自哪一块
        assertTrue(results.all { it.getValue("block").jsonPrimitive.content == "story-0001" })
        assertTrue(results.all { it.getValue("file").jsonPrimitive.content == "/diary/story-0001.md" })

        // 只命中可见段落（梗概窗口里的 S-0003、整篇注入块里的 S-0004）时不重复返回，只给一句说明
        val visibleOnly = tool.execute(
            buildJsonObject {
                put("queries", buildJsonArray { add("独自"); add("最新") })
            }
        )
        val emptyJson = Json.parseToJsonElement((visibleOnly.single() as UIMessagePart.Text).text).jsonObject
        assertTrue(emptyJson.getValue("results").jsonArray.isEmpty())
        assertTrue(emptyJson.getValue("note").jsonPrimitive.content.contains("already in your context"))
    }

    @Test
    fun `the memory page search looks at every passage, including the ones already in context`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())
        seedSearchableStory(repository)
        val passages = repository.getFiles("assistant").allStoryPassages()

        // 工具会跳过 S-0003（梗概窗口里）和 S-0004（整篇注入块里），记忆页搜索不跳
        val hits = rankStoryPassages(passages, "最新的事", limit = 8)

        assertEquals("S-0004", hits.first().id)
        assertEquals("story-0003", hits.first().block)
        // 点结果直接打开这一块的梗概文件
        assertEquals("/digest/story-0003.md", digestPathOf(hits.first().block))
        // 已经出窗口、并被前情提要吸收的旧段落也在搜索范围里（梗概文件一直都在）
        assertTrue(rankStoryPassages(passages, "雨夜相遇", limit = 8).any { it.id == "S-0001" })
    }

    @Test
    fun `multi query ranking takes each passage's best score across queries`() {
        val passages = listOf(
            passage("S-0001", "雨夜相遇", "第一场：雨夜相遇。"),
            passage("S-0002", "药铺争执", "第二场：药铺争执。"),
            passage("S-0003", "独自回家", "第三场：他一个人走回家。"),
        )

        // 每条查询各有偏重，合并后每段取最高余弦
        val hits = rankStoryPassagesForQueries(
            passages = passages,
            queries = listOf("alpha", "beta"),
            cosinesByQuery = listOf(
                doubleArrayOf(0.2, 0.9, 0.1),
                doubleArrayOf(0.8, 0.1, 0.0),
            ),
            limit = 5,
        )

        assertEquals(listOf("S-0002", "S-0001", "S-0003"), hits.map { it.id })
    }

    @Test
    fun `multi keyword queries combine hits from different angles`() {
        val passages = listOf(
            passage("S-0001", "雨夜相遇", "第一场：雨夜相遇。"),
            passage("S-0002", "药铺争执", "第二场：药铺争执。"),
            passage("S-0003", "独自回家", "第三场：他一个人走回家。"),
        )

        val hits = rankStoryPassagesForQueries(passages, listOf("药铺", "雨夜"), limit = 5)

        assertEquals(listOf("S-0002", "S-0001"), hits.map { it.id })
        assertTrue(rankStoryPassagesForQueries(passages, emptyList(), limit = 5).isEmpty())
    }

    @Test
    fun `the trace records queries, hit scores and why the rest were left out`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())
        seedSearchableStory(repository)
        val recorder = StorySearchTraceRecorder()
        val tool = buildStorySearchTool(
            repository,
            "assistant",
            vectorStore = null,
            vectorEnabled = false,
            traceRecorder = recorder,
        )

        tool.execute(
            buildJsonObject {
                put("queries", buildJsonArray { add("药铺"); add("雨夜") })
                put("limit", JsonPrimitive(1))
            }
        )
        // 再搜一次：同一轮里每次调用各记一条
        tool.execute(buildJsonObject { put("query", JsonPrimitive("药铺")) })

        val trace = recorder.snapshot()
        assertEquals(2, trace.calls.size)
        val call = trace.calls.first()
        assertEquals(listOf("药铺", "雨夜"), call.queries)
        // S-0001、S-0002 参与打分；S-0003 在梗概列表、S-0004 在整篇块，直接跳过
        assertEquals(2, call.candidates)
        assertEquals(2, call.skippedVisible)
        assertFalse(call.vectorUsed)
        assertEquals(1, call.limit)
        val hit = call.hits.single()
        assertEquals("S-0002", hit.id)
        assertEquals("story-0001", hit.block)
        assertEquals("药铺争执", hit.digest)
        assertEquals(2.0, hit.score, 0.0001)
        assertNull(hit.cosine)
        assertEquals(2.0, hit.lexical, 0.0001)
        // 药铺、雨夜各命中一段，取了 1 条，另一条有分但排在取数之外；没有 0 分的
        assertEquals(1, call.belowLimit)
        assertEquals(0, call.zeroScore)

        // 明细挂到消息上时是 JSON，界面读回来要还是同一份
        val decoded = StorySearchTrace.decode(trace.encode())!!
        assertEquals(trace, decoded)
        assertNull(StorySearchTrace.decode(null))
        assertNull(StorySearchTrace.decode("not-json"))
    }

    @Test
    fun `score breakdown keeps the cosine of the query that gave the best score`() {
        val passages = listOf(
            passage("S-0001", "雨夜相遇", "第一场：雨夜相遇。"),
            passage("S-0002", "药铺争执", "第二场：药铺争执。"),
        )
        val ranking = scoreStoryPassagesForQueries(
            passages = passages,
            queries = listOf("alpha", "beta"),
            cosinesByQuery = listOf(
                doubleArrayOf(0.2, 0.9),
                doubleArrayOf(0.8, 0.1),
            ),
        )

        assertTrue(ranking.vectorUsed)
        assertEquals(listOf("S-0002", "S-0001"), ranking.scored.map { it.passage.id })
        assertEquals(0.9, ranking.scored[0].cosine!!, 0.0001)
        assertEquals(0.8, ranking.scored[1].cosine!!, 0.0001)
        assertEquals(0.0, ranking.scored[0].lexical, 0.0001)
    }

    /** 三块剧情：story-0002/0003 是最新整篇注入的两块；story-0001 的前两条梗概已被前情提要吸收，
     *  S-0001、S-0002 不在眼前、仍能搜到；S-0003 还在梗概列表里，S-0004 属于整篇块。 */
    private suspend fun seedSearchableStory(repository: MemoryRepository) {
        repository.writeFile(
            "assistant",
            "/diary/story-0001.md",
            "---\nname: story-0001\nstatus: digested\n---\n## 经过\n\n" +
                "第一场：雨夜相遇。\n\n第二场：药铺争执。\n\n第三场：独自远行。\n\n## 此刻\n\n场景：深夜。",
        )
        repository.writeFile(
            "assistant",
            "/digest/story-0001.md",
            composeStoryDigest(
                "story-0001",
                baseOrder = 1,
                digests = listOf("雨夜相遇", "药铺争执", "独自远行"),
            ),
        )
        repository.writeFile(
            "assistant",
            "/recap/0001.md",
            composeStoryRecap(
                seq = 1,
                fromOrder = 1,
                toOrder = 2,
                count = 2,
                text = "更早的旧事提要。",
            ),
        )
        repository.writeFile(
            "assistant",
            "/diary/story-0002.md",
            "---\nname: story-0002\nstatus: pending\n---\n## 经过\n\n后来的事。",
        )
        repository.writeFile(
            "assistant",
            "/diary/story-0003.md",
            "---\nname: story-0003\nstatus: digested\n---\n## 经过\n\n最新的事。",
        )
        repository.writeFile(
            "assistant",
            "/digest/story-0003.md",
            composeStoryDigest("story-0003", baseOrder = 4, digests = listOf("最新的事")),
        )
    }
}
