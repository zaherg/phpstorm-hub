package dev.zaher.hub.mcp

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.zaher.hub.coordinator.HubCoordinatorService
import dev.zaher.hub.discovery.AcpDiscoveryService
import dev.zaher.hub.domain.TaskRecord
import dev.zaher.hub.settings.HubProjectSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Minimal 6-tool MCP toolset registered on PhpStorm's bundled com.intellij.mcpServer.
 * Kept compact to stay well under antigravity-acp's eager session/new MCP tool token budget.
 */
class HubMcpToolset internal constructor(
    private val projectTrustChecker: (Project) -> Boolean,
) : McpToolset {
    @Suppress("unused")
    constructor() : this({ project -> TrustedProjects.isProjectTrusted(project) })

    @McpTool
    @McpDescription("Show configured Hub executor profile, installed ACP agents, and current tasks.")
    suspend fun hub_status(): String = runTool {
        val project = currentCoroutineContext().project
        requireTrustedProject(project)
        withContext(Dispatchers.IO) {
            val coordinator = HubCoordinatorService.getInstance(project)
            val cfg = HubProjectSettings.getInstance(project).effectiveConfig()
            val agents = service<AcpDiscoveryService>().discover(cfg.toCustomAgents())

            buildJsonObject {
                put("configuredExecutor", buildJsonObject {
                    put("agentId", cfg.executorAgentId)
                    put("modelId", cfg.executorModelId)
                    put("maxParallel", cfg.maxParallelExecutors)
                    put("isolateWorktrees", cfg.isolateWorktrees)
                })
                put("installedAgents", buildJsonArray {
                    for (a in agents) {
                        add(buildJsonObject {
                            put("id", a.id)
                            put("name", a.displayName)
                            put("canSpawn", a.authMode.canSpawnDirectly)
                            put("defaultModel", a.defaultModel ?: "")
                        })
                    }
                })
                put("tasks", buildJsonArray {
                    for (t in coordinator.listTasks()) add(t.toJson())
                })
            }.toString()
        }
    }

    @McpTool
    @McpDescription("Spawn a background ACP executor in an isolated Git worktree for a scoped task. Returns taskId immediately.")
    suspend fun hub_dispatch_task(
        @McpDescription("Short task title") title: String,
        @McpDescription("Self-contained brief: goal, exact files, requirements, non-goals, and verify commands") instructions: String,
        @McpDescription("Optional short chat or session title used to group related tasks in Hub Executors") sessionTitle: String? = null,
    ): String = runTool {
        val project = currentCoroutineContext().project
        requireTrustedProject(project)
        withContext(Dispatchers.IO) {
            val coordinator = HubCoordinatorService.getInstance(project)
            val rec = coordinator.dispatchTask(
                title = title,
                instructions = instructions,
                sessionTitle = sessionTitle?.trim()?.takeIf { it.isNotEmpty() },
            )
            rec.toJson().toString()
        }
    }

    @McpTool
    @McpDescription("Wait up to 45s for dispatched tasks to complete, fail, or request user approval.")
    suspend fun hub_await_reports(
        @McpDescription("Comma-separated task IDs to wait on") taskIds: String,
        @McpDescription("Wake on first task finished instead of all") anyMode: Boolean = false,
        @McpDescription("Timeout in seconds, 5 to 45, default 35") timeoutSeconds: Int = 35,
    ): String = runTool {
        val project = currentCoroutineContext().project
        requireTrustedProject(project)
        val coordinator = HubCoordinatorService.getInstance(project)
        val ids = taskIds.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val (status, records) = runInterruptible(Dispatchers.IO) {
            coordinator.awaitReports(ids, anyMode = anyMode, timeoutSeconds = timeoutSeconds)
        }
        buildJsonObject {
            put("status", status)
            put("tasks", buildJsonArray {
                for (r in records) add(r.toJson())
            })
        }.toString()
    }

    @McpTool
    @McpDescription("Send review feedback to an existing executor session for revision N+1.")
    suspend fun hub_request_changes(
        @McpDescription("Task ID to revise") taskId: String,
        @McpDescription("Concrete review findings, file paths, and required fixes") feedback: String,
    ): String = runTool {
        val project = currentCoroutineContext().project
        requireTrustedProject(project)
        withContext(Dispatchers.IO) {
            val rec = HubCoordinatorService.getInstance(project).requestChanges(taskId, feedback)
            rec.toJson().toString()
        }
    }

    @McpTool
    @McpDescription("Approve a completed task and stop its executor process while keeping its branch for review or merge.")
    suspend fun hub_approve_task(
        @McpDescription("Task ID to approve") taskId: String,
    ): String = runTool {
        val project = currentCoroutineContext().project
        requireTrustedProject(project)
        withContext(Dispatchers.IO) {
            val rec = HubCoordinatorService.getInstance(project).approveTask(taskId)
            rec.toJson().toString()
        }
    }

    @McpTool
    @McpDescription("Stop all running Hub executors and end the orchestration session.")
    suspend fun hub_finish_session(): String = runTool {
        val project = currentCoroutineContext().project
        requireTrustedProject(project)
        withContext(Dispatchers.IO) {
            val tasks = HubCoordinatorService.getInstance(project).finishSession(resetDispatchBudget = false)
            buildJsonObject {
                put("status", "finished")
                put("tasks", buildJsonArray {
                    for (t in tasks) add(t.toJson())
                })
            }.toString()
        }
    }

    internal fun requireTrustedProject(project: Project) {
        if (!projectTrustChecker(project)) {
            throw SecurityException("Project is not trusted. Trust this project in PhpStorm before running Hub MCP tools.")
        }
    }

    internal suspend fun <T> runTool(block: suspend () -> T): T {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            throw McpExpectedError(e.message ?: "Hub security error")
        } catch (e: IllegalArgumentException) {
            throw McpExpectedError(e.message ?: "Hub error")
        } catch (e: IllegalStateException) {
            throw McpExpectedError(e.message ?: "Hub error")
        }
    }
}

internal const val MAX_MCP_FILES_CHANGED = 200
internal const val MAX_MCP_SUMMARY_CHARS = 8_000
internal const val MAX_MCP_ERROR_CHARS = 4_000
private const val TRUNCATION_SUFFIX = "... [truncated]"

private fun capMcpText(text: String, maxChars: Int): String {
    if (text.length <= maxChars) return text
    val prefixLen = (maxChars - TRUNCATION_SUFFIX.length).coerceAtLeast(0)
    return text.substring(0, prefixLen) + TRUNCATION_SUFFIX
}

internal fun TaskRecord.toJson(): JsonObject = buildJsonObject {
    put("taskId", taskId)
    put("title", title)
    sessionTitle?.let { put("sessionTitle", it) }
    put("state", state.name)
    put("revision", revision)
    put("branchName", branchName)
    put("worktreePath", worktreePath.toString())
    put("agentId", agentId)
    modelId?.let { put("modelId", it) }
    lastCommitHash?.let { put("commitHash", it) }
    val truncatedFiles = filesChanged.size > MAX_MCP_FILES_CHANGED
    val emittedFiles = if (truncatedFiles) filesChanged.take(MAX_MCP_FILES_CHANGED) else filesChanged
    put("filesChanged", buildJsonArray {
        for (f in emittedFiles) add(JsonPrimitive(f))
    })
    if (truncatedFiles) {
        put("filesChangedTruncated", true)
        put("totalFilesChanged", filesChanged.size)
    }
    put("hasUncommittedChanges", hasUncommittedChanges)
    put("worktreeCleaned", worktreeCleaned)
    summary?.let { put("summary", capMcpText(it, MAX_MCP_SUMMARY_CHARS)) }
    errorMessage?.let { put("error", capMcpText(it, MAX_MCP_ERROR_CHARS)) }
    pendingPermission?.let { put("pendingPermission", capMcpText(it.title, 500)) }
}
