package dev.zaher.hub.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.zaher.hub.domain.ApprovalPolicy
import dev.zaher.hub.domain.CustomAgentEntry
import dev.zaher.hub.domain.ExecutorProfile
import dev.zaher.hub.domain.WorktreeBootstrapConfig

data class HubConfigData(
    var executorAgentId: String = "",
    var executorModelId: String = "",
    var executorModeId: String = "",
    var executorThoughtLevel: String = "",
    var maxParallelExecutors: Int = 2,
    var isolateWorktrees: Boolean = true,
    var bootstrapPathsCsv: String = "vendor, .env, .env.testing",
    var postCreateCommand: String = "",
    var forceDeleteUnmergedWorktrees: Boolean = false,
    var approvalPolicy: String = ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS.name,
    var customAgentName: String = "",
    var customAgentCommand: String = "",
    var customAgentArgs: String = "",
) {
    fun toExecutorProfile(): ExecutorProfile = ExecutorProfile(
        agentId = executorAgentId.trim(),
        modelId = executorModelId.trim().ifEmpty { null },
        modeId = executorModeId.trim().ifEmpty { null },
        thoughtLevel = executorThoughtLevel.trim().ifEmpty { null },
        maxParallelExecutors = maxParallelExecutors.coerceIn(1, 3),
    )

    fun toWorktreeBootstrap(): WorktreeBootstrapConfig = WorktreeBootstrapConfig(
        enabled = isolateWorktrees,
        pathsToClone = bootstrapPathsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() },
        customPostCreateCommand = postCreateCommand.trim().ifEmpty { null },
    )

    fun toApprovalPolicy(): ApprovalPolicy =
        runCatching { ApprovalPolicy.valueOf(approvalPolicy) }
            .getOrDefault(ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS)

    fun toCustomAgents(): List<CustomAgentEntry> {
        val name = customAgentName.trim()
        val cmd = customAgentCommand.trim()
        if (name.isEmpty() || cmd.isEmpty()) return emptyList()
        val args = customAgentArgs.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return listOf(CustomAgentEntry(name = name, command = cmd, args = args))
    }

    fun copyFrom(other: HubConfigData) {
        executorAgentId = other.executorAgentId
        executorModelId = other.executorModelId
        executorModeId = other.executorModeId
        executorThoughtLevel = other.executorThoughtLevel
        maxParallelExecutors = other.maxParallelExecutors
        isolateWorktrees = other.isolateWorktrees
        bootstrapPathsCsv = other.bootstrapPathsCsv
        postCreateCommand = other.postCreateCommand
        forceDeleteUnmergedWorktrees = other.forceDeleteUnmergedWorktrees
        approvalPolicy = other.approvalPolicy
        customAgentName = other.customAgentName
        customAgentCommand = other.customAgentCommand
        customAgentArgs = other.customAgentArgs
    }
}

@Service(Service.Level.APP)
@State(name = "PhpStormHubAppSettings", storages = [Storage("phpstormHub.xml")])
class HubAppSettings : PersistentStateComponent<HubConfigData> {
    private var state = HubConfigData()

    override fun getState(): HubConfigData = state

    override fun loadState(state: HubConfigData) {
        this.state = state
    }

    companion object {
        fun getInstance(): HubAppSettings = service()
    }
}

data class HubProjectConfigData(
    var useProjectOverrides: Boolean = false,
    var config: HubConfigData = HubConfigData(),
)

@Service(Service.Level.PROJECT)
@State(name = "PhpStormHubProjectSettings", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class HubProjectSettings : PersistentStateComponent<HubProjectConfigData> {
    private var state = HubProjectConfigData()

    override fun getState(): HubProjectConfigData = state

    override fun loadState(state: HubProjectConfigData) {
        this.state = state
    }

    fun effectiveConfig(): HubConfigData =
        effectiveConfig { HubAppSettings.getInstance().state }

    internal fun effectiveConfig(appConfigProvider: () -> HubConfigData): HubConfigData =
        if (state.useProjectOverrides) state.config else appConfigProvider()

    fun setForceDeleteUnmergedWorktrees(enabled: Boolean) {
        setForceDeleteUnmergedWorktrees(enabled) { HubAppSettings.getInstance().state }
    }

    internal fun setForceDeleteUnmergedWorktrees(enabled: Boolean, appConfigProvider: () -> HubConfigData) {
        effectiveConfig(appConfigProvider).forceDeleteUnmergedWorktrees = enabled
    }

    companion object {
        fun getInstance(project: Project): HubProjectSettings = project.service()
    }
}
