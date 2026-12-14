package dev.zaher.hub.settings

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import dev.zaher.hub.domain.ApprovalPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HubSettingsStateTest {
    @Test
    fun `normalizes settings into domain models cleanly`() {
        val data = HubConfigData(
            executorAgentId = " acp.registry.pi-acp ",
            executorModelId = " openai-codex/gpt-6.1-terra ",
            executorModeId = "",
            maxParallelExecutors = 99,
            isolateWorktrees = true,
            bootstrapPathsCsv = " vendor , .env , , .env.testing ",
            postCreateCommand = "   ",
            approvalPolicy = "INVALID_VALUE",
            customAgentName = "Local ACP",
            customAgentCommand = "/usr/local/bin/my-acp",
            customAgentArgs = "--acp --verbose",
        )

        val profile = data.toExecutorProfile()
        assertEquals("acp.registry.pi-acp", profile.agentId)
        assertEquals("openai-codex/gpt-6.1-terra", profile.modelId)
        assertNull(profile.modeId)
        assertEquals(3, profile.maxParallelExecutors)

        val bootstrap = data.toWorktreeBootstrap()
        assertEquals(listOf("vendor", ".env", ".env.testing"), bootstrap.pathsToClone)
        assertNull(bootstrap.customPostCreateCommand)

        assertEquals(ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS, data.toApprovalPolicy())

        val custom = data.toCustomAgents().single()
        assertEquals("Local ACP", custom.name)
        assertEquals("/usr/local/bin/my-acp", custom.command)
        assertEquals(listOf("--acp", "--verbose"), custom.args)
    }

    @Test
    fun `forceDeleteUnmergedWorktrees defaults to false`() {
        assertFalse(HubConfigData().forceDeleteUnmergedWorktrees)
        assertFalse(HubAppSettings().state.forceDeleteUnmergedWorktrees)
        assertFalse(HubProjectSettings().state.config.forceDeleteUnmergedWorktrees)
    }

    @Test
    fun `copyFrom mutates every field in place on the same instance`() {
        val target = HubConfigData()
        val ref = target
        val source = HubConfigData(
            executorAgentId = "acp.registry.claude-code",
            executorModelId = "claude-sonnet-4-6",
            executorModeId = "code",
            executorThoughtLevel = "high",
            maxParallelExecutors = 5,
            isolateWorktrees = false,
            bootstrapPathsCsv = "vendor, node_modules",
            postCreateCommand = "composer dump-autoload",
            forceDeleteUnmergedWorktrees = true,
            approvalPolicy = ApprovalPolicy.PROMPT_ALL.name,
            customAgentName = "My Custom Agent",
            customAgentCommand = "/opt/bin/custom-acp",
            customAgentArgs = "--stdio --debug",
        )

        target.copyFrom(source)

        assertSame(ref, target)
        assertEquals(source, target)
        assertEquals("acp.registry.claude-code", target.executorAgentId)
        assertEquals("claude-sonnet-4-6", target.executorModelId)
        assertEquals("code", target.executorModeId)
        assertEquals("high", target.executorThoughtLevel)
        assertEquals(5, target.maxParallelExecutors)
        assertEquals(false, target.isolateWorktrees)
        assertEquals("vendor, node_modules", target.bootstrapPathsCsv)
        assertEquals("composer dump-autoload", target.postCreateCommand)
        assertTrue(target.forceDeleteUnmergedWorktrees)
        assertEquals(ApprovalPolicy.PROMPT_ALL.name, target.approvalPolicy)
        assertEquals("My Custom Agent", target.customAgentName)
        assertEquals("/opt/bin/custom-acp", target.customAgentCommand)
        assertEquals("--stdio --debug", target.customAgentArgs)

        // Mutating source afterward does not affect target
        source.executorAgentId = "other"
        source.maxParallelExecutors = 1
        source.forceDeleteUnmergedWorktrees = false
        assertEquals("acp.registry.claude-code", target.executorAgentId)
        assertEquals(5, target.maxParallelExecutors)
        assertTrue(target.forceDeleteUnmergedWorktrees)
    }

    @Test
    fun `effectiveConfig resolves forceDeleteUnmergedWorktrees across app and project scopes`() {
        val appSettings = HubAppSettings()
        val projectSettings = HubProjectSettings()

        // Default: inherits from app settings (false)
        assertFalse(projectSettings.effectiveConfig { appSettings.state }.forceDeleteUnmergedWorktrees)

        // Changing app setting is inherited when project overrides are disabled
        appSettings.state.forceDeleteUnmergedWorktrees = true
        assertTrue(projectSettings.effectiveConfig { appSettings.state }.forceDeleteUnmergedWorktrees)

        // Toggling active scope without project overrides writes to app settings
        projectSettings.setForceDeleteUnmergedWorktrees(false) { appSettings.state }
        assertFalse(appSettings.state.forceDeleteUnmergedWorktrees)
        assertFalse(projectSettings.state.config.forceDeleteUnmergedWorktrees)

        // Enabling project overrides resolves from project config and does not mutate app settings
        appSettings.state.forceDeleteUnmergedWorktrees = true
        projectSettings.saveProjectOverrides(
            useProjectOverrides = true,
            config = HubConfigData(forceDeleteUnmergedWorktrees = false),
        )
        assertFalse(projectSettings.effectiveConfig().forceDeleteUnmergedWorktrees)
        assertFalse(projectSettings.effectiveConfig { appSettings.state }.forceDeleteUnmergedWorktrees)

        projectSettings.setForceDeleteUnmergedWorktrees(true) { appSettings.state }
        assertTrue(projectSettings.effectiveConfig().forceDeleteUnmergedWorktrees)
        assertTrue(projectSettings.state.config.forceDeleteUnmergedWorktrees)

        appSettings.state.forceDeleteUnmergedWorktrees = false
        assertTrue(projectSettings.effectiveConfig().forceDeleteUnmergedWorktrees)
        projectSettings.setForceDeleteUnmergedWorktrees(false) { appSettings.state }
        assertFalse(projectSettings.state.config.forceDeleteUnmergedWorktrees)
        assertFalse(appSettings.state.forceDeleteUnmergedWorktrees)
    }

    @Test
    fun `project overrides are stored in app-level IDE config instead of workspace xml`() {
        assertNull(HubProjectSettings::class.java.getAnnotation(State::class.java))

        val storeService = HubProjectOverridesStore::class.java.getAnnotation(Service::class.java)
        assertEquals(listOf(Service.Level.APP), storeService.value.toList())

        val storeState = HubProjectOverridesStore::class.java.getAnnotation(State::class.java)
        assertEquals(1, storeState.storages.size)
        assertEquals("phpstormHubProjects.xml", storeState.storages.single().value)

        val sharedStore = HubProjectOverridesStore()
        val projectA = HubProjectSettings(HubProjectSettings.computeProjectKey("/tmp/project-a")) { sharedStore }
        val projectB = HubProjectSettings(HubProjectSettings.computeProjectKey("/tmp/project-b")) { sharedStore }

        projectA.saveProjectOverrides(
            useProjectOverrides = true,
            config = HubConfigData(postCreateCommand = "composer install", approvalPolicy = ApprovalPolicy.PROMPT_ALL.name),
        )

        assertTrue(projectA.state.useProjectOverrides)
        assertEquals("composer install", projectA.state.config.postCreateCommand)
        assertFalse(projectB.state.useProjectOverrides)
        assertEquals("", projectB.state.config.postCreateCommand)
    }

    @Test
    fun `effectiveConfig and project overrides store return defensive copies and survive concurrent reads and writes`() {
        val appSettings = HubAppSettings()
        appSettings.loadState(HubConfigData(executorAgentId = "app-agent", maxParallelExecutors = 2))
        val sharedStore = HubProjectOverridesStore()
        val projectSettings = HubProjectSettings("proj-defensive") { sharedStore }

        // Mutating effectiveConfig() snapshot must not mutate backing app settings.
        val snapFromApp = projectSettings.effectiveConfig { appSettings.snapshot() }
        snapFromApp.executorAgentId = "tampered"
        assertEquals("app-agent", appSettings.snapshot().executorAgentId)

        // Mutating effectiveConfig() or projectSettings.state must not mutate backing project override store.
        projectSettings.saveProjectOverrides(true, HubConfigData(executorAgentId = "proj-agent", maxParallelExecutors = 3))
        val snapFromProj = projectSettings.effectiveConfig { appSettings.snapshot() }
        snapFromProj.executorAgentId = "tampered-proj"
        projectSettings.state.config.executorAgentId = "tampered-state"
        assertEquals("proj-agent", projectSettings.effectiveConfig { appSettings.snapshot() }.executorAgentId)

        // Concurrent saves, reads, and XML getState snapshots must not throw ConcurrentModificationException.
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads = (0 until 8).map { tid ->
            Thread {
                runCatching {
                    repeat(200) { iter ->
                        val key = "proj-${(tid + iter) % 16}"
                        sharedStore.save(
                            key,
                            HubProjectConfigData(
                                useProjectOverrides = iter % 2 == 0,
                                config = HubConfigData(executorAgentId = "agent-$tid-$iter"),
                            ),
                        )
                        sharedStore.getOrDefault(key).config.executorAgentId
                        val stateCopy = sharedStore.getState()
                        stateCopy.projects.values.forEach { it.config.executorAgentId }
                    }
                }.onFailure { errors.add(it) }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000) }
        assertTrue(errors.isEmpty(), "Expected zero concurrency errors, got: $errors")
    }
}
