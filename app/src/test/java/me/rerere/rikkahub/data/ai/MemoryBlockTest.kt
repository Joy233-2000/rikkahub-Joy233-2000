package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.MemoryFile
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.repository.FakeMemoryDAO
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class MemoryBlockTest {

    private fun file(path: String, content: String) = MemoryFile(path, content, updatedAt = 0)

    /** [name] 是顺序编号（story-0001），[day] 和 [at] 决定覆盖范围与块归属日期 */
    private fun block(
        name: String,
        status: String?,
        day: String = "2026-10-29",
        at: String = "12:00",
        body: String = "某天的事",
    ): MemoryFile {
        val date = LocalDate.parse(day)
        val (hour, minute) = at.split(":").map { it.toInt() }
        val from = date.atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val frontmatter = if (status == null) "" else """
            ---
            name: $name
            status: $status
            conversation: 3f2a8c1e
            fromMs: $from
            toMs: ${from + 3_600_000}
            ---
            
        """.trimIndent()
        return file("/diary/$name.md", frontmatter + body)
    }

    @Test
    fun `压缩块按 frontmatter 解析出状态与覆盖范围`() {
        val parsed = MemoryBlock.parse(
            block("story-0001", "pending", day = "2026-10-29", at = "14:30", body = "去了医院")
        )!!
        assertEquals("story-0001", parsed.name)
        assertEquals(1, parsed.sequence)
        assertEquals(MemoryBlock.Status.PENDING, parsed.status)
        assertTrue(parsed.isPending)
        assertEquals("3f2a8c1e", parsed.conversationId)
        assertEquals("去了医院", parsed.summary)
        assertEquals(LocalDate.of(2026, 10, 29), parsed.date)
        assertTrue(parsed.fromMs != null && parsed.toMs != null)
    }

    @Test
    fun `日常日期命名的块同样能解析`() {
        val parsed = MemoryBlock.parse(
            block("2026-10-22-143012", "digested", day = "2026-10-22", at = "14:30", body = "去了医院")
        )!!
        assertEquals("2026-10-22-143012", parsed.name)
        assertEquals(0, parsed.sequence)
        assertEquals(MemoryBlock.Status.DIGESTED, parsed.status)
        assertEquals(LocalDate.of(2026, 10, 22), parsed.date)
        assertEquals("去了医院", parsed.summary)

        // 更早的按天日记，没有起止时间：日期从文件名来
        val legacy = MemoryBlock.parse(block("2026-10-21", null, body = "老日记"))!!
        assertEquals(MemoryBlock.Status.DIGESTED, legacy.status)
        assertEquals(LocalDate.of(2026, 10, 21), legacy.date)
        assertNull(legacy.fromMs)

        assertNull(MemoryBlock.parse(block("notes", "pending")))
    }

    @Test
    fun `没写状态的新块按已整理`() {
        val unmarked = MemoryBlock.parse(block("story-0002", null))!!
        assertEquals(MemoryBlock.Status.DIGESTED, unmarked.status)
        assertNull(unmarked.fromMs)
    }

    @Test
    fun `日记目录之外的文件不是块`() {
        assertNull(MemoryBlock.parse(file("/topics/food.md", "拿铁")))
    }

    @Test
    fun `待整理的块按覆盖时间正序`() {
        val blocks = listOf(
            block("story-0002", "pending", at = "16:00"),
            block("story-0001", "pending", at = "14:00"),
        ).mapNotNull { MemoryBlock.parse(it) }
        assertEquals(
            listOf("story-0001", "story-0002"),
            blocks.pendingBlocks().map { it.name },
        )
    }

    @Test
    fun `注入从新到旧装填，装不下就停`() {
        val body = "a".repeat(400) // 约 100 token
        val blocks = listOf(
            block("story-0001", "digested", day = "2026-10-27", at = "10:00", body = body),
            block("story-0002", "digested", day = "2026-10-28", at = "10:00", body = body),
            block("story-0003", "digested", day = "2026-10-29", at = "10:00", body = body),
        ).mapNotNull { MemoryBlock.parse(it) }

        val picked = blocks.blocksToInject(budgetTokens = 250)

        assertEquals(
            listOf("story-0002", "story-0003"),
            picked.map { it.block.name },
        )
        assertTrue(picked.none { it.truncated })
    }

    @Test
    fun `日常日期命名的块按日期时间从新到旧装填`() {
        val body = "a".repeat(400) // 约 100 token
        val blocks = listOf(
            block("2026-10-27-100000", "digested", body = body),
            block("2026-10-28-100000", "digested", body = body),
            block("2026-10-29-100000", "digested", body = body),
        ).mapNotNull { MemoryBlock.parse(it) }

        val picked = blocks.blocksToInject(budgetTokens = 250)

        assertEquals(
            listOf("2026-10-28-100000", "2026-10-29-100000"),
            picked.map { it.block.name },
        )
        assertTrue(picked.none { it.truncated })
    }

    @Test
    fun `最新一块自己就超预算时，保头保尾，中间用一句过渡接上`() {
        val body = buildString {
            appendLine("第一段：她今天去了医院。")
            appendLine()
            repeat(30) { appendLine("中间第 $it 段：一些经过。") }
            appendLine()
            appendLine("最后一段：她靠在我肩上睡着了。")
        }
        val blocks = listOf(block("story-0001", "digested", at = "10:00", body = body))
            .mapNotNull { MemoryBlock.parse(it) }

        val picked = blocks.blocksToInject(budgetTokens = 80).single()

        assertTrue(picked.truncated)
        assertTrue(picked.text.contains(BLOCK_OMITTED_NOTE))
        assertTrue(picked.text.contains("第一段"))
        assertTrue(picked.text.contains("最后一段"))
    }

    @Test
    fun `某天的已整理块全部进上下文，那天才排除召回`() {
        val body = "a".repeat(400)
        val blocks = listOf(
            block("story-0001", "digested", day = "2026-10-28", at = "10:00", body = body),
            block("story-0002", "digested", day = "2026-10-29", at = "10:00", body = body),
            block("story-0003", "digested", day = "2026-10-29", at = "15:00", body = body),
        ).mapNotNull { MemoryBlock.parse(it) }

        // 预算只装得下 10-29 的两块：这两块完整在上下文里；10-28 没进，什么都不排除
        val exclusion = blocks.recallExclusion(budgetTokens = 250)
        assertEquals(setOf("story-0002", "story-0003"), exclusion.blocks)
        assertEquals(setOf(LocalDate.of(2026, 10, 29)), exclusion.days)
    }

    @Test
    fun `被截断的块不算完整进上下文，那天照常召回`() {
        val blocks = listOf(block("story-0001", "digested", at = "10:00", body = "段".repeat(2000)))
            .mapNotNull { MemoryBlock.parse(it) }

        val exclusion = blocks.recallExclusion(budgetTokens = 100)
        assertTrue(exclusion.blocks.isEmpty())
        assertTrue(exclusion.days.isEmpty())
    }

    @Test
    fun `待整理的块自己就超预算，仍然全给`() {
        val big = "a".repeat(4000) // 约 1000 token，单块就吃满默认预算
        val blocks = listOf(
            block("story-0001", "digested", day = "2026-10-28", at = "10:00", body = big),
            block("story-0002", "pending", day = "2026-10-29", at = "10:00", body = big),
            block("story-0003", "pending", day = "2026-10-29", at = "15:00", body = big),
        ).mapNotNull { MemoryBlock.parse(it) }

        val picked = blocks.blocksToInject(budgetTokens = 100)

        // 待整理的块还没进记忆库，被预算挤掉就彻底看不见了，所以不参与预算
        assertEquals(
            listOf("story-0002", "story-0003"),
            picked.map { it.block.name },
        )
        assertTrue(picked.none { it.truncated })
    }

    @Test
    fun `有待整理的块时，装不下的历史锚点直接不进，不塞半截`() {
        val body = "a".repeat(400) // 约 100 token
        val blocks = listOf(
            block("story-0001", "digested", day = "2026-10-28", at = "10:00", body = body),
            block("story-0002", "pending", day = "2026-10-29", at = "10:00", body = body),
        ).mapNotNull { MemoryBlock.parse(it) }

        val picked = blocks.blocksToInject(budgetTokens = 50)

        assertEquals(listOf("story-0002"), picked.map { it.block.name })
        assertTrue(picked.none { it.truncated })
    }

    @Test
    fun `待整理块先占预算，剩下的才给历史锚点`() {
        // 待整理约 400、最新的已整理约 500：两块都进，总量 900 仍在预算内
        val blocks = listOf(
            block("story-0001", "digested", day = "2026-10-28", at = "10:00", body = "a".repeat(2000)),
            block("story-0002", "pending", day = "2026-10-29", at = "15:00", body = "a".repeat(1600)),
        ).mapNotNull { MemoryBlock.parse(it) }

        val picked = blocks.blocksToInject(budgetTokens = 1000)

        assertEquals(
            listOf("story-0001", "story-0002"),
            picked.map { it.block.name },
        )
        // 待整理 400 + 锚点 500，加起来没超预算
        assertTrue(picked.sumOf { estimateTokens(it.text) } <= 1000)
    }

    @Test
    fun `待整理块占掉大半预算时，历史锚点一块都不进`() {
        // 待整理约 800、最新的已整理约 700：差值只剩 200，装不下一整块，结果只有 800
        val blocks = listOf(
            block("story-0001", "digested", day = "2026-10-28", at = "10:00", body = "a".repeat(2800)),
            block("story-0002", "pending", day = "2026-10-29", at = "15:00", body = "a".repeat(3200)),
        ).mapNotNull { MemoryBlock.parse(it) }

        val picked = blocks.blocksToInject(budgetTokens = 1000)

        assertEquals(listOf("story-0002"), picked.map { it.block.name })
        assertTrue(picked.none { it.truncated })
    }

    @Test
    fun `待整理没用完预算时，已整理块照常进上下文并排除召回`() {
        val blocks = listOf(
            block("story-0001", "digested", day = "2026-10-29", at = "10:00", body = "a".repeat(200)),
            block("story-0002", "pending", day = "2026-10-29", at = "15:00", body = "a".repeat(200)),
        ).mapNotNull { MemoryBlock.parse(it) }

        // 待整理占 50，预算还剩 50，锚点正好装得下
        val exclusion = blocks.recallExclusion(budgetTokens = 100)
        assertEquals(setOf("story-0001"), exclusion.blocks)
        assertEquals(setOf(LocalDate.of(2026, 10, 29)), exclusion.days)
    }

    @Test
    fun `待整理占满预算时，锚点不进上下文，那天也不排除召回`() {
        val blocks = listOf(
            block("story-0001", "digested", day = "2026-10-29", at = "10:00", body = "a".repeat(400)),
            block("story-0002", "pending", day = "2026-10-29", at = "15:00", body = "a".repeat(400)),
        ).mapNotNull { MemoryBlock.parse(it) }

        // 待整理自己就吃满 100，锚点进不来：召回窗口必须跟着放开，否则那天的内容两头落空
        val exclusion = blocks.recallExclusion(budgetTokens = 100)
        assertTrue(exclusion.blocks.isEmpty())
        assertTrue(exclusion.days.isEmpty())
    }

    @Test
    fun `剧情新块按序号命名且不复用删掉的编号`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())

        val first = MemoryBlock.create(repository, "assistant", "c-1", 1_000L, 2_000L, "第一段", roleplay = true)
        val second = MemoryBlock.create(repository, "assistant", "c-1", 3_000L, 4_000L, "第二段", roleplay = true)
        assertEquals("story-0001", first.name)
        assertEquals("/diary/story-0001.md", first.path)
        assertEquals("story-0002", second.name)

        // 删掉第一块后仍从最大序号往后排，不会把旧编号捡回来
        repository.deleteFile("assistant", first.path)
        val third = MemoryBlock.create(repository, "assistant", "c-1", 5_000L, 6_000L, "第三段", roleplay = true)
        assertEquals("story-0003", third.name)
        assertEquals(3, third.sequence)

        val saved = repository.getFile("assistant", third.path)!!
        assertTrue(saved.content.contains("status: pending"))
        assertTrue(saved.content.contains("第三段"))
        assertEquals(3, MemoryBlock.parse(saved)!!.sequence)
    }

    @Test
    fun `日常新块按创建时刻命名，同一秒重名时加序号`() = runBlocking {
        val repository = MemoryRepository(FakeMemoryDAO())
        val now = LocalDateTime.of(2026, 12, 18, 8, 30, 15)

        val first = MemoryBlock.create(repository, "assistant", "c-1", 1_000L, 2_000L, "第一段", now = now)
        assertEquals("2026-12-18-083015", first.name)
        assertEquals("/diary/2026-12-18-083015.md", first.path)
        assertEquals(0, first.sequence)

        val second = MemoryBlock.create(repository, "assistant", "c-1", 3_000L, 4_000L, "第二段", now = now)
        assertEquals("2026-12-18-083015-2", second.name)

        val next = MemoryBlock.create(repository, "assistant", "c-1", 5_000L, 6_000L, "第三段", now = now.plusMinutes(1))
        assertEquals("2026-12-18-083115", next.name)

        val saved = repository.getFile("assistant", first.path)!!
        assertEquals("2026-12-18-083015", MemoryBlock.parse(saved)!!.name)
    }
}
