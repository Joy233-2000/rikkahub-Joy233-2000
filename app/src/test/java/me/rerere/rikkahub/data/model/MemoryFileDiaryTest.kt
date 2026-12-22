package me.rerere.rikkahub.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class MemoryFileDiaryTest {
    private fun file(path: String) = MemoryFile(path = path, content = "- x\n", updatedAt = 0)

    @Test
    fun `a story block path round trips through its sequence`() {
        assertEquals("story-0001", MemoryFile.blockNameOf(1))
        assertEquals("story-0012", MemoryFile.blockNameOf(12))
        assertEquals("story-10000", MemoryFile.blockNameOf(10000))

        assertEquals("/diary/story-0001.md", MemoryFile.blockPathOf("story-0001"))
        assertEquals(1, MemoryFile.diarySequenceOf(MemoryFile.blockPathOf("story-0001")))
        assertEquals(1, MemoryFile.blockSequenceOf("story-0001"))
    }

    @Test
    fun `both story and date-named files under the diary directory are blocks`() {
        assertTrue(file("/diary/story-0001.md").isDiary)
        assertTrue(file("/diary/story-10000.md").isDiary)
        // 日常模式：日期时间命名的压缩块与更早的按天日记
        assertTrue(file("/diary/2026-10-22-204512.md").isDiary)
        assertTrue(file("/diary/2026-10-22.md").isDiary)
        assertTrue(file("/diary/2026-10-22-204512-2.md").isDiary)
        assertFalse(file("/profile.md").isDiary)
        assertFalse(file("/topics/story-0001.md").isDiary)
        assertFalse(file("/diary/notes.md").isDiary)
        // 日期之后带非数字后缀的不算日记，否则会被藏起来又排不上整理
        assertFalse(file("/diary/2026-10-22-notes.md").isDiary)
        assertFalse(file("/diary").isDiary)
    }

    @Test
    fun `a path that is not a story block has no sequence`() {
        assertNull(MemoryFile.diarySequenceOf("/profile.md"))
        assertNull(MemoryFile.diarySequenceOf("/diary/notes.md"))
        assertNull(MemoryFile.diarySequenceOf("/diary/story-001.txt"))
        assertNull(MemoryFile.diarySequenceOf("/diary/story-1.md"))
        assertNull(MemoryFile.diarySequenceOf("/diary/2026-10-22.md"))
        assertNull(MemoryFile.diarySequenceOf("/diary/2026-10-22-204512.md"))
    }

    @Test
    fun `a date-named diary resolves its date and has no story sequence`() {
        assertEquals(LocalDate.of(2026, 10, 22), MemoryFile.diaryDateOf("/diary/2026-10-22.md"))
        assertEquals(LocalDate.of(2026, 10, 22), MemoryFile.diaryDateOf("/diary/2026-10-22-204512.md"))
        assertEquals(LocalDate.of(2026, 10, 22), MemoryFile.diaryDateOf("/diary/2026-10-22-204512-2.md"))
        assertEquals("/diary/2026-10-22.md", MemoryFile.diaryPathOf(LocalDate.of(2026, 10, 22)))
        assertNull(MemoryFile.diaryDateOf("/diary/story-0001.md"))
        assertNull(MemoryFile.diaryDateOf("/diary/2026-10-22-notes.md"))
        assertNull(MemoryFile.diaryDateOf("/diary/notes.md"))
        assertNull(MemoryFile.diaryDateOf("/profile.md"))
    }

    @Test
    fun `both kinds of block get the system-written size limit`() {
        assertEquals(MemoryFile.MAX_BYTES, MemoryFile.limitBytesOf("/diary/2026-10-22-204512.md"))
        assertEquals(MemoryFile.MAX_BYTES, MemoryFile.limitBytesOf("/diary/2026-10-22.md"))
        assertEquals(MemoryFile.MAX_BYTES, MemoryFile.limitBytesOf("/diary/story-0001.md"))
        assertEquals(MemoryFile.MAX_MEMORY_BYTES, MemoryFile.limitBytesOf("/topics/food.md"))
    }

    @Test
    fun `roleplay profile and preferences have no size limit`() {
        // 剧情模式：玩家手写的两个长期设定不设上限
        assertEquals(Int.MAX_VALUE, MemoryFile.limitBytesOf("/profile.md", roleplay = true))
        assertEquals(Int.MAX_VALUE, MemoryFile.limitBytesOf("/preferences.md", roleplay = true))
        // 其余文件不受影响
        assertEquals(MemoryFile.MAX_MEMORY_BYTES, MemoryFile.limitBytesOf("/topics/food.md", roleplay = true))
        assertEquals(MemoryFile.MAX_BYTES, MemoryFile.limitBytesOf("/diary/story-0001.md", roleplay = true))
        // 日常模式照旧
        assertEquals(MemoryFile.MAX_MEMORY_BYTES, MemoryFile.limitBytesOf("/profile.md"))
        assertEquals(MemoryFile.MAX_MEMORY_BYTES, MemoryFile.limitBytesOf("/preferences.md"))
    }

    @Test
    fun `diaries sort right after the pinned files and before topics`() {
        val groups = listOf(
            file("/topics/food.md"),
            file("/diary/story-0003.md"),
            file("/recall.md"),
            file("/preferences.md"),
            file("/profile.md"),
        ).groupByDirectory()

        assertEquals(
            listOf("/", "/diary", "/topics"),
            groups.map { it.first },
        )
        // recall 排在根目录这一组的最后
        assertEquals(listOf("/profile.md", "/preferences.md", "/recall.md"), groups[0].second.map { it.path })
        assertEquals(listOf("/diary/story-0003.md"), groups[1].second.map { it.path })
        assertEquals(listOf("/topics/food.md"), groups[2].second.map { it.path })
    }

    @Test
    fun `digest files are listed newest first like diaries`() {
        val groups = listOf(
            file("/diary/story-0001.md"),
            file("/digest/story-0003.md"),
            file("/digest/story-0001.md"),
            file("/digest/story-0002.md"),
        ).groupByDirectory()

        // 梗概和日记方向一致：最新的在最上面，两栏对得上同一段时间
        assertEquals("/diary", groups.first { it.first == "/diary" }.first)
        assertEquals(
            listOf(
                "/digest/story-0003.md",
                "/digest/story-0002.md",
                "/digest/story-0001.md",
            ),
            groups.first { it.first == "/digest" }.second.map { it.path },
        )
    }

    @Test
    fun `story blocks are listed newest first`() {
        val groups = listOf(
            file("/diary/story-0003.md"),
            file("/diary/story-0001.md"),
            file("/diary/story-0004.md"),
            file("/diary/story-0002.md"),
            file("/topics/food.md"),
        ).groupByDirectory()

        // 界面按编号倒序：越新的越靠上，展开全部时正在上下文里的那几块仍留在顶部
        assertEquals("/diary", groups[0].first)
        assertEquals(
            listOf(
                "/diary/story-0004.md",
                "/diary/story-0003.md",
                "/diary/story-0002.md",
                "/diary/story-0001.md",
            ),
            groups[0].second.map { it.path },
        )
        // 其他目录还是按名字正序
        assertEquals(listOf("/topics/food.md"), groups[1].second.map { it.path })
    }

    @Test
    fun `date-named diaries are listed newest first too`() {
        val groups = listOf(
            file("/diary/2026-10-21-090000.md"),
            file("/diary/2026-10-23-143012.md"),
            file("/diary/2026-10-22.md"),
            file("/diary/2026-10-22-101500.md"),
            file("/topics/food.md"),
        ).groupByDirectory()

        // 日常助手：按日期时间名倒排，同一天里后压出的块排在按天日记前面
        assertEquals(
            listOf(
                "/diary/2026-10-23-143012.md",
                "/diary/2026-10-22-101500.md",
                "/diary/2026-10-22.md",
                "/diary/2026-10-21-090000.md",
            ),
            groups[0].second.map { it.path },
        )
    }
}
