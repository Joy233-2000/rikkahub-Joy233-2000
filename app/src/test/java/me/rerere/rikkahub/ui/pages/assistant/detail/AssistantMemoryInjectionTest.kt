package me.rerere.rikkahub.ui.pages.assistant.detail

import java.time.LocalDate
import java.time.ZoneId
import me.rerere.rikkahub.data.ai.MemoryBlock
import me.rerere.rikkahub.data.model.MemoryFile
import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantMemoryInjectionTest {

    private fun block(name: String, day: LocalDate): MemoryBlock {
        val from = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val file = MemoryFile(
            "/diary/$name.md",
            "---\nname: $name\nstatus: digested\nfromMs: $from\ntoMs: ${from + 3_600_000}\n---\n正文",
            updatedAt = 0,
        )
        return MemoryBlock.parse(file)!!
    }

    @Test
    fun `story blocks are labelled by story name, not by real date`() {
        val blocks = listOf(
            block("story-0003", LocalDate.of(2026, 12, 20)),
            block("story-0002", LocalDate.of(2026, 12, 19)),
        )

        assertEquals("story-0002、story-0003", injectionBlockLabels(blocks, roleplay = true))
    }

    @Test
    fun `daily blocks keep being labelled by their dates`() {
        val blocks = listOf(
            block("story-0002", LocalDate.of(2026, 12, 19)),
            block("story-0003", LocalDate.of(2026, 12, 20)),
        )

        assertEquals("12-19、12-20", injectionBlockLabels(blocks, roleplay = false))
    }
}
