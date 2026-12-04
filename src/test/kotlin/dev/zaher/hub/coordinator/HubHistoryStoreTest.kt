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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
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

    private fun runGit(cwd: Path, vararg args: String) {
        val proc = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        check(proc.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
    }
}
