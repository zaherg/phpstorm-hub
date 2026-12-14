package dev.zaher.hub.ui

import dev.zaher.hub.domain.TaskRecord
import dev.zaher.hub.domain.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class TaskListGroupingTest {

    @Test
    fun `groups tasks by sessionTitle ordered by newest activity and falls back to General`() {
        val t1 = sampleTask("t-1", "Check PHPCS", sessionTitle = "Audit redis-cache", createdAt = 100L, updatedAt = 150L)
        val t2 = sampleTask("t-2", "Fix REST auth", sessionTitle = "Audit redis-cache", createdAt = 200L, updatedAt = 500L)
        val t3 = sampleTask("t-3", "Old task", sessionTitle = null, createdAt = 300L, updatedAt = 300L)

        val rows = buildTaskListRows(listOf(t1, t2, t3), rawQuery = "")

        assertEquals(5, rows.size)
        val header1 = rows[0] as TaskListRow.GroupHeader
        assertEquals("Audit redis-cache", header1.displayTitle)
        assertEquals(2, header1.taskCount)
        assertEquals("t-2", (rows[1] as TaskListRow.TaskItem).task.taskId)
        assertEquals("t-1", (rows[2] as TaskListRow.TaskItem).task.taskId)

        val header2 = rows[3] as TaskListRow.GroupHeader
        assertEquals(DEFAULT_SESSION_GROUP, header2.displayTitle)
        assertEquals(1, header2.taskCount)
        assertEquals("t-3", (rows[4] as TaskListRow.TaskItem).task.taskId)
    }

    @Test
    fun `supports multi-token search and auto-expands collapsed groups while searching`() {
        val t1 = sampleTask("t-111", "Check PHPCS", sessionTitle = "Audit redis-cache", state = TaskState.FAILED)
        val t2 = sampleTask("t-222", "Build webpack", sessionTitle = "Frontend cleanup", state = TaskState.COMPLETED)

        // Collapsed when not searching
        val collapsedRows = buildTaskListRows(listOf(t1, t2), rawQuery = "", collapsedGroups = setOf("Audit redis-cache"))
        assertEquals(3, collapsedRows.size)
        assertTrue((collapsedRows.first { it is TaskListRow.GroupHeader && it.groupKey == "Audit redis-cache" } as TaskListRow.GroupHeader).collapsed)

        // Searching by sessionTitle + state expands matching group and hides non-matching groups
        val searchRows = buildTaskListRows(listOf(t1, t2), rawQuery = "redis failed", collapsedGroups = setOf("Audit redis-cache"))
        assertEquals(2, searchRows.size)
        assertEquals("Audit redis-cache", (searchRows[0] as TaskListRow.GroupHeader).displayTitle)
        assertEquals(false, (searchRows[0] as TaskListRow.GroupHeader).collapsed)
        assertEquals("t-111", (searchRows[1] as TaskListRow.TaskItem).task.taskId)

        // Searching by taskId matches directly
        val byId = buildTaskListRows(listOf(t1, t2), rawQuery = "t-222")
        assertEquals(2, byId.size)
        assertEquals("t-222", (byId[1] as TaskListRow.TaskItem).task.taskId)
    }

    @Test
    fun `bounds search summary scanning to first 2000 characters`() {
        val longSummary = "EARLY_NEEDLE " + "x".repeat(3_000) + " LATE_TAIL_NEEDLE"
        val t = sampleTask("t-long", "Long summary task").copy(summary = longSummary)

        assertEquals(2, buildTaskListRows(listOf(t), rawQuery = "early_needle").size)
        assertTrue(buildTaskListRows(listOf(t), rawQuery = "late_tail_needle").isEmpty())
    }

    @Test
    fun `BoundedLogChunkQueue drops oldest chunks above capacity and drains bounded batches`() {
        val queue = BoundedLogChunkQueue(maxBufferedChars = 100)
        queue.offer("A".repeat(60))
        queue.offer("B".repeat(60))
        // 120 > 100 -> oldest chunk ("A"*60) dropped, only "B"*60 retained
        val (batch1, more1) = queue.pollBatch(40)
        assertEquals("B".repeat(40), batch1)
        assertTrue(more1)
        val (batch2, more2) = queue.pollBatch(40)
        assertEquals("B".repeat(20), batch2)
        assertFalse(more2)
        assertTrue(queue.isEmpty())

        // Single oversized chunk keeps only the newest maxBufferedChars tail
        queue.offer("X".repeat(50) + "Y".repeat(100))
        val (tailBatch1, tailMore1) = queue.pollBatch(60)
        assertEquals("Y".repeat(60), tailBatch1)
        assertTrue(tailMore1)
        val (tailBatch2, tailMore2) = queue.pollBatch(60)
        assertEquals("Y".repeat(40), tailBatch2)
        assertFalse(tailMore2)
    }

    private fun sampleTask(
        id: String,
        title: String,
        sessionTitle: String? = null,
        state: TaskState = TaskState.COMPLETED,
        createdAt: Long = 1_000L,
        updatedAt: Long = createdAt,
    ): TaskRecord = TaskRecord(
        taskId = id,
        title = title,
        sessionTitle = sessionTitle,
        instructions = "Do work",
        state = state,
        revision = 1,
        branchName = "hub/$id",
        worktreePath = Path.of("/tmp/$id"),
        agentId = "acp.registry.antigravity-acp",
        modelId = "gemini-4-hydrogen",
        createdAtMs = createdAt,
        updatedAtMs = updatedAt,
    )
}
