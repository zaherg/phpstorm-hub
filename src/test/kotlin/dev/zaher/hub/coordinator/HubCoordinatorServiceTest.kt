package dev.zaher.hub.coordinator

import dev.zaher.hub.domain.AgentAuthMode
import dev.zaher.hub.domain.AgentLaunchSpec
import dev.zaher.hub.domain.ApprovalPolicy
import dev.zaher.hub.domain.DiscoveredAgent
import dev.zaher.hub.domain.ExecutorProfile
import dev.zaher.hub.domain.PendingPermission
import dev.zaher.hub.domain.PermissionOption
import dev.zaher.hub.domain.TaskState
import dev.zaher.hub.domain.WorktreeBootstrapConfig
import dev.zaher.hub.git.HubWorktreeManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HubCoordinatorServiceTest {
    @Test
    fun `dispatches task in isolated worktree, runs revision on same ACP session, and approves cleanly`(@TempDir tmp: Path) {
        val repo = tmp.resolve("repo")
        Files.createDirectories(repo)
        runGit(repo, "init", "-b", "main")
        runGit(repo, "config", "user.email", "test@example.com")
        runGit(repo, "config", "user.name", "Test")
        Files.writeString(repo.resolve(".gitignore"), "vendor/\n.env\n")
        Files.writeString(repo.resolve("App.php"), "<?php // v0\n")
        runGit(repo, "add", ".gitignore", "App.php")
        runGit(repo, "commit", "-m", "initial")

        Files.createDirectories(repo.resolve("vendor"))
        Files.writeString(repo.resolve("vendor/autoload.php"), "<?php\n")
        Files.writeString(repo.resolve(".env"), "APP_ENV=local\n")

        val mockAgentScript = tmp.resolve("mock-exec.sh")
        Files.writeString(
            mockAgentScript,
            """
            #!/bin/sh
            turn=0
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"live-sess-1","configOptions":[{"id":"model","name":"Model","category":"model","currentValue":"m1","options":[{"value":"m1","name":"M1"}]}]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/set_config_option"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"configOptions":[{"id":"model","name":"Model","category":"model","currentValue":"m1","options":[{"value":"m1","name":"M1"}]}]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  turn=${'$'}((turn + 1))
                  printf '<?php // turn %s\n' "${'$'}turn" > App.php
                  printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"live-sess-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Completed turn %s"}}}}\n' "${'$'}turn"
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(mockAgentScript, PosixFilePermissions.fromString("rwxr-xr-x"))

        val fakeAgent = DiscoveredAgent(
            id = "acp.registry.mock",
            displayName = "Mock ACP",
            version = "1.0.0",
            source = "Test",
            authMode = AgentAuthMode.MANAGED_EXTERNALLY,
            launchSpec = AgentLaunchSpec.Binary(mockAgentScript),
            defaultModel = "m1",
        )

        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(agentId = fakeAgent.id, modelId = "m1", modeId = null, thoughtLevel = null, maxParallelExecutors = 2),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = listOf("vendor", ".env")),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
        )

        try {
            val dispatched = coordinator.dispatchTask("Update App.php", "Change App.php comment")
            val (status1, reports1) = coordinator.awaitReports(listOf(dispatched.taskId), timeoutSeconds = 15)
            assertEquals("done", status1)
            val completed1 = reports1.single()
            assertEquals(TaskState.COMPLETED, completed1.state)
            assertEquals(1, completed1.revision)
            assertEquals("live-sess-1", completed1.acpSessionId)
            assertEquals("Completed turn 1", completed1.summary)
            assertTrue("App.php" in completed1.filesChanged)
            assertTrue(Files.isRegularFile(completed1.worktreePath.resolve("vendor/autoload.php")))
            assertEquals("<?php // v0\n", Files.readString(repo.resolve("App.php")))

            // Revision reuses the exact same live ACP sessionId
            coordinator.requestChanges(dispatched.taskId, "Bump to turn 2")
            val (status2, reports2) = coordinator.awaitReports(listOf(dispatched.taskId), timeoutSeconds = 15)
            assertEquals("done", status2)
            val completed2 = reports2.single()
            assertEquals(TaskState.COMPLETED, completed2.state)
            assertEquals(2, completed2.revision)
            assertEquals("live-sess-1", completed2.acpSessionId)
            assertEquals("Completed turn 2", completed2.summary)

            // Approve closes executor process and marks APPROVED
            val approved = coordinator.approveTask(dispatched.taskId)
            assertEquals(TaskState.APPROVED, approved.state)

            // Clean worktree removes the isolated folder
            coordinator.cleanWorktree(dispatched.taskId)
            assertFalse(Files.exists(completed2.worktreePath))
        } finally {
            coordinator.dispose()
        }
    }

    @Test
    fun `cancelling a running task keeps state CANCELLED instead of racing to FAILED`(@TempDir tmp: Path) {
        val repo = initSimpleRepo(tmp.resolve("cancel-repo"))
        val slowScript = writeSlowMockScript(tmp.resolve("slow-acp.sh"))
        val fakeAgent = createFakeAgent("acp.registry.slow", "Slow ACP", slowScript)

        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(agentId = fakeAgent.id, modelId = null, modeId = null, thoughtLevel = null, maxParallelExecutors = 2),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
        )

        try {
            val task = coordinator.dispatchTask("Slow task", "Sleep forever")
            waitUntil(5_000) { coordinator.getTask(task.taskId)?.acpSessionId != null }
            val cancelled = coordinator.cancelTask(task.taskId)
            assertEquals(TaskState.CANCELLED, cancelled?.state)
            Thread.sleep(250)
            assertEquals(TaskState.CANCELLED, coordinator.getTask(task.taskId)?.state)
            coordinator.cleanWorktree(task.taskId)
        } finally {
            coordinator.dispose()
        }
    }

    @Test
    fun `concurrency cap is enforced when maxParallelExecutors changes mid-flight`(@TempDir tmp: Path) {
        val repo = initSimpleRepo(tmp.resolve("concurrency-repo"))
        val activeDir = tmp.resolve("active")
        val releaseDir = tmp.resolve("release")
        Files.createDirectories(activeDir)
        Files.createDirectories(releaseDir)

        val gatedScript = tmp.resolve("gated-acp.sh")
        Files.writeString(
            gatedScript,
            """
            #!/bin/sh
            task_dir=${'$'}(basename "${'$'}(pwd)")
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"sess-%s","configOptions":[]}}\n' "${'$'}id" "${'$'}task_dir"
                  ;;
                *'"method":"session/prompt"'*)
                  touch "$activeDir/${'$'}task_dir"
                  while [ ! -f "$releaseDir/${'$'}task_dir" ]; do
                    sleep 0.02
                  done
                  rm -f "$activeDir/${'$'}task_dir"
                  printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess-%s","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Done %s"}}}}\n' "${'$'}task_dir" "${'$'}task_dir"
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(gatedScript, PosixFilePermissions.fromString("rwxr-xr-x"))

        val fakeAgent = createFakeAgent("acp.registry.gated", "Gated ACP", gatedScript)
        val maxParallel = AtomicInteger(2)

        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(
                        agentId = fakeAgent.id,
                        modelId = null,
                        modeId = null,
                        thoughtLevel = null,
                        maxParallelExecutors = maxParallel.get(),
                    ),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
        )

        try {
            val t1 = coordinator.dispatchTask("Task 1", "Run task 1")
            val t2 = coordinator.dispatchTask("Task 2", "Run task 2")

            assertTrue(waitUntil(10_000) { Files.exists(activeDir.resolve(t1.taskId)) && Files.exists(activeDir.resolve(t2.taskId)) })

            // Lower concurrency limit mid-flight from 2 -> 1 before dispatching t3
            maxParallel.set(1)
            val t3 = coordinator.dispatchTask("Task 3", "Run task 3")

            Thread.sleep(200)
            assertFalse(Files.exists(activeDir.resolve(t3.taskId)))
            assertEquals(TaskState.QUEUED, coordinator.getTask(t3.taskId)?.state)

            // Release t1 only: t2 is still running (activeWorkers == 1 >= configuredMaxParallel == 1), so t3 must stay queued
            Files.writeString(releaseDir.resolve(t1.taskId), "go")
            val (st1, rep1) = coordinator.awaitReports(listOf(t1.taskId), timeoutSeconds = 10)
            assertEquals("done", st1)
            assertEquals(TaskState.COMPLETED, rep1.single().state)

            Thread.sleep(300)
            assertFalse(
                Files.exists(activeDir.resolve(t3.taskId)),
                "Task 3 must not be admitted while Task 2 still occupies the single allowed worker slot",
            )
            assertEquals(TaskState.QUEUED, coordinator.getTask(t3.taskId)?.state)

            // Release t2: activeWorkers drops to 0, so t3 should now start and complete
            Files.writeString(releaseDir.resolve(t2.taskId), "go")
            val (st2, rep2) = coordinator.awaitReports(listOf(t2.taskId), timeoutSeconds = 10)
            assertEquals("done", st2)
            assertEquals(TaskState.COMPLETED, rep2.single().state)

            assertTrue(waitUntil(10_000) { Files.exists(activeDir.resolve(t3.taskId)) })
            Files.writeString(releaseDir.resolve(t3.taskId), "go")
            val (st3, rep3) = coordinator.awaitReports(listOf(t3.taskId), timeoutSeconds = 10)
            assertEquals("done", st3)
            assertEquals(TaskState.COMPLETED, rep3.single().state)
        } finally {
            coordinator.dispose()
        }
    }

    @Test
    fun `requestChanges after FAILED task closes dead session and respawns cleanly`(@TempDir tmp: Path) {
        val repo = initSimpleRepo(tmp.resolve("failed-respawn-repo"))
        val counterFile = tmp.resolve("spawn-count.txt")
        val flakyScript = tmp.resolve("flaky-acp.sh")
        Files.writeString(
            flakyScript,
            """
            #!/bin/sh
            count=0
            if [ -f "$counterFile" ]; then
              count=${'$'}(cat "$counterFile")
            fi
            count=${'$'}((count + 1))
            printf '%s' "${'$'}count" > "$counterFile"
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"flaky-sess-%s","configOptions":[]}}\n' "${'$'}id" "${'$'}count"
                  ;;
                *'"method":"session/prompt"'*)
                  if [ "${'$'}count" -eq 1 ]; then
                    printf '<?php // partial edit before crash\n' > App.php
                    exit 1
                  fi
                  printf '<?php // recovered turn 2\n' > App.php
                  printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"flaky-sess-%s","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Recovered on respawn"}}}}\n' "${'$'}count"
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(flakyScript, PosixFilePermissions.fromString("rwxr-xr-x"))

        val fakeAgent = createFakeAgent("acp.registry.flaky", "Flaky ACP", flakyScript)

        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(agentId = fakeAgent.id, modelId = null, modeId = null, thoughtLevel = null, maxParallelExecutors = 2),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
        )

        try {
            val dispatched = coordinator.dispatchTask("Flaky task", "Edit App.php")
            val (status1, reports1) = coordinator.awaitReports(listOf(dispatched.taskId), timeoutSeconds = 15)
            assertEquals("done", status1)
            val failed = reports1.single()
            assertEquals(TaskState.FAILED, failed.state)
            assertEquals("flaky-sess-1", failed.acpSessionId)
            assertTrue("App.php" in failed.filesChanged, "Expected partial git summary to capture App.php on FAILED task")

            val queued = coordinator.requestChanges(dispatched.taskId, "Recover and complete the edit")
            assertEquals(TaskState.QUEUED, queued.state)

            val (status2, reports2) = coordinator.awaitReports(listOf(dispatched.taskId), timeoutSeconds = 15)
            assertEquals("done", status2)
            val recovered = reports2.single()
            assertEquals(TaskState.COMPLETED, recovered.state)
            assertEquals(2, recovered.revision)
            assertEquals("flaky-sess-2", recovered.acpSessionId)
            assertEquals("Recovered on respawn", recovered.summary)
            assertTrue("App.php" in recovered.filesChanged)
        } finally {
            coordinator.dispose()
        }
    }

    @Test
    fun `cancelTask does not overwrite terminal APPROVED state`(@TempDir tmp: Path) {
        val repo = initSimpleRepo(tmp.resolve("approve-cancel-repo"))
        val fastScript = tmp.resolve("fast-acp.sh")
        Files.writeString(
            fastScript,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"fast-sess-1","configOptions":[]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"fast-sess-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"All done"}}}}\n'
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(fastScript, PosixFilePermissions.fromString("rwxr-xr-x"))
        val fakeAgent = createFakeAgent("acp.registry.fast", "Fast ACP", fastScript)

        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(agentId = fakeAgent.id, modelId = null, modeId = null, thoughtLevel = null, maxParallelExecutors = 2),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
        )

        try {
            val task = coordinator.dispatchTask("Quick task", "Do something quick")
            val (status, reports) = coordinator.awaitReports(listOf(task.taskId), timeoutSeconds = 15)
            assertEquals("done", status)
            assertEquals(TaskState.COMPLETED, reports.single().state)

            val approved = coordinator.approveTask(task.taskId)
            assertEquals(TaskState.APPROVED, approved.state)

            val afterCancel = coordinator.cancelTask(task.taskId)
            assertEquals(TaskState.APPROVED, afterCancel?.state)
            assertEquals(TaskState.APPROVED, coordinator.getTask(task.taskId)?.state)
        } finally {
            coordinator.dispose()
        }
    }

    @Test
    fun `concurrent awaitUserPermission calls queue cleanly and resolvePermission unblocks both in order`(@TempDir tmp: Path) {
        val repo = initSimpleRepo(tmp.resolve("perm-queue-repo"))
        val slowScript = writeSlowMockScript(tmp.resolve("perm-slow-acp.sh"))
        val fakeAgent = createFakeAgent("acp.registry.slow", "Slow ACP", slowScript)

        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(agentId = fakeAgent.id, modelId = null, modeId = null, thoughtLevel = null, maxParallelExecutors = 2),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
                    ApprovalPolicy.PROMPT_ALL,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
        )

        try {
            val task = coordinator.dispatchTask("Perm queue task", "Run with permissions")
            assertTrue(waitUntil(10_000) { coordinator.getTask(task.taskId)?.acpSessionId != null })

            val perm1 = PendingPermission(
                requestId = "req-1",
                taskId = task.taskId,
                title = "Allow step 1",
                kind = "execute",
                options = listOf(PermissionOption("allow-1", "Allow 1", "allow_once")),
            )
            val perm2 = PendingPermission(
                requestId = "req-2",
                taskId = task.taskId,
                title = "Allow step 2",
                kind = "execute",
                options = listOf(PermissionOption("allow-2", "Allow 2", "allow_once")),
            )

            val f1 = CompletableFuture.supplyAsync { coordinator.awaitUserPermission(task.taskId, perm1) }
            assertTrue(
                waitUntil(5_000) {
                    val rec = coordinator.getTask(task.taskId)
                    rec?.state == TaskState.WAITING_INPUT && rec.pendingPermission?.requestId == "req-1"
                },
            )

            val f2 = CompletableFuture.supplyAsync { coordinator.awaitUserPermission(task.taskId, perm2) }
            assertTrue(waitUntil(5_000) { coordinator.getLog(task.taskId).contains("Allow step 2") })

            // Queue head must remain perm1 until resolved
            assertEquals("req-1", coordinator.getTask(task.taskId)?.pendingPermission?.requestId)

            coordinator.resolvePermission(task.taskId, "allow-1")
            assertEquals("allow-1", f1.get(5, TimeUnit.SECONDS))
            assertFalse(f2.isDone)

            // Task must stay WAITING_INPUT and advance head to perm2
            val midState = coordinator.getTask(task.taskId)
            assertEquals(TaskState.WAITING_INPUT, midState?.state)
            assertEquals("req-2", midState?.pendingPermission?.requestId)

            coordinator.resolvePermission(task.taskId, "allow-2")
            assertEquals("allow-2", f2.get(5, TimeUnit.SECONDS))

            val resumed = coordinator.getTask(task.taskId)
            assertEquals(TaskState.RUNNING, resumed?.state)
            assertNull(resumed?.pendingPermission)
        } finally {
            coordinator.dispose()
        }
    }

    @Test
    fun `dispose unblocks waiting awaitReports immediately`(@TempDir tmp: Path) {
        val repo = initSimpleRepo(tmp.resolve("dispose-repo"))
        val slowScript = writeSlowMockScript(tmp.resolve("dispose-slow-acp.sh"))
        val fakeAgent = createFakeAgent("acp.registry.slow", "Slow ACP", slowScript)

        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(agentId = fakeAgent.id, modelId = null, modeId = null, thoughtLevel = null, maxParallelExecutors = 2),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
        )

        val task = coordinator.dispatchTask("Long task", "Block until disposed")
        assertTrue(waitUntil(10_000) { coordinator.getTask(task.taskId)?.acpSessionId != null })

        val awaitFuture = CompletableFuture.supplyAsync {
            coordinator.awaitReports(listOf(task.taskId), timeoutSeconds = 30)
        }
        Thread.sleep(150)

        val startNanos = System.nanoTime()
        coordinator.dispose()

        val (status, _) = awaitFuture.get(3, TimeUnit.SECONDS)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertEquals("disposed", status)
        assertTrue(elapsedMs < 3_000, "Expected dispose() to unblock awaitReports immediately, took ${elapsedMs}ms")

        assertThrows(IllegalStateException::class.java) {
            coordinator.dispatchTask("Post-dispose task", "Should be rejected")
        }
    }

    @Test
    fun `blocks automatic requestChanges on 429 rate-limit failures`(@TempDir tmp: Path) {
        val repo = initSimpleRepo(tmp.resolve("rate-limit-repo"))
        val rateLimitScript = tmp.resolve("rate-limit-acp.sh")
        Files.writeString(
            rateLimitScript,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"rl-1","configOptions":[]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"error":{"code":-32000,"message":"HTTP 429 rate limit exceeded"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(rateLimitScript, PosixFilePermissions.fromString("rwxr-xr-x"))

        val fakeAgent = createFakeAgent("acp.registry.rl", "RL ACP", rateLimitScript)
        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(agentId = fakeAgent.id, modelId = null, modeId = null, thoughtLevel = null, maxParallelExecutors = 2),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
        )

        try {
            val task = coordinator.dispatchTask("Rate-limited task", "Do work")
            val (status, reports) = coordinator.awaitReports(listOf(task.taskId), timeoutSeconds = 10)
            assertEquals("done", status)
            assertEquals(TaskState.FAILED, reports.single().state)

            assertThrows(IllegalStateException::class.java) {
                coordinator.requestChanges(task.taskId, "Try again")
            }
            coordinator.cleanWorktree(task.taskId)
        } finally {
            coordinator.dispose()
        }
    }

    @Test
    fun `blocks orphan discovery and git operations when project is not trusted`(@TempDir tmp: Path) {
        val repo = initSimpleRepo(tmp.resolve("untrusted-repo"))
        val orphanDir = repo.resolve(HubWorktreeManager.WORKTREES_DIR_NAME).resolve("t-orphan1")
        Files.createDirectories(orphanDir)
        Files.writeString(
            orphanDir.resolve(HubWorktreeManager.MARKER_FILE_NAME),
            """{"taskId":"t-orphan1","branchName":"hub/t-orphan1","createdAtMs":1}""",
        )

        val script = writeSlowMockScript(tmp.resolve("untrusted-mock.sh"))
        val fakeAgent = createFakeAgent("acp.registry.untrusted", "Untrusted Mock", script)
        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(agentId = fakeAgent.id, modelId = null, modeId = null, thoughtLevel = null, maxParallelExecutors = 1),
                    WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
                    ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
            projectTrustChecker = { false },
        )

        try {
            assertTrue(coordinator.findOrphanedWorktrees().isEmpty())
            assertFalse(coordinator.hasUnmergedCommits("t-orphan1"))
            assertThrows(SecurityException::class.java) {
                coordinator.cleanAllOrphanWorktrees()
            }
            assertThrows(SecurityException::class.java) {
                coordinator.mergeTaskBranch("t-orphan1")
            }
            assertThrows(SecurityException::class.java) {
                coordinator.cleanWorktree("t-orphan1")
            }
            assertTrue(Files.isDirectory(orphanDir))
        } finally {
            coordinator.dispose()
        }
    }

    @Test
    fun `resolvePermission ignores mismatched requestId so stale clicks cannot approve queued requests`(@TempDir tmp: Path) {
        val repo = initSimpleRepo(tmp.resolve("perm-race-repo"))
        val script = writeSlowMockScript(tmp.resolve("perm-race.sh"))
        val fakeAgent = createFakeAgent("acp.registry.perm", "Perm Mock", script)
        val coordinator = HubCoordinatorService(
            project = null,
            repoRootProvider = { repo },
            configProvider = {
                Triple(
                    ExecutorProfile(agentId = fakeAgent.id, modelId = null, modeId = null, thoughtLevel = null, maxParallelExecutors = 1),
                    WorktreeBootstrapConfig(enabled = false, pathsToClone = emptyList()),
                    ApprovalPolicy.PROMPT_ALL,
                )
            },
            agentResolver = { fakeAgent },
            worktreeManager = HubWorktreeManager(notifyVfs = false),
        )

        try {
            val task = coordinator.dispatchTask("Perm race", "Test permission queue")
            assertTrue(waitUntil(5000) { coordinator.getTask(task.taskId)?.state == TaskState.RUNNING })

            val perm1 = PendingPermission(
                requestId = "req-1",
                taskId = task.taskId,
                title = "First command",
                kind = "execute",
                options = listOf(PermissionOption("allow", "Allow", "allow_once")),
            )
            val perm2 = PendingPermission(
                requestId = "req-2",
                taskId = task.taskId,
                title = "Second dangerous command",
                kind = "execute",
                options = listOf(PermissionOption("allow", "Allow", "allow_once")),
            )
            val f1 = CompletableFuture.supplyAsync { coordinator.awaitUserPermission(task.taskId, perm1) }
            assertTrue(waitUntil(3000) { coordinator.getTask(task.taskId)?.pendingPermission?.requestId == "req-1" })
            val f2 = CompletableFuture.supplyAsync { coordinator.awaitUserPermission(task.taskId, perm2) }
            Thread.sleep(100)

            // Resolve req-1 once, then simulate a stale double-click still referencing req-1
            coordinator.resolvePermission(task.taskId, "allow", expectedRequestId = "req-1")
            assertEquals("allow", f1.get(3, TimeUnit.SECONDS))
            assertTrue(waitUntil(3000) { coordinator.getTask(task.taskId)?.pendingPermission?.requestId == "req-2" })

            coordinator.resolvePermission(task.taskId, "allow", expectedRequestId = "req-1")
            assertFalse(f2.isDone)
            assertEquals("req-2", coordinator.getTask(task.taskId)?.pendingPermission?.requestId)

            // Resolving with the matching req-2 succeeds
            coordinator.resolvePermission(task.taskId, null, expectedRequestId = "req-2")
            assertNull(f2.get(3, TimeUnit.SECONDS))
        } finally {
            coordinator.dispose()
        }
    }

    private fun initSimpleRepo(repo: Path): Path {
        Files.createDirectories(repo)
        runGit(repo, "init", "-b", "main")
        runGit(repo, "config", "user.email", "test@example.com")
        runGit(repo, "config", "user.name", "Test")
        Files.writeString(repo.resolve("App.php"), "<?php // base\n")
        runGit(repo, "add", "App.php")
        runGit(repo, "commit", "-m", "init")
        return repo
    }

    private fun writeSlowMockScript(path: Path): Path {
        Files.writeString(
            path,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"slow-1","configOptions":[]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  sleep 30
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }

    private fun createFakeAgent(id: String, name: String, script: Path): DiscoveredAgent =
        DiscoveredAgent(
            id = id,
            displayName = name,
            version = "1.0.0",
            source = "Test",
            authMode = AgentAuthMode.MANAGED_EXTERNALLY,
            launchSpec = AgentLaunchSpec.Binary(script),
        )

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(25)
        }
        return predicate()
    }

    private fun runGit(cwd: Path, vararg args: String) {
        val proc = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        check(proc.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
    }
}
