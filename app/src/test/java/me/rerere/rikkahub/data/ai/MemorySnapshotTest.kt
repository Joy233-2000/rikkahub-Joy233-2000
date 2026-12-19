package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.db.entity.MemoryFileEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 立即做梦回滚：快照范围、三种写回情况、钉选不回滚。
 *
 * 只测纯决策部分——拍快照和整份写回都要读写数据库和私有目录，那部分靠实机跑。
 */
class MemorySnapshotTest {
    private val memoryId = "assistant-1"

    private fun file(path: String, content: String, pinned: Boolean = false) =
        MemoryFileEntity(assistantId = memoryId, path = path, content = content, updatedAt = 1L, pinned = pinned)

    private fun snapshot(vararg files: MemorySnapshotFile, unfinished: Boolean = false, touched: List<String> = emptyList()) =
        MemorySnapshot(takenAt = 1000L, files = files.toList(), unfinished = unfinished, touchedPaths = touched)

    private fun snapshotFile(path: String, content: String, updatedAt: Long = 1L) =
        MemorySnapshotFile(path = path, content = content, updatedAt = updatedAt)

    @Test
    fun `the recall index and the diary directory stay out of the snapshot`() {
        assertTrue(isLongTerm("/profile.md"))
        assertTrue(isLongTerm("/preferences.md"))
        assertTrue(isLongTerm("/topics/food.md"))
        // 召回库只追加、结构写不坏，不该跟着回滚
        assertFalse(isLongTerm("/recall.md"))
        // 压缩块只由系统写，做梦只翻状态不改正文
        assertFalse(isLongTerm("/diary/story-0001.md"))
        assertFalse(isLongTerm("/diary/story-0012.md"))
        // 日常助手的日期命名块同样不进快照
        assertFalse(isLongTerm("/diary/2026-12-10.md"))
        assertFalse(isLongTerm("/diary/2026-12-10-143012.md"))
    }

    @Test
    fun `a file the dream created is deleted, never the recall index or a block`() {
        val plan = planRestore(
            memoryId = memoryId,
            snapshot = snapshot(snapshotFile("/profile.md", "old")),
            current = listOf(
                file("/profile.md", "old"),
                file("/topics/new-after-dream.md", "created"),
                file("/recall.md", "- (2026-12-10) 一条"),
                file("/diary/story-0003.md", "块"),
                file("/diary/2026-12-10-143012.md", "日常块"),
            ),
        )

        assertEquals(listOf("/topics/new-after-dream.md"), plan.deletePaths)
        assertEquals(listOf("/profile.md"), plan.upsert.map { it.path })
    }

    @Test
    fun `an edited file goes back to its old text and keeps the pin`() {
        val plan = planRestore(
            memoryId = memoryId,
            snapshot = snapshot(snapshotFile("/preferences.md", "old text", updatedAt = 999L)),
            current = listOf(file("/preferences.md", "rewritten by the dream", pinned = true)),
        )

        val restored = plan.upsert.single()
        assertEquals("old text", restored.content)
        assertEquals(999L, restored.updatedAt)
        // 钉选是用户的操作，回滚不撤它
        assertTrue(restored.pinned)
    }

    @Test
    fun `a file deleted by the dream comes back without a pin`() {
        val plan = planRestore(
            memoryId = memoryId,
            snapshot = snapshot(snapshotFile("/topics/old.md", "still here")),
            current = emptyList(),
        )

        assertEquals(emptyList<String>(), plan.deletePaths)
        val restored = plan.upsert.single()
        assertEquals("/topics/old.md", restored.path)
        assertFalse(restored.pinned)
    }

    @Test
    fun `an empty memory library rolls back to empty`() {
        val plan = planRestore(
            memoryId = memoryId,
            snapshot = snapshot(),
            current = listOf(file("/topics/made-up.md", "x"), file("/recall.md", "- 一条")),
        )

        assertEquals(listOf("/topics/made-up.md"), plan.deletePaths)
        assertTrue(plan.upsert.isEmpty())
    }

    @Test
    fun `the undo entry only shows when the dream touched something or never finished`() {
        assertFalse(snapshot(unfinished = false).isWorthOffering)
        assertTrue(snapshot(unfinished = false, touched = listOf("/profile.md")).isWorthOffering)
        // 跑到一半崩了：明细没有，但快照照样能用，恰恰最该给入口
        assertTrue(snapshot(unfinished = true).isWorthOffering)
        assertEquals(2, snapshot(unfinished = false, touched = listOf("/a.md", "/b.md")).touchedCount)
    }

    @Test
    fun `a finished snapshot stays finished after a round trip`() {
        // unfinished 的默认值是 true，写盘时若被当成默认值省掉，读回来就又变 true，
        // 撤销入口会一直显示「那次没跑完」
        val finished = MemorySnapshot(
            takenAt = 1000L,
            files = listOf(snapshotFile("/profile.md", "old")),
            unfinished = false,
            touchedPaths = listOf("/profile.md"),
        )
        val decoded = snapshotJson.decodeFromString(
            MemorySnapshot.serializer(),
            snapshotJson.encodeToString(MemorySnapshot.serializer(), finished),
        )

        assertFalse(decoded.unfinished)
        assertEquals(listOf("/profile.md"), decoded.touchedPaths)
        assertTrue(decoded.isWorthOffering)
    }
}
