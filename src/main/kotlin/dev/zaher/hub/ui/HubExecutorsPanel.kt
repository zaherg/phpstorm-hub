package dev.zaher.hub.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.WrapLayout
import dev.zaher.hub.coordinator.HubCoordinatorService
import dev.zaher.hub.coordinator.HubStateListener
import dev.zaher.hub.domain.PendingPermission
import dev.zaher.hub.domain.TaskRecord
import dev.zaher.hub.domain.TaskState
import dev.zaher.hub.settings.HubConfigurable
import dev.zaher.hub.settings.HubProjectSettings
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Insets
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.plaf.TextUI
import javax.swing.text.View
import kotlin.math.ceil

class HubExecutorsPanel(private val project: Project) : JPanel(BorderLayout()), HubStateListener, Disposable {
    private val coordinator = HubCoordinatorService.getInstance(project)
    private val searchField = SearchTextField(false).apply {
        textEditor.emptyText.text = "Search tasks, chats, IDs..."
    }
    private val listModel = DefaultListModel<TaskListRow>()
    private val taskList = JBList(listModel)
    private var cachedTasks: List<TaskRecord> = emptyList()
    private val collapsedGroups = LinkedHashSet<String>()
    private val logArea = JBTextArea().apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        lineWrap = true
        wrapStyleWord = true
        margin = Insets(6, 8, 6, 8)
    }
    private val logScrollPane = JBScrollPane(
        logArea,
        ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
    ).apply {
        minimumSize = Dimension(0, 0)
    }

    private val profileBadge = JLabel().disableHtml().apply {
        minimumSize = Dimension(0, 0)
    }
    private val permissionPromptArea = WrappingLabelArea()
    private val permissionButtonsBar = JPanel(WrapLayout(FlowLayout.LEFT)).apply {
        minimumSize = Dimension(0, 0)
    }
    private val permissionBar = JPanel(BorderLayout(4, 2)).apply {
        border = BorderFactory.createEmptyBorder(2, 8, 2, 8)
        minimumSize = Dimension(0, 0)
        isVisible = false
        add(permissionPromptArea, BorderLayout.NORTH)
        add(permissionButtonsBar, BorderLayout.CENTER)
    }
    private val viewDiffButton = JButton("View Diff")
    private val copyPathButton = JButton("Copy Path")
    private val retryTaskButton = JButton("Retry")
    private val mergeBranchButton = JButton("Merge Branch")
    private val cancelTaskButton = JButton("Cancel")
    private val cleanWorktreeButton = JButton("Clean Worktree")
    private val forceCleanCheckBox = JCheckBox("Force clean").apply {
        toolTipText = "Force-delete worktrees with unmerged changes without confirmation"
        isOpaque = false
    }
    private val cleanOrphansButton = JButton("Clean Orphans").apply { isVisible = false }

    private val metadataPrimaryLabel = WrappingLabelArea()
    private val metadataPathLabel = WrappingLabelArea()
    private val metadataBannerLabel = WrappingLabelArea().apply {
        isVisible = false
    }
    private val metadataPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = BorderFactory.createEmptyBorder(4, 8, 4, 8)
        minimumSize = Dimension(0, 0)
        isVisible = false
        add(metadataPrimaryLabel)
        add(metadataPathLabel)
        add(metadataBannerLabel)
    }

    private val selectedTaskId = AtomicReference<String?>(null)
    private val pendingLogChunks = BoundedLogChunkQueue(MAX_PENDING_LOG_CHARS)
    private val logFlushScheduled = AtomicBoolean(false)
    private val logLoadGeneration = AtomicLong(0)
    private val cachedOrphanCount = AtomicInteger(0)
    private val disposed = AtomicBoolean(false)
    private val refreshPending = AtomicBoolean(false)
    private var suppressSelectionEvents = false
    private var suppressForceCleanEvents = false
    private var logLoading = false
    private var lastRenderedRows: List<TaskListRow>? = null
    private var renderedPermissionKey: Pair<String, PendingPermission>? = null

    private val logFlushTimer = Timer(LOG_FLUSH_DELAY_MS) {
        flushPendingLogChunks()
    }.apply { isRepeats = false }

    private val searchDebounceTimer = Timer(SEARCH_DEBOUNCE_MS) {
        if (!disposed.get() && !project.isDisposed) {
            rebuildTaskListFromCache()
        }
    }.apply { isRepeats = false }

    init {
        taskList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        taskList.cellRenderer = object : DefaultListCellRenderer() {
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
                val row = value as? TaskListRow
                val effectiveSelected = isSelected && row is TaskListRow.TaskItem
                val c = super.getListCellRendererComponent(list, value, index, effectiveSelected, cellHasFocus && effectiveSelected)
                when (row) {
                    is TaskListRow.GroupHeader -> {
                        val chevron = if (row.collapsed) "\u25B8" else "\u25BE"
                        text = "$chevron ${row.displayTitle} (${row.taskCount})"
                        font = font.deriveFont(Font.BOLD)
                        border = BorderFactory.createEmptyBorder(6, 6, 3, 6)
                        if (list != null) {
                            background = list.background
                            foreground = UIManager.getColor("Label.infoForeground") ?: list.foreground
                        }
                    }
                    is TaskListRow.TaskItem -> {
                        val task = row.task
                        val rev = if (task.revision > 1) " r${task.revision}" else ""
                        val cleaned = if (task.worktreeCleaned) " [cleaned]" else ""
                        text = "[${task.state}] ${task.taskId}$rev - ${task.title}$cleaned"
                        font = font.deriveFont(Font.PLAIN)
                        border = BorderFactory.createEmptyBorder(3, 18, 3, 6)
                    }
                    null -> Unit
                }
                return c
            }
        }
        taskList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val idx = taskList.locationToIndex(e.point)
                if (idx < 0) return
                val bounds = taskList.getCellBounds(idx, idx) ?: return
                if (!bounds.contains(e.point)) return
                val header = listModel.getElementAt(idx) as? TaskListRow.GroupHeader ?: return
                if (searchField.text.isNotBlank()) return
                if (!collapsedGroups.add(header.groupKey)) {
                    collapsedGroups.remove(header.groupKey)
                }
                rebuildTaskListFromCache()
            }
        })
        taskList.addListSelectionListener {
            if (suppressSelectionEvents || it.valueIsAdjusting) return@addListSelectionListener
            val item = taskList.selectedValue as? TaskListRow.TaskItem ?: return@addListSelectionListener
            val newId = item.task.taskId
            val changed = selectedTaskId.getAndSet(newId) != newId
            refreshSelectedTaskDetails(reloadFullLog = changed)
        }
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                searchDebounceTimer.restart()
            }
        })

        cleanOrphansButton.addActionListener {
            ApplicationManager.getApplication().executeOnPooledThread {
                if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                runCatching { coordinator.cleanAllOrphanWorktrees() }
                    .onFailure { err ->
                        ApplicationManager.getApplication().invokeLater({
                            if (disposed.get() || project.isDisposed) return@invokeLater
                            Messages.showErrorDialog(
                                project,
                                err.message ?: err.javaClass.simpleName,
                                "Clean Orphans Failed",
                            )
                        }, ModalityState.any())
                    }
                refreshOrphanCountAsync()
            }
        }

        val topBar = JPanel(BorderLayout()).apply {
            add(profileBadge, BorderLayout.CENTER)
            val rightButtons = JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
                add(cleanOrphansButton)
                add(JButton("Settings").apply {
                    addActionListener {
                        ShowSettingsUtil.getInstance().showSettingsDialog(project, HubConfigurable::class.java)
                        renderProfileBadge()
                    }
                })
                add(JButton("Stop All").apply {
                    addActionListener {
                        ApplicationManager.getApplication().executeOnPooledThread {
                            if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                            coordinator.finishSession(resetDispatchBudget = true)
                        }
                    }
                })
            }
            add(rightButtons, BorderLayout.EAST)
        }

        val actionBar = JPanel(WrapLayout(FlowLayout.LEFT)).apply {
            minimumSize = Dimension(0, 0)
            add(viewDiffButton)
            add(copyPathButton)
            add(retryTaskButton)
            add(mergeBranchButton)
            add(cancelTaskButton)
            add(cleanWorktreeButton)
            add(forceCleanCheckBox)
        }

        forceCleanCheckBox.addActionListener {
            if (suppressForceCleanEvents || disposed.get() || project.isDisposed) return@addActionListener
            HubProjectSettings.getInstance(project).setForceDeleteUnmergedWorktrees(forceCleanCheckBox.isSelected)
        }

        viewDiffButton.addActionListener {
            val task = currentSelectedTask() ?: return@addActionListener
            if (task.worktreeCleaned) return@addActionListener
            val baseRef = task.baseCommit.ifBlank { coordinator.getBaseBranch(task.taskId) }
            HubDiffOpener.showTaskDiff(project, task, baseRef)
        }
        copyPathButton.addActionListener {
            val task = currentSelectedTask() ?: return@addActionListener
            CopyPasteManager.getInstance().setContents(StringSelection(task.worktreePath.toString()))
        }
        retryTaskButton.addActionListener {
            val task = currentSelectedTask() ?: return@addActionListener
            if (task.state != TaskState.FAILED || task.worktreeCleaned) return@addActionListener
            ApplicationManager.getApplication().executeOnPooledThread {
                if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                runCatching { coordinator.retryTask(task.taskId) }
                    .onFailure { err ->
                        ApplicationManager.getApplication().invokeLater({
                            if (disposed.get() || project.isDisposed) return@invokeLater
                            Messages.showErrorDialog(
                                project,
                                err.message ?: err.javaClass.simpleName,
                                "Retry Task Failed",
                            )
                        }, ModalityState.any())
                    }
            }
        }
        mergeBranchButton.addActionListener {
            val task = currentSelectedTask() ?: return@addActionListener
            if (task.worktreeCleaned) return@addActionListener
            mergeBranchButton.isEnabled = false
            ApplicationManager.getApplication().executeOnPooledThread {
                if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                val (ok, msg) = runCatching { coordinator.mergeTaskBranch(task.taskId) }
                    .getOrElse { err -> false to (err.message ?: err.javaClass.simpleName) }
                ApplicationManager.getApplication().invokeLater({
                    if (disposed.get() || project.isDisposed) return@invokeLater
                    refreshSelectedTaskDetails(reloadFullLog = false)
                    if (ok) {
                        Messages.showInfoMessage(project, msg, "Merge Branch")
                    } else {
                        Messages.showErrorDialog(project, msg, "Merge Branch Failed")
                    }
                }, ModalityState.any())
            }
        }
        cancelTaskButton.addActionListener {
            val task = currentSelectedTask() ?: return@addActionListener
            ApplicationManager.getApplication().executeOnPooledThread {
                if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                coordinator.cancelTask(task.taskId)
            }
        }
        cleanWorktreeButton.addActionListener {
            val task = currentSelectedTask() ?: return@addActionListener
            if (task.worktreeCleaned) return@addActionListener
            val forceDelete = HubProjectSettings.getInstance(project).effectiveConfig().forceDeleteUnmergedWorktrees
            syncForceCleanCheckbox(forceDelete)
            if (forceDelete) {
                ApplicationManager.getApplication().executeOnPooledThread {
                    if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                    runCleanWorktree(task.taskId, deleteBranch = true, forceDeleteBranch = true)
                }
                return@addActionListener
            }
            ApplicationManager.getApplication().executeOnPooledThread {
                if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                val hasUnmergedCommits = coordinator.hasUnmergedCommits(task.taskId)
                val hasUncommittedChanges = (coordinator.getTask(task.taskId) ?: task).hasUncommittedChanges
                if (!hasUnmergedCommits && !hasUncommittedChanges) {
                    runCleanWorktree(task.taskId, deleteBranch = true, forceDeleteBranch = false)
                    return@executeOnPooledThread
                }
                ApplicationManager.getApplication().invokeLater({
                    if (disposed.get() || project.isDisposed) return@invokeLater
                    if (hasUnmergedCommits) {
                        val message = if (hasUncommittedChanges) {
                            "Branch '${task.branchName}' has unmerged commits and uncommitted changes in its worktree.\n\n" +
                                "Removing the worktree folder will permanently discard uncommitted changes.\n" +
                                "Choose whether to remove only the worktree folder (keeping the branch for later merge), " +
                                "or permanently delete both the worktree and the unmerged branch."
                        } else {
                            "Branch '${task.branchName}' has unmerged commits.\n\n" +
                                "Choose whether to remove only the worktree folder (keeping the branch for later merge), " +
                                "or permanently delete both the worktree and the unmerged branch."
                        }
                        val choice = Messages.showYesNoCancelDialog(
                            project,
                            message,
                            "Clean Worktree (${task.taskId})",
                            "Remove Worktree Only (Keep Branch)",
                            "Delete Worktree & Unmerged Branch",
                            "Cancel",
                            Messages.getWarningIcon(),
                        )
                        when (choice) {
                            Messages.YES -> {
                                ApplicationManager.getApplication().executeOnPooledThread {
                                    if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                                    runCleanWorktree(task.taskId, deleteBranch = false, forceDeleteBranch = false)
                                }
                            }
                            Messages.NO -> {
                                ApplicationManager.getApplication().executeOnPooledThread {
                                    if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                                    runCleanWorktree(task.taskId, deleteBranch = true, forceDeleteBranch = true)
                                }
                            }
                            else -> Unit
                        }
                    } else {
                        val choice = Messages.showYesNoDialog(
                            project,
                            "Worktree for '${task.branchName}' has uncommitted changes.\n\n" +
                                "Cleaning the worktree will permanently discard uncommitted changes and delete the branch.",
                            "Clean Worktree (${task.taskId})",
                            "Delete Worktree & Branch",
                            "Cancel",
                            Messages.getWarningIcon(),
                        )
                        if (choice == Messages.YES) {
                            ApplicationManager.getApplication().executeOnPooledThread {
                                if (disposed.get() || project.isDisposed) return@executeOnPooledThread
                                runCleanWorktree(task.taskId, deleteBranch = true, forceDeleteBranch = false)
                            }
                        }
                    }
                }, ModalityState.any())
            }
        }

        val detailTop = JPanel(BorderLayout()).apply {
            minimumSize = Dimension(0, 0)
            add(actionBar, BorderLayout.NORTH)
            add(metadataPanel, BorderLayout.CENTER)
            add(permissionBar, BorderLayout.SOUTH)
        }

        val detailPanel = JPanel(BorderLayout()).apply {
            minimumSize = Dimension(0, 0)
            add(detailTop, BorderLayout.NORTH)
            add(logScrollPane, BorderLayout.CENTER)
            var lastWidth = -1
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent?) {
                    if (width > 0 && width != lastWidth) {
                        lastWidth = width
                        detailTop.revalidate()
                    }
                }
            })
        }

        val taskListScrollPane = JBScrollPane(taskList).apply {
            minimumSize = Dimension(0, 0)
        }
        val leftPanel = JPanel(BorderLayout(0, 4)).apply {
            minimumSize = Dimension(0, 0)
            border = BorderFactory.createEmptyBorder(4, 4, 4, 4)
            add(searchField, BorderLayout.NORTH)
            add(taskListScrollPane, BorderLayout.CENTER)
        }

        val splitter = JBSplitter(false, 0.28f).apply {
            setHonorComponentsMinimumSize(false)
            splitterProportionKey = "dev.zaher.hub.executors.splitter"
            firstComponent = leftPanel
            secondComponent = detailPanel
        }

        add(topBar, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)

        // Subscribe before initial refresh so no task transition between snapshot and registration is missed
        coordinator.addListener(this)
        renderProfileBadge()
        refreshOrphanCountAsync()
        onTasksChanged(coordinator.listTasks())
    }

    override fun onTasksChanged(tasks: List<TaskRecord>) {
        if (disposed.get()) return
        if (!refreshPending.compareAndSet(false, true)) return
        ApplicationManager.getApplication().invokeLater({
            refreshPending.set(false)
            if (disposed.get() || project.isDisposed) return@invokeLater
            applyTasksOnEdt(coordinator.listTasks())
        }, ModalityState.any())
    }

    override fun onLogAppended(taskId: String, chunk: String) {
        if (disposed.get()) return
        if (selectedTaskId.get() == taskId) {
            pendingLogChunks.offer(chunk)
            scheduleLogFlush()
        }
    }

    private fun scheduleLogFlush() {
        if (disposed.get()) return
        if (!logFlushScheduled.compareAndSet(false, true)) return
        if (SwingUtilities.isEventDispatchThread()) {
            if (disposed.get() || project.isDisposed) {
                logFlushScheduled.set(false)
                return
            }
            logFlushTimer.restart()
        } else {
            ApplicationManager.getApplication().invokeLater({
                if (disposed.get() || project.isDisposed) {
                    logFlushScheduled.set(false)
                    return@invokeLater
                }
                logFlushTimer.restart()
            }, ModalityState.any())
        }
    }

    private fun applyTasksOnEdt(tasks: List<TaskRecord>) {
        cachedTasks = tasks
        rebuildTaskListFromCache()
    }

    private fun rebuildTaskListFromCache() {
        val prevSelectedId = selectedTaskId.get()
        val query = searchField.text.orEmpty()
        val rows = buildTaskListRows(cachedTasks, query, collapsedGroups)
        taskList.emptyText.text = if (query.isNotBlank()) "No matching Hub tasks" else "No Hub tasks yet"

        if (rows != lastRenderedRows) {
            lastRenderedRows = rows
            suppressSelectionEvents = true
            try {
                listModel.clear()
                if (rows.isNotEmpty()) {
                    listModel.addAll(rows)
                }

                val taskIndices = rows.mapIndexedNotNull { idx, row ->
                    if (row is TaskListRow.TaskItem) idx to row.task.taskId else null
                }
                val newIdx = when {
                    prevSelectedId != null -> taskIndices.firstOrNull { it.second == prevSelectedId }?.first
                        ?: taskIndices.firstOrNull()?.first
                        ?: -1
                    taskIndices.isNotEmpty() -> taskIndices.first().first
                    else -> -1
                }

                if (newIdx >= 0) {
                    taskList.selectedIndex = newIdx
                } else {
                    taskList.clearSelection()
                }
            } finally {
                suppressSelectionEvents = false
            }
        }

        val visibleSelectedId = (taskList.selectedValue as? TaskListRow.TaskItem)?.task?.taskId
        val nextId = visibleSelectedId ?: prevSelectedId?.takeIf { id -> cachedTasks.any { it.taskId == id } }
        val selectionChanged = selectedTaskId.getAndSet(nextId) != nextId
        renderProfileBadge()
        refreshSelectedTaskDetails(reloadFullLog = selectionChanged)
    }

    private fun currentSelectedTask(): TaskRecord? {
        (taskList.selectedValue as? TaskListRow.TaskItem)?.task?.let { return it }
        val id = selectedTaskId.get() ?: return null
        return cachedTasks.firstOrNull { it.taskId == id }
    }

    private fun runCleanWorktree(taskId: String, deleteBranch: Boolean, forceDeleteBranch: Boolean) {
        runCatching {
            coordinator.cleanWorktree(taskId, deleteBranch = deleteBranch, forceDeleteBranch = forceDeleteBranch)
        }.onFailure { err ->
            ApplicationManager.getApplication().invokeLater({
                if (disposed.get() || project.isDisposed) return@invokeLater
                Messages.showErrorDialog(
                    project,
                    err.message ?: err.javaClass.simpleName,
                    "Clean Worktree Failed",
                )
            }, ModalityState.any())
        }
        refreshOrphanCountAsync()
    }

    private fun refreshOrphanCountAsync() {
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed.get() || project.isDisposed) return@executeOnPooledThread
            val count = coordinator.findOrphanedWorktrees().size
            cachedOrphanCount.set(count)
            ApplicationManager.getApplication().invokeLater({
                if (!disposed.get() && !project.isDisposed) renderProfileBadge()
            }, ModalityState.any())
        }
    }

    private fun renderProfileBadge() {
        val cfg = HubProjectSettings.getInstance(project).effectiveConfig()
        val agent = cfg.executorAgentId.ifBlank { "Auto" }
        val model = cfg.executorModelId.ifBlank { "default" }
        val orphans = cachedOrphanCount.get()
        val orphanText = if (orphans > 0) " | $orphans orphaned worktree(s)" else ""
        profileBadge.text = " Executor: $agent ($model) | max ${cfg.maxParallelExecutors}$orphanText"
        cleanOrphansButton.isVisible = orphans > 0
        syncForceCleanCheckbox(cfg.forceDeleteUnmergedWorktrees)
    }

    private fun syncForceCleanCheckbox(
        enabled: Boolean = HubProjectSettings.getInstance(project).effectiveConfig().forceDeleteUnmergedWorktrees,
    ) {
        if (forceCleanCheckBox.isSelected == enabled) return
        suppressForceCleanEvents = true
        try {
            forceCleanCheckBox.isSelected = enabled
        } finally {
            suppressForceCleanEvents = false
        }
    }

    private fun refreshSelectedTaskDetails(reloadFullLog: Boolean) {
        val task = currentSelectedTask()
        viewDiffButton.isEnabled = task != null && !task.worktreeCleaned &&
            (task.filesChanged.isNotEmpty() || task.changedFiles.isNotEmpty())
        copyPathButton.isEnabled = task != null
        retryTaskButton.isEnabled = task != null && task.state == TaskState.FAILED && !task.worktreeCleaned
        mergeBranchButton.isEnabled = task != null && !task.worktreeCleaned &&
            (task.state == TaskState.COMPLETED || task.state == TaskState.APPROVED) &&
            task.branchName.startsWith("hub/")
        cancelTaskButton.isEnabled = task != null && (
            task.state == TaskState.RUNNING || task.state == TaskState.QUEUED || task.state == TaskState.WAITING_INPUT
            )
        cleanWorktreeButton.isEnabled = task != null && !task.worktreeCleaned

        if (task != null) {
            val modelDisplay = task.modelId?.takeIf { it.isNotBlank() } ?: "default"
            val fileCount = maxOf(task.filesChanged.size, task.changedFiles.size)
            val dirtyTag = if (task.hasUncommittedChanges) " (uncommitted)" else ""
            val cleanedTag = if (task.worktreeCleaned) " [cleaned]" else ""
            val sessionTag = task.sessionTitle?.takeIf { it.isNotBlank() }?.let { "Chat: $it | " }.orEmpty()
            metadataPrimaryLabel.text =
                "${sessionTag}Branch: ${task.branchName} | Agent: ${task.agentId} ($modelDisplay) | Files changed: $fileCount$dirtyTag$cleanedTag"
            metadataPathLabel.text = "Worktree: ${task.worktreePath}"

            val errMsg = task.errorMessage?.takeIf { it.isNotBlank() }
            val summaryMsg = task.summary?.takeIf { it.isNotBlank() }
            when {
                errMsg != null -> {
                    metadataBannerLabel.text = "Error: ${errMsg.replace('\n', ' ').take(300)}"
                    metadataBannerLabel.foreground = JBColor.RED
                    metadataBannerLabel.isVisible = true
                }
                summaryMsg != null -> {
                    metadataBannerLabel.text = "Summary: ${summaryMsg.replace('\n', ' ').take(300)}"
                    metadataBannerLabel.foreground = UIManager.getColor("Label.foreground")
                    metadataBannerLabel.isVisible = true
                }
                else -> {
                    metadataBannerLabel.text = ""
                    metadataBannerLabel.isVisible = false
                }
            }
            metadataPanel.isVisible = true
        } else {
            metadataPanel.isVisible = false
        }
        metadataPanel.revalidate()
        metadataPanel.parent?.revalidate()
        metadataPanel.repaint()

        val perm = task?.pendingPermission
        val nextPermissionKey = if (task != null && perm != null) task.taskId to perm else null
        if (nextPermissionKey != renderedPermissionKey) {
            renderedPermissionKey = nextPermissionKey
            permissionButtonsBar.removeAll()
            if (task != null && perm != null) {
                val kindTag = perm.kind?.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
                val detailSuffix = perm.details?.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
                permissionPromptArea.text = "Approval needed$kindTag: ${perm.title}$detailSuffix"
                val buttons = mutableListOf<JButton>()
                val disableAll = { buttons.forEach { it.isEnabled = false } }
                for (opt in perm.options) {
                    val optKindSuffix = opt.kind?.takeIf { it.isNotBlank() && !opt.name.contains(it, ignoreCase = true) }
                        ?.let { " ($it)" }
                        .orEmpty()
                    val btn = JButton("${opt.name}$optKindSuffix").disableHtml().apply {
                        addActionListener {
                            disableAll()
                            coordinator.resolvePermission(task.taskId, opt.optionId, expectedRequestId = perm.requestId)
                        }
                    }
                    buttons.add(btn)
                    permissionButtonsBar.add(btn)
                }
                val denyBtn = JButton("Deny").disableHtml().apply {
                    addActionListener {
                        disableAll()
                        coordinator.resolvePermission(task.taskId, null, expectedRequestId = perm.requestId)
                    }
                }
                buttons.add(denyBtn)
                permissionButtonsBar.add(denyBtn)
                permissionBar.isVisible = true
            } else {
                permissionPromptArea.text = ""
                permissionBar.isVisible = false
            }
            permissionButtonsBar.revalidate()
            permissionBar.revalidate()
            permissionBar.parent?.revalidate()
            permissionBar.repaint()
        }

        if (reloadFullLog || task == null) {
            pendingLogChunks.clear()
            val gen = logLoadGeneration.incrementAndGet()
            if (task == null) {
                logLoading = false
                if (logArea.text != EMPTY_LOG_TEXT) {
                    logArea.text = EMPTY_LOG_TEXT
                    logArea.caretPosition = logArea.document.length
                }
            } else {
                val cached = coordinator.getCachedLog(task.taskId)
                if (cached != null) {
                    logLoading = false
                    applyFullLogText(cached)
                } else {
                    logLoading = true
                    logArea.text = "Loading executor log..."
                    logArea.caretPosition = 0
                    val targetTaskId = task.taskId
                    ApplicationManager.getApplication().executeOnPooledThread {
                        if (disposed.get() || project.isDisposed || logLoadGeneration.get() != gen) {
                            return@executeOnPooledThread
                        }
                        val loaded = coordinator.getLog(targetTaskId)
                        ApplicationManager.getApplication().invokeLater({
                            if (disposed.get() || project.isDisposed) return@invokeLater
                            if (logLoadGeneration.get() != gen || selectedTaskId.get() != targetTaskId) {
                                return@invokeLater
                            }
                            pendingLogChunks.clear()
                            logLoading = false
                            // Prefer the now-cached in-memory buffer so chunks appended during disk load are not lost or duplicated.
                            val latest = coordinator.getCachedLog(targetTaskId) ?: loaded
                            applyFullLogText(latest)
                        }, ModalityState.any())
                    }
                }
            }
        }
    }

    private fun applyFullLogText(rawText: String) {
        val bounded = if (rawText.length > MAX_DOC_CHARS) {
            rawText.substring(rawText.length - TRIM_TARGET_CHARS)
        } else {
            rawText
        }
        logArea.text = bounded
        logArea.caretPosition = logArea.document.length
    }

    private fun flushPendingLogChunks() {
        logFlushScheduled.set(false)
        if (disposed.get() || project.isDisposed || logLoading) return
        val (delta, hasMore) = pendingLogChunks.pollBatch(MAX_LOG_FLUSH_CHARS)
        if (delta.isEmpty()) return

        val stickToBottom = isScrolledNearBottom()
        logArea.append(delta)

        val doc = logArea.document
        if (doc.length > MAX_DOC_CHARS) {
            runCatching { doc.remove(0, doc.length - TRIM_TARGET_CHARS) }
        }
        if (stickToBottom) {
            logArea.caretPosition = doc.length
        }
        if (hasMore || !pendingLogChunks.isEmpty()) {
            scheduleLogFlush()
        }
    }

    private fun isScrolledNearBottom(): Boolean {
        val bar = logScrollPane.verticalScrollBar ?: return true
        return bar.value + bar.visibleAmount >= bar.maximum - 40
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        logFlushTimer.stop()
        searchDebounceTimer.stop()
        logLoadGeneration.incrementAndGet()
        pendingLogChunks.clear()
        coordinator.removeListener(this)
    }

    private fun <T : JComponent> T.disableHtml(): T = apply {
        putClientProperty("html.disable", true)
    }

    companion object {
        private const val MAX_DOC_CHARS = 200_000
        private const val TRIM_TARGET_CHARS = 120_000
        private const val MAX_PENDING_LOG_CHARS = 256_000
        private const val MAX_LOG_FLUSH_CHARS = 32_768
        private const val LOG_FLUSH_DELAY_MS = 32
        private const val SEARCH_DEBOUNCE_MS = 150
        private const val EMPTY_LOG_TEXT = "No active Hub tasks. Start \$orch <goal> in PhpStorm AI Chat."
    }
}

internal class BoundedLogChunkQueue(private val maxBufferedChars: Int) {
    private val lock = Any()
    private val chunks = ArrayDeque<String>()
    private var bufferedChars = 0

    fun offer(chunk: String) {
        if (chunk.isEmpty()) return
        synchronized(lock) {
            if (chunk.length >= maxBufferedChars) {
                chunks.clear()
                chunks.addLast(chunk.substring(chunk.length - maxBufferedChars))
                bufferedChars = maxBufferedChars
                return
            }
            chunks.addLast(chunk)
            bufferedChars += chunk.length
            while (bufferedChars > maxBufferedChars && chunks.size > 1) {
                bufferedChars -= chunks.removeFirst().length
            }
        }
    }

    fun pollBatch(maxChars: Int): Pair<String, Boolean> = synchronized(lock) {
        if (chunks.isEmpty() || maxChars <= 0) return@synchronized "" to chunks.isNotEmpty()
        val first = chunks.first()
        if (first.length > maxChars) {
            chunks.removeFirst()
            val head = first.substring(0, maxChars)
            val tail = first.substring(maxChars)
            chunks.addFirst(tail)
            bufferedChars -= maxChars
            return@synchronized head to true
        }
        val sb = StringBuilder(minOf(bufferedChars, maxChars))
        while (chunks.isNotEmpty()) {
            val next = chunks.first()
            if (sb.isNotEmpty() && sb.length + next.length > maxChars) break
            chunks.removeFirst()
            bufferedChars -= next.length
            sb.append(next)
        }
        sb.toString() to chunks.isNotEmpty()
    }

    fun clear() = synchronized(lock) {
        chunks.clear()
        bufferedChars = 0
    }

    fun isEmpty(): Boolean = synchronized(lock) { chunks.isEmpty() }
}

internal const val DEFAULT_SESSION_GROUP = "General"
private val SEARCH_WHITESPACE_REGEX = Regex("\\s+")
private const val MAX_SEARCH_SUMMARY_CHARS = 2_000

internal sealed interface TaskListRow {
    data class GroupHeader(
        val groupKey: String,
        val displayTitle: String,
        val taskCount: Int,
        val collapsed: Boolean,
    ) : TaskListRow

    data class TaskItem(val task: TaskRecord) : TaskListRow
}

internal fun buildTaskListRows(
    tasks: List<TaskRecord>,
    rawQuery: String,
    collapsedGroups: Set<String> = emptySet(),
): List<TaskListRow> {
    val tokens = rawQuery.trim().lowercase().split(SEARCH_WHITESPACE_REGEX).filter { it.isNotEmpty() }
    val filtered = if (tokens.isEmpty()) {
        tasks
    } else {
        tasks.filter { task ->
            val haystack = buildString {
                append(task.taskId).append(' ')
                append(task.title).append(' ')
                task.sessionTitle?.let { append(it).append(' ') }
                append(task.branchName).append(' ')
                append(task.state.name).append(' ')
                append(task.agentId).append(' ')
                task.modelId?.let { append(it).append(' ') }
                task.summary?.let { append(it.take(MAX_SEARCH_SUMMARY_CHARS)) }
            }.lowercase()
            tokens.all { haystack.contains(it) }
        }
    }
    if (filtered.isEmpty()) return emptyList()

    val grouped = filtered.groupBy { task ->
        task.sessionTitle?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SESSION_GROUP
    }
    val orderedGroups = grouped.entries.sortedByDescending { (_, groupTasks) ->
        groupTasks.maxOf { it.updatedAtMs }
    }

    val rows = ArrayList<TaskListRow>(filtered.size + orderedGroups.size)
    val searching = tokens.isNotEmpty()
    for ((groupKey, groupTasks) in orderedGroups) {
        val collapsed = !searching && groupKey in collapsedGroups
        rows.add(
            TaskListRow.GroupHeader(
                groupKey = groupKey,
                displayTitle = groupKey,
                taskCount = groupTasks.size,
                collapsed = collapsed,
            ),
        )
        if (!collapsed) {
            for (task in groupTasks.sortedByDescending { it.createdAtMs }) {
                rows.add(TaskListRow.TaskItem(task))
            }
        }
    }
    return rows
}

internal class WrappingLabelArea : JBTextArea() {
    init {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = BorderFactory.createEmptyBorder(1, 0, 1, 0)
        font = UIManager.getFont("Label.font") ?: Font(Font.SANS_SERIF, Font.PLAIN, 12)
        putClientProperty("html.disable", true)
        alignmentX = Component.LEFT_ALIGNMENT
    }

    override fun getMinimumSize(): Dimension {
        val pref = preferredSize
        return Dimension(0, pref.height)
    }

    override fun getPreferredSize(): Dimension {
        val availWidth = availableWidth()
        if (availWidth > 0) {
            val ins = insets
            val contentW = (availWidth - ins.left - ins.right).coerceAtLeast(1)
            val rootView = (ui as? TextUI)?.getRootView(this)
            if (rootView != null) {
                rootView.setSize(contentW.toFloat(), Short.MAX_VALUE.toFloat())
                val h = ceil(rootView.getPreferredSpan(View.Y_AXIS).toDouble()).toInt() + ins.top + ins.bottom
                return Dimension(availWidth, h.coerceAtLeast(1))
            }
        }
        val d = super.getPreferredSize()
        return Dimension(0, d.height)
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

    private fun availableWidth(): Int {
        var c: Component? = parent
        var insetX = 0
        while (c != null) {
            if (c is JComponent) {
                val ins = c.insets
                insetX += ins.left + ins.right
            }
            if (c.width > 0) {
                return (c.width - insetX).coerceAtLeast(1)
            }
            c = c.parent
        }
        return 0
    }
}
