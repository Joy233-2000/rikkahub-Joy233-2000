package me.rerere.rikkahub.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryFileDiaryTest {
    private fun file(path: String) = MemoryFile(path = path, content = "- x\n", updatedAt = 0)

    @Test
    fun `a block path round trips through its sequence`() {
        assertEquals("story-0001", MemoryFile.blockNameOf(1))
        assertEquals("story-0012", MemoryFile.blockNameOf(12))
        assertEquals("story-10000", MemoryFile.blockNameOf(10000))

        assertEquals("/diary/story-0001.md", MemoryFile.blockPathOf("story-0001"))
        assertEquals(1, MemoryFile.diarySequenceOf(MemoryFile.blockPathOf("story-0001")))
        assertEquals(1, MemoryFile.blockSequenceOf("story-0001"))
    }

    @Test
    fun `only numbered story files under the diary directory are blocks`() {
        assertTrue(file("/diary/story-0001.md").isDiary)
        assertTrue(file("/diary/story-10000.md").isDiary)
        assertFalse(file("/profile.md").isDiary)
        assertFalse(file("/topics/story-0001.md").isDiary)
        assertFalse(file("/diary/notes.md").isDiary)
        // 旧的日期命名不再认
        assertFalse(file("/diary/2026-10-22.md").isDiary)
        assertFalse(file("/diary/2026-10-22-204512.md").isDiary)
        assertFalse(file("/diary").isDiary)
    }

    @Test
    fun `a path that is not a block has no sequence`() {
        assertNull(MemoryFile.diarySequenceOf("/profile.md"))
        assertNull(MemoryFile.diarySequenceOf("/diary/notes.md"))
        assertNull(MemoryFile.diarySequenceOf("/diary/story-001.txt"))
        assertNull(MemoryFile.diarySequenceOf("/diary/story-1.md"))
        assertNull(MemoryFile.diarySequenceOf("/diary/2026-10-22.md"))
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
    fun `diary blocks are listed newest first`() {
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
}
