package dev.zaher.hub.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.zaher.hub.domain.ApprovalPolicy
import dev.zaher.hub.domain.CustomAgentEntry
import dev.zaher.hub.domain.ExecutorProfile
import dev.zaher.hub.domain.WorktreeBootstrapConfig
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.MessageDigest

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

data class HubProjectOverridesState(
    var projects: MutableMap<String, HubProjectConfigData> = LinkedHashMap(),
)

@Service(Service.Level.APP)
@State(name = "PhpStormHubProjectOverrides", storages = [Storage("phpstormHubProjects.xml")])
class HubProjectOverridesStore : PersistentStateComponent<HubProjectOverridesState> {
    private var state = HubProjectOverridesState()

    override fun getState(): HubProjectOverridesState = state

    override fun loadState(state: HubProjectOverridesState) {
        this.state = state
    }

    fun getOrDefault(projectKey: String): HubProjectConfigData =
        state.projects[projectKey] ?: HubProjectConfigData()

    fun save(projectKey: String, data: HubProjectConfigData) {
        if (!data.useProjectOverrides && data.config == HubConfigData()) {
            state.projects.remove(projectKey)
        } else {
            state.projects[projectKey] = data
        }
    }

    companion object {
        fun getInstance(): HubProjectOverridesStore = service()
    }
}

@Service(Service.Level.PROJECT)
class HubProjectSettings internal constructor(
    private val projectKey: String,
    private val storeProvider: () -> HubProjectOverridesStore,
) {
    @Suppress("unused")
    constructor(project: Project) : this(
        projectKey = computeProjectKey(project.basePath, project.locationHash),
        storeProvider = { HubProjectOverridesStore.getInstance() },
    )

    internal constructor() : this(
        projectKey = "default-test-project",
        storeProvider = HubProjectOverridesStore().let { store -> { store } },
    )

    val state: HubProjectConfigData
        get() = storeProvider().getOrDefault(projectKey)

    fun saveProjectOverrides(useProjectOverrides: Boolean, config: HubConfigData) {
        storeProvider().save(
            projectKey,
            HubProjectConfigData(
                useProjectOverrides = useProjectOverrides,
                config = config.copy(),
            ),
        )
    }

    fun setUseProjectOverrides(enabled: Boolean) {
        val current = state
        storeProvider().save(
            projectKey,
            HubProjectConfigData(
                useProjectOverrides = enabled,
                config = current.config.copy(),
            ),
        )
    }

    fun effectiveConfig(): HubConfigData =
        effectiveConfig { HubAppSettings.getInstance().state }

    internal fun effectiveConfig(appConfigProvider: () -> HubConfigData): HubConfigData {
        val current = state
        return if (current.useProjectOverrides) current.config else appConfigProvider()
    }

    fun setForceDeleteUnmergedWorktrees(enabled: Boolean) {
        setForceDeleteUnmergedWorktrees(enabled) { HubAppSettings.getInstance().state }
    }

    internal fun setForceDeleteUnmergedWorktrees(enabled: Boolean, appConfigProvider: () -> HubConfigData) {
        val current = state
        if (current.useProjectOverrides) {
            val updated = current.config.copy(forceDeleteUnmergedWorktrees = enabled)
            storeProvider().save(
                projectKey,
                HubProjectConfigData(useProjectOverrides = true, config = updated),
            )
        } else {
            appConfigProvider().forceDeleteUnmergedWorktrees = enabled
        }
    }

    companion object {
        fun getInstance(project: Project): HubProjectSettings = project.service()

        internal fun computeProjectKey(basePath: String?, locationHash: String? = null): String {
            val canonical = basePath?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                val path = runCatching { Path.of(raw) }.getOrNull()
                if (path != null) {
                    runCatching { path.toRealPath().toString() }
                        .getOrElse { path.toAbsolutePath().normalize().toString() }
                } else {
                    raw
                }
            } ?: locationHash?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(StandardCharsets.UTF_8))
            return digest.take(16).joinToString("") { "%02x".format(it) }
        }
    }
}
