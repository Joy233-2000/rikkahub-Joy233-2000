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
import me.rerere.rikkahub.data.ai.composeStoryDigest
import me.rerere.rikkahub.data.repository.FakeMemoryDAO
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        repository.writeFile(
            "assistant",
            "/diary/story-0001.md",
            "---\nname: story-0001\nstatus: digested\n---\n" +
                "## 经过\n\n第一场：雨夜相遇。\n\n第二场：药铺争执。\n\n## 此刻\n\n场景：深夜。",
        )
        repository.writeFile(
            "assistant",
            "/digest/story-0001.md",
            composeStoryDigest("story-0001", baseOrder = 1, digests = listOf("雨夜相遇", "药铺争执")),
        )
        val tool = buildStorySearchTool(repository, "assistant", vectorStore = null, vectorEnabled = false)

        val output = tool.execute(
            buildJsonObject {
                put("query", JsonPrimitive("药铺"))
                put("limit", JsonPrimitive(3))
            }
        )
        val text = (output.single() as UIMessagePart.Text).text
        val json = Json.parseToJsonElement(text).jsonObject

        val result = json.getValue("results").jsonArray.single().jsonObject
        assertEquals("S-0002", result.getValue("id").jsonPrimitive.content)
        assertEquals("story-0001", result.getValue("block").jsonPrimitive.content)
        assertEquals("/diary/story-0001.md", result.getValue("file").jsonPrimitive.content)
        assertEquals("药铺争执", result.getValue("digest").jsonPrimitive.content)
        // 只回编号和梗概，原文要按编号再读
        assertFalse(text.contains("第二场：药铺争执"))
    }
}
