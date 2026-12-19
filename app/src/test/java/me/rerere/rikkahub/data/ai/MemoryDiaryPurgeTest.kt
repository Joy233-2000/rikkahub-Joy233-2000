package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.repository.FakeMemoryDAO
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 已整理日记的过期清理。
 *
 * 时间一律用固定值喂进去，不读系统时钟：这类测试一旦依赖「现在」，跑到年底就会莫名其妙地红。
 */
class MemoryDiaryPurgeTest {

    private val repository = MemoryRepository(FakeMemoryDAO())
    private val memoryId = "assistant"

    private val day = 24L * 60 * 60 * 1000

    /** 固定的「现在」，随便取的一个整点 */
    private val now = 1_793_515_200_000L

    private suspend fun write(
        name: String,
        status: String,
        digestedAt: Long? = null,
        body: String = "某天的事",
    ) {
        val content = buildString {
            appendLine("---")
            appendLine("name: $name")
            appendLine("status: $status")
            if (digestedAt != null) appendLine("digestedAt: $digestedAt")
            appendLine("---")
            appendLine()
            append(body)
        }
        repository.writeFile(memoryId, "/diary/$name.md", content, MemoryRepository.NEW_FILE_VERSION)
    }

    private suspend fun fileOf(name: String): MemoryFile? =
        repository.getFile(memoryId, "/diary/$name.md")

    @Test
    fun `整理满七天的日记会被删掉`() = runBlocking {
        write("story-0001", "digested", digestedAt = now - 8 * day)
        write("story-0002", "digested", digestedAt = now - 7 * day)

        val deleted = purgeDigestedBlocks(repository, memoryId, now)

        assertEquals(2, deleted)
        assertNull(fileOf("story-0001"))
        assertNull(fileOf("story-0002"))
    }

    @Test
    fun `还没到期的日记原样留着`() = runBlocking {
        write("story-0003", "digested", digestedAt = now - 3 * day)

        val deleted = purgeDigestedBlocks(repository, memoryId, now)

        assertEquals(0, deleted)
        assertNotNull(fileOf("story-0003"))
    }

    @Test
    fun `待整理的日记多久都不删`() = runBlocking {
        write("story-0004", "pending")

        val deleted = purgeDigestedBlocks(repository, memoryId, now)

        assertEquals(0, deleted)
        assertNotNull(fileOf("story-0004"))
    }

    @Test
    fun `没有时间戳的老日记只补时间戳 不在这一轮删`() = runBlocking {
        write("story-0004", "digested")

        val deleted = purgeDigestedBlocks(repository, memoryId, now)

        // 升级前整理好的日记多老都有可能；按块的日期算的话，升级当天就会把它们全清空
        assertEquals(0, deleted)
        val stamped = MemoryBlock.parse(fileOf("story-0004")!!)!!
        assertEquals(MemoryBlock.Status.DIGESTED, stamped.status)
        assertEquals(now, stamped.digestedAt)
    }

    @Test
    fun `补过时间戳之后再跑一轮 不会重复写文件`() = runBlocking {
        write("story-0004", "digested")
        purgeDigestedBlocks(repository, memoryId, now)
        val afterFirst = fileOf("story-0004")!!.content

        purgeDigestedBlocks(repository, memoryId, now + day)

        assertEquals(afterFirst, fileOf("story-0004")!!.content)
    }

    @Test
    fun `盖章时写下整理完成的时间 正文一个字不动`() = runBlocking {
        write("story-0005", "pending", body = "今天去了医院")
        val block = MemoryBlock.parse(fileOf("story-0005")!!)!!

        markBlockDigested(repository, memoryId, block)

        val marked = MemoryBlock.parse(fileOf("story-0005")!!)!!
        assertEquals(MemoryBlock.Status.DIGESTED, marked.status)
        assertTrue(marked.digestedAt != null)
        assertEquals("今天去了医院", marked.summary)
    }

    @Test
    fun `日期命名的日常日记同样参与过期清理`() = runBlocking {
        write("2026-10-19-100000", "digested", digestedAt = now - 8 * day)
        write("2026-10-22-100000", "digested", digestedAt = now - 1 * day)

        val deleted = purgeDigestedBlocks(repository, memoryId, now)

        assertEquals(1, deleted)
        assertNull(fileOf("2026-10-19-100000"))
        assertNotNull(fileOf("2026-10-22-100000"))
    }

    @Test
    fun `日记之外的文件不参与清理`() = runBlocking {
        repository.writeFile(
            memoryId,
            "/topics/food.md",
            "---\nname: food\ndescription: 吃的\n---\n\n她爱吃面\n",
            MemoryRepository.NEW_FILE_VERSION,
        )

        purgeDigestedBlocks(repository, memoryId, now)

        assertNotNull(repository.getFile(memoryId, "/topics/food.md"))
    }
}
