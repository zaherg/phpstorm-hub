package dev.zaher.hub.settings

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import dev.zaher.hub.acp.AcpModelProbeService
import dev.zaher.hub.discovery.AcpDiscoveryService
import dev.zaher.hub.domain.AgentAuthMode
import dev.zaher.hub.domain.AgentProbeResult
import dev.zaher.hub.domain.ApprovalPolicy
import dev.zaher.hub.domain.CustomAgentEntry
import dev.zaher.hub.domain.DiscoveredAgent
import java.awt.Component
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList

class HubConfigurable(private val project: Project) : BoundConfigurable("Orchestrator Hub") {
    private val projectSettings = HubProjectSettings.getInstance(project)
    private val appSettings = HubAppSettings.getInstance()
    private val discovery = service<AcpDiscoveryService>()
    private val probeService = service<AcpModelProbeService>()

    private var workingUseOverrides: Boolean = false
    private val workingConfig: HubConfigData = HubConfigData()
    private var discoveredAgents: List<DiscoveredAgent> = emptyList()
    private var lastDiscoveredCustomAgents: List<CustomAgentEntry> = emptyList()
    private var suppressComboEvents: Boolean = false
    private var suppressOverrideEvents: Boolean = false

    private var loadedAgentId: String = ""
    private var loadedModelId: String = ""
    private var loadedModeId: String = ""
    private var loadedThoughtLevel: String = ""

    private val probeGeneration = AtomicLong(0)
    private val discoveryGeneration = AtomicLong(0)

    private var settingsPanel: DialogPanel? = null
    private var overrideCheckBox: JBCheckBox? = null
    private var refreshModelsButton: javax.swing.JButton? = null
    private var modelProbeDebounceTimer: javax.swing.Timer? = null
    private var customAgentNameField: JBTextField? = null
    private var customAgentCommandField: JBTextField? = null
    private var customAgentArgsField: JBTextField? = null

    private val agentCombo = ComboBox<AgentOption>()
    private val modelCombo = ComboBox<String>().apply {
        isEditable = true
        renderer = plainTextRenderer()
    }
    private val modeCombo = ComboBox<String>().apply {
        isEditable = true
        renderer = plainTextRenderer()
    }
    private val thoughtCombo = ComboBox<String>().apply {
        isEditable = true
        renderer = plainTextRenderer()
    }
    private val discoverySummaryLabel = JLabel("Scanning installed ACP agents...").apply {
        putClientProperty("html.disable", true)
    }
    private val probeStatusLabel = JLabel().apply {
        putClientProperty("html.disable", true)
    }
    private val skillStatusLabel = JLabel().apply {
        putClientProperty("html.disable", true)
    }

    private data class AgentOption(val id: String, val label: String, val runnable: Boolean) {
        override fun toString(): String = label
    }

    override fun createPanel(): DialogPanel {
        loadFromSettings()

        agentCombo.renderer = object : DefaultListCellRenderer() {
            init {
                putClientProperty("html.disable", true)
            }

            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                (c as? JComponent)?.putClientProperty("html.disable", true)
                val opt = value as? AgentOption
                if (opt != null && !opt.runnable) {
                    isEnabled = false
                }
                return c
            }
        }

        agentCombo.addActionListener {
            if (suppressComboEvents) return@addActionListener
            val selected = agentCombo.selectedItem as? AgentOption ?: return@addActionListener
            if (!selected.runnable) return@addActionListener
            probeGeneration.incrementAndGet()
            val switched = selected.id != workingConfig.executorAgentId
            workingConfig.executorAgentId = selected.id
            // Reset model/mode/thought when switching to a different agent so previous agent values do not leak across
            applyDefaultsAndCachedProbe(selected.id, resetToAgentDefaults = switched)
        }

        modelCombo.addActionListener {
            if (suppressComboEvents) return@addActionListener
            val selectedAgent = (agentCombo.selectedItem as? AgentOption)?.takeIf { it.runnable } ?: return@addActionListener
            val agent = discoveredAgents.firstOrNull { it.id == selectedAgent.id } ?: return@addActionListener
            val probe = probeService.getCached(agent, probeCwd()) ?: return@addActionListener
            val modelOpt = probe.modelOption() ?: return@addActionListener
            val newModel = comboText(modelCombo).ifBlank { modelCombo.selectedItem?.toString()?.trim().orEmpty() }
            if (newModel.isBlank() || newModel == probe.modelOption()?.currentValue) return@addActionListener
            if (modelOpt.choices.none { it.value == newModel }) return@addActionListener

            if (!TrustedProjects.isProjectTrusted(project)) {
                probeStatusLabel.text = "Cannot probe ACP agent in an untrusted project. Trust this project first."
                return@addActionListener
            }

            val gen = probeGeneration.incrementAndGet()
            val cwd = project.basePath?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home"))
            probeStatusLabel.text = "Updating dependent options for $newModel..."
            modelProbeDebounceTimer?.stop()
            modelProbeDebounceTimer = javax.swing.Timer(350) {
                ApplicationManager.getApplication().executeOnPooledThread {
                    val outcome = runCatching { probeService.probeAfterOptionChange(agent, cwd, modelOpt.id, newModel) }
                    ApplicationManager.getApplication().invokeLater({
                        if (project.isDisposed) return@invokeLater
                        if (probeGeneration.get() != gen) return@invokeLater
                        val currentSelected = (agentCombo.selectedItem as? AgentOption)?.takeIf { it.runnable }
                        if (currentSelected?.id != agent.id) return@invokeLater

                        outcome.onSuccess { updated ->
                            val currentMode = comboText(modeCombo)
                            val currentThought = comboText(thoughtCombo)
                            populateFromProbe(
                                agent = agent,
                                probe = updated,
                                preferredModel = newModel,
                                preferredMode = currentMode.ifBlank { null },
                                preferredThought = currentThought.ifBlank { null },
                            )
                            probeStatusLabel.text = "Updated ACP options for $newModel."
                        }.onFailure { err ->
                            probeStatusLabel.text = "Option refresh failed: ${err.message}"
                        }
                    }, ModalityState.any())
                }
            }.apply {
                isRepeats = false
                start()
            }
        }

        val dialogPanel = panel {
            row {
                overrideCheckBox = checkBox("Override IDE defaults for this project")
                    .bindSelected(::workingUseOverrides)
                    .onChanged { cb ->
                        if (suppressOverrideEvents) return@onChanged
                        handleOverrideToggled(cb.isSelected)
                    }
                    .component
            }

            group("Installed ACP Agents") {
                row {
                    cell(discoverySummaryLabel).align(AlignX.FILL)
                }
                row {
                    button("Refresh Installed Agents") {
                        refreshDiscoveredAgentsAsync(forceRefresh = true)
                    }
                }
            }

            group("Default Executor") {
                row("ACP agent:") {
                    cell(agentCombo)
                        .align(AlignX.FILL)
                        .onApply {
                            val selected = agentCombo.selectedItem as? AgentOption
                            if (selected != null && selected.runnable) {
                                workingConfig.executorAgentId = selected.id
                            }
                        }
                        .onReset {
                            resetAgentComboSelection()
                        }
                        .onIsModified {
                            val selected = agentCombo.selectedItem as? AgentOption
                            selected != null && selected.runnable && selected.id != loadedAgentId
                        }
                }
                row("Model:") {
                    cell(modelCombo)
                        .align(AlignX.FILL)
                        .onApply {
                            workingConfig.executorModelId = comboText(modelCombo)
                        }
                        .onReset {
                            val choices = cachedProbeFor(workingConfig.executorAgentId)
                                ?.availableModels()?.map { it.value }.orEmpty()
                            resetEditableCombo(modelCombo, choices, workingConfig.executorModelId)
                        }
                        .onIsModified {
                            comboText(modelCombo) != loadedModelId
                        }
                    refreshModelsButton = button("Refresh Models") {
                        probeSelectedAgent(forceRefresh = true)
                    }.component
                }
                row("Mode:") {
                    cell(modeCombo)
                        .align(AlignX.FILL)
                        .onApply {
                            workingConfig.executorModeId = comboText(modeCombo)
                        }
                        .onReset {
                            val choices = cachedProbeFor(workingConfig.executorAgentId)
                                ?.modeOption()?.choices?.map { it.value }.orEmpty()
                            resetEditableCombo(modeCombo, choices, workingConfig.executorModeId)
                        }
                        .onIsModified {
                            comboText(modeCombo) != loadedModeId
                        }
                }
                row("Thought level:") {
                    cell(thoughtCombo)
                        .align(AlignX.FILL)
                        .onApply {
                            workingConfig.executorThoughtLevel = comboText(thoughtCombo)
                        }
                        .onReset {
                            val choices = cachedProbeFor(workingConfig.executorAgentId)
                                ?.thoughtLevelOption()?.choices?.map { it.value }.orEmpty()
                            resetEditableCombo(thoughtCombo, choices, workingConfig.executorThoughtLevel)
                        }
                        .onIsModified {
                            comboText(thoughtCombo) != loadedThoughtLevel
                        }
                }
                row {
                    cell(probeStatusLabel)
                }
                row("Max parallel executors:") {
                    spinner(1..3)
                        .bindIntValue(workingConfig::maxParallelExecutors)
                }
            }

            group("Worktree and PHP Bootstrap") {
                row {
                    checkBox("Create isolated Git worktree per executor")
                        .bindSelected(workingConfig::isolateWorktrees)
                }
                row("Clone gitignored paths:") {
                    textField()
                        .align(AlignX.FILL)
                        .bindText(workingConfig::bootstrapPathsCsv)
                        .comment("Comma-separated paths copied with APFS clonefile on macOS (e.g. vendor, .env, .env.testing).")
                }
                row("Post-create command:") {
                    textField()
                        .align(AlignX.FILL)
                        .bindText(workingConfig::postCreateCommand)
                        .comment("Optional shell command run inside a fresh worktree after cloning paths.")
                }
                row {
                    checkBox("Force-delete worktrees with unmerged changes without confirmation")
                        .bindSelected(workingConfig::forceDeleteUnmergedWorktrees)
                        .comment("Permanently removes both the worktree and its unmerged hub/* branch when clicking Clean Worktree.")
                }
            }

            group("Approvals") {
                row("Executor approval policy:") {
                    comboBox(ApprovalPolicy.entries)
                        .bindItem(
                            getter = { workingConfig.toApprovalPolicy() },
                            setter = { workingConfig.approvalPolicy = (it ?: ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS).name },
                        )
                }
            }

            group("Skill") {
                row {
                    button("Install \$phub Skill (Project)") {
                        installSkill(global = false)
                    }
                    button("Install \$phub Skill (Global)") {
                        installSkill(global = true)
                    }
                }
                row {
                    cell(skillStatusLabel).align(AlignX.FILL)
                }
            }

            collapsibleGroup("Custom ACP Agent (Optional Fallback)") {
                row("Name:") {
                    customAgentNameField = textField().align(AlignX.FILL).bindText(workingConfig::customAgentName).component
                }
                row("Command:") {
                    customAgentCommandField = textField().align(AlignX.FILL).bindText(workingConfig::customAgentCommand).component
                }
                row("Args:") {
                    customAgentArgsField = textField().align(AlignX.FILL).bindText(workingConfig::customAgentArgs).component
                }
            }
        }

        settingsPanel = dialogPanel
        refreshDiscoveredAgentsAsync(forceRefresh = false, customAgents = workingConfig.toCustomAgents())
        return dialogPanel
    }

    override fun apply() {
        val prevCustomFields = Triple(
            workingConfig.customAgentName,
            workingConfig.customAgentCommand,
            workingConfig.customAgentArgs,
        )
        super.apply()
        val nextCustomFields = Triple(
            workingConfig.customAgentName,
            workingConfig.customAgentCommand,
            workingConfig.customAgentArgs,
        )

        if (workingUseOverrides) {
            projectSettings.saveProjectOverrides(useProjectOverrides = true, config = workingConfig.copy())
        } else {
            projectSettings.setUseProjectOverrides(false)
            appSettings.loadState(workingConfig.copy())
        }
        captureLoadedComboBaseline(workingConfig)

        val updatedCustomAgents = workingConfig.toCustomAgents()
        if (prevCustomFields != nextCustomFields || updatedCustomAgents != lastDiscoveredCustomAgents) {
            refreshDiscoveredAgentsAsync(forceRefresh = true, customAgents = updatedCustomAgents)
        }
    }

    override fun reset() {
        modelProbeDebounceTimer?.stop()
        probeGeneration.incrementAndGet()
        suppressOverrideEvents = true
        try {
            loadFromSettings()
            super.reset()
        } finally {
            suppressOverrideEvents = false
        }
        refreshDiscoveredAgentsAsync(forceRefresh = false)
    }

    override fun disposeUIResources() {
        modelProbeDebounceTimer?.stop()
        modelProbeDebounceTimer = null
        probeGeneration.incrementAndGet()
        discoveryGeneration.incrementAndGet()
        settingsPanel = null
        overrideCheckBox = null
        refreshModelsButton = null
        customAgentNameField = null
        customAgentCommandField = null
        customAgentArgsField = null
        super.disposeUIResources()
    }

    private fun handleOverrideToggled(useOverrides: Boolean) {
        val source = if (useOverrides) projectSettings.state.config else appSettings.snapshot()
        probeGeneration.incrementAndGet()
        suppressOverrideEvents = true
        try {
            workingConfig.copyFrom(source)
            captureLoadedComboBaseline(source)
            settingsPanel?.reset()
            overrideCheckBox?.isSelected = useOverrides
        } finally {
            suppressOverrideEvents = false
        }
        val liveCustom = readLiveCustomAgents()
        if (liveCustom != lastDiscoveredCustomAgents) {
            refreshDiscoveredAgentsAsync(forceRefresh = false, customAgents = liveCustom)
        }
    }

    private fun loadFromSettings() {
        workingUseOverrides = projectSettings.state.useProjectOverrides
        val persisted = currentPersistedConfig()
        workingConfig.copyFrom(persisted)
        captureLoadedComboBaseline(persisted)
    }

    private fun captureLoadedComboBaseline(config: HubConfigData) {
        loadedAgentId = config.executorAgentId.trim()
        loadedModelId = config.executorModelId.trim()
        loadedModeId = config.executorModeId.trim()
        loadedThoughtLevel = config.executorThoughtLevel.trim()
    }

    private fun currentPersistedConfig(): HubConfigData =
        if (projectSettings.state.useProjectOverrides) projectSettings.state.config else appSettings.snapshot()

    private fun readLiveCustomAgents(): List<CustomAgentEntry> {
        val name = (customAgentNameField?.text ?: workingConfig.customAgentName).trim()
        val cmd = (customAgentCommandField?.text ?: workingConfig.customAgentCommand).trim()
        if (name.isEmpty() || cmd.isEmpty()) return emptyList()
        val rawArgs = (customAgentArgsField?.text ?: workingConfig.customAgentArgs).trim()
        val args = rawArgs.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return listOf(CustomAgentEntry(name = name, command = cmd, args = args))
    }

    private fun refreshDiscoveredAgentsAsync(
        forceRefresh: Boolean,
        customAgents: List<CustomAgentEntry> = readLiveCustomAgents(),
    ) {
        val gen = discoveryGeneration.incrementAndGet()
        lastDiscoveredCustomAgents = customAgents
        discoverySummaryLabel.text = "Scanning installed ACP agents..."
        ApplicationManager.getApplication().executeOnPooledThread {
            val found = discovery.discover(customAgents, forceRefresh = forceRefresh)
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) return@invokeLater
                if (discoveryGeneration.get() != gen) return@invokeLater
                applyDiscoveredAgents(found)
            }, ModalityState.any())
        }
    }

    private fun applyDiscoveredAgents(found: List<DiscoveredAgent>) {
        discoveredAgents = found
        val options = discoveredAgents.map { agent ->
            val ver = agent.version?.let { " v$it" }.orEmpty()
            val authNote = when (agent.authMode) {
                AgentAuthMode.JETBRAINS_AI -> " [JetBrains AI auth, requires external CLI auth]"
                else -> " [${agent.source}]"
            }
            AgentOption(
                id = agent.id,
                label = "${agent.displayName}$ver$authNote",
                runnable = agent.authMode.canSpawnDirectly,
            )
        }

        suppressComboEvents = true
        try {
            agentCombo.model = DefaultComboBoxModel(options.toTypedArray())

            if (options.isEmpty()) {
                discoverySummaryLabel.text = "No installed ACP agents found on disk. Install one under Tools | AI Assistant | Agents or add a custom command below."
            } else {
                val summary = discoveredAgents.joinToString(", ") { "${it.displayName}${it.version?.let { v -> " $v" }.orEmpty()}" }
                discoverySummaryLabel.text = "Detected on disk: $summary"
            }

            val matching = options.firstOrNull { it.id == workingConfig.executorAgentId && it.runnable }
                ?: options.firstOrNull { it.runnable }
            if (matching != null) {
                val changed = matching.id != workingConfig.executorAgentId
                agentCombo.selectedItem = matching
                workingConfig.executorAgentId = matching.id
                applyDefaultsAndCachedProbe(matching.id, resetToAgentDefaults = changed)
            }
        } finally {
            suppressComboEvents = false
        }
    }

    private fun applyDefaultsAndCachedProbe(agentId: String, resetToAgentDefaults: Boolean) {
        val agent = discoveredAgents.firstOrNull { it.id == agentId } ?: return
        val cached = probeService.getCached(agent, probeCwd())
        if (cached != null) {
            populateFromProbe(agent, cached, resetToAgentDefaults = resetToAgentDefaults)
            probeStatusLabel.text = "Loaded cached ACP options for ${agent.displayName}."
        } else {
            val defaultModel = if (resetToAgentDefaults) agent.defaultModel.orEmpty() else workingConfig.executorModelId.ifBlank { agent.defaultModel.orEmpty() }
            val defaultMode = if (resetToAgentDefaults) agent.defaultMode.orEmpty() else workingConfig.executorModeId.ifBlank { agent.defaultMode.orEmpty() }
            val defaultThought = if (resetToAgentDefaults) agent.defaultThoughtLevel.orEmpty() else workingConfig.executorThoughtLevel.ifBlank { agent.defaultThoughtLevel.orEmpty() }
            suppressComboEvents = true
            try {
                setEditableCombo(modelCombo, listOfNotNull(defaultModel.ifBlank { null }), defaultModel)
                setEditableCombo(modeCombo, listOfNotNull(defaultMode.ifBlank { null }), defaultMode)
                setEditableCombo(thoughtCombo, listOfNotNull(defaultThought.ifBlank { null }), defaultThought)
            } finally {
                suppressComboEvents = false
            }
            probeStatusLabel.text = "Using saved PhpStorm defaults. Click Refresh Models to probe live ACP options."
        }
    }

    private fun probeSelectedAgent(forceRefresh: Boolean) {
        val selected = agentCombo.selectedItem as? AgentOption ?: return
        val agent = discoveredAgents.firstOrNull { it.id == selected.id } ?: return
        if (!agent.authMode.canSpawnDirectly) {
            probeStatusLabel.text = "${agent.displayName} uses JetBrains AI auth and cannot be probed directly."
            return
        }
        if (!TrustedProjects.isProjectTrusted(project)) {
            probeStatusLabel.text = "Cannot probe ACP agent in an untrusted project. Trust this project first."
            return
        }

        val gen = probeGeneration.incrementAndGet()
        val cwd = project.basePath?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home"))
        refreshModelsButton?.isEnabled = false
        probeStatusLabel.text = "Probing ${agent.displayName} via ACP..."

        ApplicationManager.getApplication().executeOnPooledThread {
            val outcome = runCatching { probeService.probe(agent, cwd, forceRefresh = forceRefresh) }
            ApplicationManager.getApplication().invokeLater({
                refreshModelsButton?.isEnabled = true
                if (project.isDisposed) return@invokeLater
                if (probeGeneration.get() != gen) return@invokeLater
                val currentSelected = (agentCombo.selectedItem as? AgentOption)?.takeIf { it.runnable }
                if (currentSelected?.id != agent.id) return@invokeLater

                outcome.onSuccess { result ->
                    populateFromProbe(agent, result)
                    val count = result.availableModels().size
                    probeStatusLabel.text = if (count > 0) {
                        "Discovered $count model(s) from ${agent.displayName}."
                    } else {
                        "${agent.displayName} uses its own default model (no model selector advertised)."
                    }
                }.onFailure { err ->
                    probeStatusLabel.text = "Probe failed: ${err.message}"
                }
            }, ModalityState.any())
        }
    }

    private fun populateFromProbe(
        agent: DiscoveredAgent,
        probe: AgentProbeResult,
        resetToAgentDefaults: Boolean = false,
        preferredModel: String? = null,
        preferredMode: String? = null,
        preferredThought: String? = null,
    ) {
        val models = probe.availableModels().map { it.value }
        val selectedModel = preferredModel?.takeIf { it.isNotBlank() } ?: if (resetToAgentDefaults) {
            probe.modelOption()?.currentValue ?: agent.defaultModel.orEmpty()
        } else {
            workingConfig.executorModelId.ifBlank {
                probe.modelOption()?.currentValue ?: agent.defaultModel.orEmpty()
            }
        }

        val modes = probe.modeOption()?.choices?.map { it.value }.orEmpty()
        val selectedMode = preferredMode?.takeIf { it.isNotBlank() } ?: if (resetToAgentDefaults) {
            probe.modeOption()?.currentValue ?: agent.defaultMode.orEmpty()
        } else {
            workingConfig.executorModeId.ifBlank {
                probe.modeOption()?.currentValue ?: agent.defaultMode.orEmpty()
            }
        }

        val thoughts = probe.thoughtLevelOption()?.choices?.map { it.value }.orEmpty()
        val selectedThought = preferredThought?.takeIf { it.isNotBlank() } ?: if (resetToAgentDefaults) {
            probe.thoughtLevelOption()?.currentValue ?: agent.defaultThoughtLevel.orEmpty()
        } else {
            workingConfig.executorThoughtLevel.ifBlank {
                probe.thoughtLevelOption()?.currentValue ?: agent.defaultThoughtLevel.orEmpty()
            }
        }

        suppressComboEvents = true
        try {
            setEditableCombo(modelCombo, models, selectedModel)
            setEditableCombo(modeCombo, modes, selectedMode)
            setEditableCombo(thoughtCombo, thoughts, selectedThought)
        } finally {
            suppressComboEvents = false
        }
    }

    private fun installSkill(global: Boolean) {
        val projectRoot = if (!global) {
            if (!TrustedProjects.isProjectTrusted(project)) {
                skillStatusLabel.text = "Cannot install project skill in an untrusted project. Trust this project first."
                return
            }
            val base = project.basePath
            if (base.isNullOrBlank()) {
                skillStatusLabel.text = "Cannot install project skill: project has no base path."
                return
            }
            Path.of(base)
        } else {
            null
        }
        skillStatusLabel.text = if (global) "Installing \$phub skill globally..." else "Installing \$phub skill to project..."
        ApplicationManager.getApplication().executeOnPooledThread {
            val outcome = runCatching {
                if (global) {
                    HubSkillInstaller.installGlobal()
                } else {
                    HubSkillInstaller.installToProject(projectRoot!!)
                }
            }
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) return@invokeLater
                outcome.onSuccess { result ->
                    val paths = result.installedPaths.joinToString(", ") { it.toString() }
                    val warningSuffix = result.warning?.let { " Warning: $it" }.orEmpty()
                    skillStatusLabel.text = "Installed: $paths$warningSuffix"
                }.onFailure { err ->
                    skillStatusLabel.text = "Skill install failed: ${err.message ?: err.javaClass.simpleName}"
                }
            }, ModalityState.any())
        }
    }

    private fun probeCwd(): Path =
        project.basePath?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home"))

    private fun cachedProbeFor(agentId: String): AgentProbeResult? {
        val agent = discoveredAgents.firstOrNull { it.id == agentId } ?: return null
        return probeService.getCached(agent, probeCwd())
    }

    private fun plainTextRenderer(): DefaultListCellRenderer = object : DefaultListCellRenderer() {
        init {
            putClientProperty("html.disable", true)
        }

        override fun getListCellRendererComponent(
            list: JList<*>?,
            value: Any?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean,
        ): Component {
            val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
            (c as? JComponent)?.putClientProperty("html.disable", true)
            return c
        }
    }

    private fun resetAgentComboSelection() {
        suppressComboEvents = true
        try {
            val model = agentCombo.model
            var matched: AgentOption? = null
            var firstRunnable: AgentOption? = null
            for (i in 0 until model.size) {
                val item = model.getElementAt(i) ?: continue
                if (item.runnable && firstRunnable == null) firstRunnable = item
                if (item.id == workingConfig.executorAgentId && item.runnable) {
                    matched = item
                    break
                }
            }
            (matched ?: firstRunnable)?.let { agentCombo.selectedItem = it }
        } finally {
            suppressComboEvents = false
        }
    }

    private fun resetEditableCombo(combo: ComboBox<String>, choices: List<String>, value: String) {
        suppressComboEvents = true
        try {
            setEditableCombo(combo, choices, value)
        } finally {
            suppressComboEvents = false
        }
    }

    private fun comboText(combo: ComboBox<String>): String =
        combo.editor.item?.toString()?.trim().orEmpty()

    private fun setEditableCombo(combo: ComboBox<String>, values: List<String>, selected: String) {
        val all = LinkedHashSet<String>()
        if (selected.isNotBlank()) all.add(selected)
        all.addAll(values)
        combo.model = DefaultComboBoxModel(all.toTypedArray())
        combo.editor.item = selected
    }
}
