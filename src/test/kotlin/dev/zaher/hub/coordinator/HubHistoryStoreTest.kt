package dev.zaher.hub.coordinator

import dev.zaher.hub.domain.AgentAuthMode
import dev.zaher.hub.domain.AgentLaunchSpec
import dev.zaher.hub.domain.ApprovalPolicy
import dev.zaher.hub.domain.ChangedFile
import dev.zaher.hub.domain.DiscoveredAgent
import dev.zaher.hub.domain.ExecutorProfile
import dev.zaher.hub.domain.TaskRecord
import dev.zaher.hub.domain.TaskState
import dev.zaher.hub.domain.WorktreeBootstrapConfig
import dev.zaher.hub.git.HubWorktreeManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions

class HubHistoryStoreTest {

    @Test
    fun `persists and reloads task metadata, sessionTitle, changedFiles, and logs`(@TempDir tmp: Path) {
        val store = HubHistoryStore(tmp.resolve("history"))
        val wt = tmp.resolve("wt-1").also { Files.createDirectories(it) }
        val task = TaskRecord(
            taskId = "t-abc12345",
            title = "Review REST endpoints",
            sessionTitle = "Audit redis-cache edits",
            instructions = "Check class-rest-endpoints.php",
            state = TaskState.COMPLETED,
            revision = 2,
            branchName = "hub/t-abc12345",
            baseCommit = "abc1234",
            worktreePath = wt,
            agentId = "acp.registry.antigravity-acp",
            modelId = "gemini-4-hydrogen",
            lastCommitHash = "def5678",
            filesChanged = listOf("includes/class-rest-endpoints.php"),
            changedFiles = listOf(ChangedFile("includes/class-rest-endpoints.php", oldPath = null, isUntracked = false)),
            hasUncommittedChanges = false,
            worktreeCleaned = false,
            summary = "No critical issues found.",
            createdAtMs = 1_000L,
            updatedAtMs = 2_000L,
        )

        store.saveTasks(listOf(task))
        store.saveLog(task.taskId, "Running phpcs...\nExit code: 0\n")

        val reloaded = store.loadTasks()
        assertEquals(1, reloaded.size)
        val restored = reloaded.single()
        assertEquals(task.taskId, restored.taskId)
        assertEquals("Audit redis-cache edits", restored.sessionTitle)
        assertEquals(TaskState.COMPLETED, restored.state)
        assertEquals(2, restored.revision)
        assertEquals("No critical issues found.", restored.summary)
        assertEquals(listOf("includes/class-rest-endpoints.php"), restored.filesChanged)
        assertEquals("Running phpcs...\nExit code: 0\n", store.loadLog(task.taskId))
    }

    @Test
    fun `coordinator restores persisted tasks and logs across restart and reconciles interrupted runs`(@TempDir tmp: Path) {
        val repo = tmp.resolve("repo")
        Files.createDirectories(repo)
        runGit(repo, "init", "-b", "main")
        runGit(repo, "config", "user.email", "test@example.com")
        runGit(repo, "config", "user.name", "Test")
        Files.writeString(repo.resolve("App.php"), "<?php\n")
        runGit(repo, "add", "App.php")
        runGit(repo, "commit", "-m", "initial")

        val historyDir = tmp.resolve("history")
        val mockScript = tmp.resolve("mock-acp.sh")
        Files.writeString(
            mockScript,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"hist-sess-1","configOptions":[]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"hist-sess-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Persisted executor output"}}}}\n'
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(mockScript, PosixFilePermissions.fromString("rwxr-xr-x"))

        val fakeAgent = DiscoveredAgent(
            id = "acp.registry.mock",
            displayName = "Mock ACP",
            version = "1.0.0",
            source = "Test",
            authMode = AgentAuthMode.MANAGED_EXTERNALLY,
            launchSpec = AgentLaunchSpec.Binary(mockScript),
        )

        fun newCoordinator(): HubCoordinatorService = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(fakeAgent.id, null, null, null, 2),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
            historyStore = HubHistoryStore(historyDir),
        )

        // Session 1: dispatch a task with sessionTitle, finish, and dispose (simulating IDE restart)
        val first = newCoordinator()
        val dispatched = first.dispatchTask(
            title = "Check App.php",
            instructions = "Inspect App.php",
            sessionTitle = "Audit App edits",
        )
        val (status, _) = first.awaitReports(listOf(dispatched.taskId), timeoutSeconds = 15)
        assertEquals("done", status)
        first.dispose()

        // Inject an interrupted RUNNING task whose worktree folder no longer exists
        val store = HubHistoryStore(historyDir)
        val existing = store.loadTasks()
        store.saveTasks(
            existing + TaskRecord(
                taskId = "t-interrupted",
                title = "Interrupted run",
                sessionTitle = "Old chat",
                instructions = "Was running before restart",
                state = TaskState.RUNNING,
                revision = 1,
                branchName = "hub/t-interrupted",
                worktreePath = repo.resolve(".hub-worktrees/t-interrupted"),
                agentId = fakeAgent.id,
                modelId = null,
                createdAtMs = 100L,
                updatedAtMs = 200L,
            ),
        )

        // Session 2: restart coordinator and verify restoration + worktree recognition
        val second = newCoordinator()
        try {
            val restored = second.getTask(dispatched.taskId)
            assertEquals("Audit App edits", restored?.sessionTitle)
            assertEquals(TaskState.COMPLETED, restored?.state)
            assertFalse(restored?.worktreeCleaned ?: true)
            assertTrue(second.getLog(dispatched.taskId).contains("Persisted executor output"))
            // Restored worktree must NOT be reported as an orphan
            assertTrue(second.findOrphanedWorktrees().isEmpty())

            // Interrupted task reconciled to FAILED + worktreeCleaned = true
            val interrupted = second.getTask("t-interrupted")
            assertEquals(TaskState.FAILED, interrupted?.state)
            assertEquals("Interrupted by IDE restart", interrupted?.errorMessage)
            assertTrue(interrupted?.worktreeCleaned ?: false)

            // Cleaning worktree still keeps executor log readable in history
            second.cleanWorktree(dispatched.taskId, deleteBranch = true, forceDeleteBranch = true)
            assertTrue(second.getLog(dispatched.taskId).contains("Persisted executor output"))
        } finally {
            second.dispose()
        }
    }

    @Test
    fun `prunes orphan logs only on first save or when persisted task ids shrink`(@TempDir tmp: Path) {
        val historyDir = tmp.resolve("prune-history")
        val logsDir = historyDir.resolve("logs")
        Files.createDirectories(logsDir)
        val store = HubHistoryStore(historyDir)

        val t1 = sampleTask("t-keep1", tmp, updatedAt = 100L)
        val t2 = sampleTask("t-keep2", tmp, updatedAt = 200L)
        val stray1 = logsDir.resolve("t-stray1.log").also { Files.writeString(it, "old") }
        store.saveLog(t1.taskId, "log1")
        store.saveLog(t2.taskId, "log2")

        // First save prunes stray1.
        store.saveTasks(listOf(t1, t2))
        assertFalse(Files.exists(stray1))
        assertTrue(Files.exists(logsDir.resolve("t-keep1.log")))

        // Saving the same IDs skips directory scanning.
        val stray2 = logsDir.resolve("t-stray2.log").also { Files.writeString(it, "extra") }
        store.saveTasks(listOf(t1, t2))
        assertTrue(Files.exists(stray2), "Expected unchanged task ID set to skip redundant log directory scan")

        // Dropping t1 triggers pruning of both t1.log and stray2.
        store.saveTasks(listOf(t2))
        assertFalse(Files.exists(logsDir.resolve("t-keep1.log")))
        assertFalse(Files.exists(stray2))
        assertTrue(Files.exists(logsDir.resolve("t-keep2.log")))
    }

    @Test
    fun `getCachedLog avoids disk read before getLog, dispose skips untouched logs, and in-memory tasks stay bounded at 50`(@TempDir tmp: Path) {
        val repo = tmp.resolve("evict-repo")
        Files.createDirectories(repo)
        runGit(repo, "init", "-b", "main")
        runGit(repo, "config", "user.email", "test@example.com")
        runGit(repo, "config", "user.name", "Test")
        Files.writeString(repo.resolve("App.php"), "<?php\n")
        runGit(repo, "add", "App.php")
        runGit(repo, "commit", "-m", "initial")

        val historyDir = tmp.resolve("evict-history")
        val store = HubHistoryStore(historyDir)
        val seedTasks = (1..50).map { i ->
            sampleTask(
                taskId = "t-seed-$i",
                tmp = tmp,
                state = TaskState.APPROVED,
                worktreeCleaned = true,
                createdAt = i.toLong() * 10L,
                updatedAt = i.toLong() * 10L,
            )
        }
        store.saveTasks(seedTasks)
        store.saveLog("t-seed-50", "Persisted untouched log")
        val untouchedLogPath = historyDir.resolve("logs/t-seed-50.log")
        val oldTime = FileTime.fromMillis(1_700_000_000_000L)
        Files.setLastModifiedTime(untouchedLogPath, oldTime)

        val bigSummary = "S".repeat(30_000)
        val mockScript = tmp.resolve("mock-big-summary.sh")
        Files.writeString(
            mockScript,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"big-sess","configOptions":[]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"big-sess","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"%s"}}}}\n' "$bigSummary"
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(mockScript, PosixFilePermissions.fromString("rwxr-xr-x"))
        val fakeAgent = DiscoveredAgent(
            id = "acp.registry.big",
            displayName = "Big ACP",
            version = "1.0.0",
            source = "Test",
            authMode = AgentAuthMode.MANAGED_EXTERNALLY,
            launchSpec = AgentLaunchSpec.Binary(mockScript),
        )

        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(fakeAgent.id, null, null, null, 2),
                    WorktreeBootstrapConfig(enabled = false, pathsToClone = emptyList()),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
            historyStore = store,
        )

        try {
            // Unloaded persisted log must return null from getCachedLog until loaded via getLog.
            assertNull(coordinator.getCachedLog("t-seed-50"))
            assertEquals("Persisted untouched log", coordinator.getLog("t-seed-50"))
            assertEquals("Persisted untouched log", coordinator.getCachedLog("t-seed-50"))

            val dispatched = coordinator.dispatchTask("Big summary task", "Emit large text")
            val (status, reports) = coordinator.awaitReports(listOf(dispatched.taskId), timeoutSeconds = 15)
            assertEquals("done", status)
            val completed = reports.single()
            assertEquals(20_000, completed.summary?.length)

            // Evicted oldest terminal task to keep total bounded at 50.
            assertEquals(50, coordinator.listTasks().size)
            assertNull(coordinator.getTask("t-seed-1"))
            assertTrue(coordinator.getTask(dispatched.taskId) != null)
        } finally {
            coordinator.dispose()
        }

        // dispose() must not rewrite the untouched log file that was only read into cache.
        assertEquals(oldTime, Files.getLastModifiedTime(untouchedLogPath))
    }

    @Test
    fun `failed tasks json write does not prune logs referenced by previous snapshot`(@TempDir tmp: Path) {
        val historyDir = tmp.resolve("failed-write-history")
        val store = HubHistoryStore(historyDir)
        val t1 = sampleTask("t-keep", tmp, createdAt = 100L)
        store.saveTasks(listOf(t1))
        store.saveLog(t1.taskId, "important log output")
        assertTrue(Files.isRegularFile(historyDir.resolve("logs/t-keep.log")))

        // Replace tasks.json with a non-empty directory so atomic replacement fails reliably across platforms
        val tasksFile = historyDir.resolve("tasks.json")
        Files.delete(tasksFile)
        Files.createDirectories(tasksFile)
        Files.writeString(tasksFile.resolve("blocker"), "occupied")

        val t2 = sampleTask("t-new", tmp, createdAt = 200L)
        store.saveTasks(listOf(t2))

        assertTrue(
            Files.isRegularFile(historyDir.resolve("logs/t-keep.log")),
            "Expected t-keep.log not to be pruned after tasks.json write failed",
        )
        assertEquals("important log output", store.loadLog(t1.taskId))
    }

    private fun sampleTask(
        taskId: String,
        tmp: Path,
        state: TaskState = TaskState.COMPLETED,
        worktreeCleaned: Boolean = true,
        createdAt: Long = 100L,
        updatedAt: Long = createdAt,
    ): TaskRecord = TaskRecord(
        taskId = taskId,
        title = "Task $taskId",
        instructions = "Work",
        state = state,
        revision = 1,
        branchName = "hub/$taskId",
        worktreePath = tmp.resolve(taskId),
        agentId = "acp.registry.mock",
        modelId = null,
        worktreeCleaned = worktreeCleaned,
        createdAtMs = createdAt,
        updatedAtMs = updatedAt,
    )

    private fun runGit(cwd: Path, vararg args: String) {
        val proc = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        check(proc.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
    }
}
