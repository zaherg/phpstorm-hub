package dev.zaher.hub.domain

import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.EnvironmentUtil
import java.nio.file.Path
import java.util.concurrent.TimeUnit

sealed interface AgentLaunchSpec {
    val env: Map<String, String>
    fun commandLine(): List<String>

    data class Binary(
        val executable: Path,
        val args: List<String> = emptyList(),
        override val env: Map<String, String> = emptyMap(),
    ) : AgentLaunchSpec {
        override fun commandLine(): List<String> = listOf(executable.toString()) + args
    }

    data class ManagedNodeBin(
        val nodeExecutable: Path,
        val scriptPath: Path,
        val args: List<String> = emptyList(),
        override val env: Map<String, String> = emptyMap(),
    ) : AgentLaunchSpec {
        override fun commandLine(): List<String> =
            listOf(nodeExecutable.toString(), scriptPath.toString()) + args
    }
}

enum class AgentAuthMode {
    MANAGED_EXTERNALLY,
    JETBRAINS_AI,
    AGENT,
    CUSTOM,
    UNKNOWN;

    val canSpawnDirectly: Boolean
        get() = this != JETBRAINS_AI

    companion object {
        fun parse(raw: String?): AgentAuthMode = when (raw?.trim()?.uppercase()) {
            "MANAGED_EXTERNALLY" -> MANAGED_EXTERNALLY
            "JETBRAINS_AI" -> JETBRAINS_AI
            "AGENT" -> AGENT
            "CUSTOM" -> CUSTOM
            else -> UNKNOWN
        }
    }
}

data class CustomAgentEntry(
    val name: String,
    val command: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
)

data class DiscoveredAgent(
    val id: String,
    val displayName: String,
    val version: String?,
    val source: String,
    val authMode: AgentAuthMode,
    val launchSpec: AgentLaunchSpec,
    val defaultModel: String? = null,
    val defaultMode: String? = null,
    val defaultThoughtLevel: String? = null,
)

data class ConfigOptionChoice(
    val value: String,
    val name: String,
    val description: String? = null,
)

data class AcpConfigOption(
    val id: String,
    val name: String,
    val category: String?,
    val currentValue: String?,
    val choices: List<ConfigOptionChoice>,
)

fun List<AcpConfigOption>.findModelOption(): AcpConfigOption? =
    firstOrNull { it.category.equals("model", ignoreCase = true) || it.id.equals("model", ignoreCase = true) }

fun List<AcpConfigOption>.findModeOption(): AcpConfigOption? =
    firstOrNull { it.category.equals("mode", ignoreCase = true) || it.id.equals("mode", ignoreCase = true) }

fun List<AcpConfigOption>.findThoughtLevelOption(): AcpConfigOption? =
    firstOrNull {
        it.category.equals("thought_level", ignoreCase = true) ||
            it.id.equals("thought_level", ignoreCase = true) ||
            it.id.equals("reasoning_effort", ignoreCase = true)
    }

data class AgentProbeResult(
    val agentId: String,
    val configOptions: List<AcpConfigOption>,
    val legacyModels: List<ConfigOptionChoice> = emptyList(),
    val supportsMcpServers: Boolean = false,
) {
    fun modelOption(): AcpConfigOption? = configOptions.findModelOption()
    fun modeOption(): AcpConfigOption? = configOptions.findModeOption()
    fun thoughtLevelOption(): AcpConfigOption? = configOptions.findThoughtLevelOption()

    fun availableModels(): List<ConfigOptionChoice> =
        modelOption()?.choices?.takeIf { it.isNotEmpty() } ?: legacyModels
}

data class ExecutorProfile(
    val agentId: String,
    val modelId: String?,
    val modeId: String?,
    val thoughtLevel: String?,
    val maxParallelExecutors: Int = 2,
)

enum class ApprovalPolicy {
    AUTO_APPROVE_WORKTREE_EDITS,
    PROMPT_ALL,
}

data class WorktreeBootstrapConfig(
    val enabled: Boolean = true,
    val pathsToClone: List<String> = listOf("vendor", ".env", ".env.testing"),
    val customPostCreateCommand: String? = null,
)

data class ChangedFile(
    val path: String,
    val oldPath: String? = null,
    val isUntracked: Boolean = false,
)

enum class TaskState {
    QUEUED,
    RUNNING,
    WAITING_INPUT,
    COMPLETED,
    FAILED,
    APPROVED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == APPROVED || this == CANCELLED

    val isReportable: Boolean
        get() = this == COMPLETED || this == FAILED || this == WAITING_INPUT || this == APPROVED || this == CANCELLED
}

data class PendingPermission(
    val requestId: String,
    val taskId: String,
    val title: String,
    val kind: String?,
    val options: List<PermissionOption>,
    val details: String? = null,
)

data class PermissionOption(
    val optionId: String,
    val name: String,
    val kind: String?,
)

data class TaskRecord(
    val taskId: String,
    val title: String,
    val sessionTitle: String? = null,
    val instructions: String,
    val state: TaskState,
    val revision: Int,
    val branchName: String,
    val baseCommit: String = "HEAD",
    val worktreePath: Path,
    val agentId: String,
    val modelId: String?,
    val acpSessionId: String? = null,
    val lastCommitHash: String? = null,
    val filesChanged: List<String> = emptyList(),
    val changedFiles: List<ChangedFile> = emptyList(),
    val hasUncommittedChanges: Boolean = false,
    val worktreeCleaned: Boolean = false,
    val summary: String? = null,
    val errorMessage: String? = null,
    val pendingPermission: PendingPermission? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
)

object HubRuntimeUtil {
    fun loginEnvironment(): Map<String, String> {
        if (runCatching { ApplicationManager.getApplication() }.getOrNull() != null) {
            runCatching { EnvironmentUtil.getEnvironmentMap() }.getOrNull()?.let { if (it.isNotEmpty()) return it }
        }
        return System.getenv()
    }

    fun loginPath(): String {
        if (runCatching { ApplicationManager.getApplication() }.getOrNull() != null) {
            runCatching { EnvironmentUtil.getValue("PATH") }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return System.getenv("PATH").orEmpty()
    }

    fun terminateProcessTree(process: Process) {
        runCatching {
            val handle = process.toHandle()
            handle.descendants().forEach { child ->
                runCatching { child.destroy() }
            }
            process.destroy()
            if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                handle.descendants().forEach { child ->
                    runCatching { child.destroyForcibly() }
                }
                process.destroyForcibly()
                process.waitFor(500, TimeUnit.MILLISECONDS)
            }
        }
    }
}
