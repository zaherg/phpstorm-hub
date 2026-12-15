package dev.zaher.hub.coordinator

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.zaher.hub.acp.AcpExecutorRunner
import dev.zaher.hub.acp.AcpExecutorSession
import dev.zaher.hub.discovery.AcpDiscoveryService
import dev.zaher.hub.domain.ApprovalPolicy
import dev.zaher.hub.domain.DiscoveredAgent
import dev.zaher.hub.domain.ExecutorProfile
import dev.zaher.hub.domain.PendingPermission
import dev.zaher.hub.domain.TaskRecord
import dev.zaher.hub.domain.TaskState
import dev.zaher.hub.domain.WorktreeBootstrapConfig
import dev.zaher.hub.git.HubWorktreeManager
import dev.zaher.hub.git.OrphanedWorktree
import dev.zaher.hub.settings.HubProjectSettings
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

interface HubStateListener {
    fun onTasksChanged(tasks: List<TaskRecord>)
    fun onLogAppended(taskId: String, chunk: String)
}

/**
 * Project coordinator owning task state, worktrees, live ACP executor sessions,
 * and persistent task/log history stored outside the repository under IntelliJ's system path.
 */
@Service(Service.Level.PROJECT)
class HubCoordinatorService(
    private val project: Project?,
    private val repoRootProvider: () -> Path,
    private val configProvider: () -> Triple<ExecutorProfile, WorktreeBootstrapConfig, ApprovalPolicy>,
    private val agentResolver: (String) -> DiscoveredAgent?,
    private val worktreeManager: HubWorktreeManager = HubWorktreeManager(),
    private val runner: AcpExecutorRunner = AcpExecutorRunner(),
    private val historyStore: HubHistoryStore? = null,
    private val projectTrustChecker: () -> Boolean = { project == null || TrustedProjects.isProjectTrusted(project) },
    private val loadHistoryAsync: Boolean = false,
) : Disposable {
    @Suppress("unused")
    constructor(project: Project) : this(
        project = project,
        repoRootProvider = {
            val base = project.basePath ?: throw IllegalStateException("Project has no basePath")
            Path.of(base)
        },
        configProvider = {
            val cfg = HubProjectSettings.getInstance(project).effectiveConfig()
            Triple(cfg.toExecutorProfile(), cfg.toWorktreeBootstrap(), cfg.toApprovalPolicy())
        },
        agentResolver = { requestedId ->
            val cfg = HubProjectSettings.getInstance(project).effectiveConfig()
            val agents = service<AcpDiscoveryService>().discover(cfg.toCustomAgents())
            if (requestedId.isNotBlank()) {
                agents.firstOrNull { it.id == requestedId || it.displayName.equals(requestedId, ignoreCase = true) }
            } else {
                agents.firstOrNull { it.authMode.canSpawnDirectly }
            }
        },
        historyStore = project.basePath?.let { HubHistoryStore.forProjectRoot(Path.of(it)) },
        loadHistoryAsync = true,
    )

    private val tasks = ConcurrentHashMap<String, TaskRecord>()
    private val restoredTaskIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val baseBranches = ConcurrentHashMap<String, String>()
    private val sessions = ConcurrentHashMap<String, AcpExecutorSession>()
    private val logs = ConcurrentHashMap<String, StringBuilder>()
    private val dirtyLogTaskIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val logPersistScheduled: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val tasksDirty = AtomicBoolean(false)
    private val tasksPersistScheduled = AtomicBoolean(false)
    private val permissionQueues = HashMap<String, ArrayDeque<Pair<PendingPermission, CompletableFuture<String?>>>>()
    private val listeners = CopyOnWriteArrayList<HubStateListener>()
    private val workerThreadSeq = AtomicInteger(0)
    private val workerPool: ExecutorService = Executors.newFixedThreadPool(MAX_PARALLEL_WORKERS) { r ->
        Thread(r, "hub-executor-worker-${workerThreadSeq.incrementAndGet()}").apply { isDaemon = true }
    }
    private val persistenceExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hub-history-writer").apply { isDaemon = true }
    }
    private val stateLock = ReentrantLock()
    private val stateChanged = stateLock.newCondition()
    private val disposed = AtomicBoolean(false)
    private var activeWorkers = 0
    private var configuredMaxParallel = 2
    private var sessionDispatchCount = 0

    init {
        val shouldLoadAsync = loadHistoryAsync &&
            runCatching { ApplicationManager.getApplication()?.isDispatchThread == true }.getOrDefault(false)
        if (shouldLoadAsync) {
            runCatching {
                persistenceExecutor.execute {
                    if (!disposed.get()) {
                        loadPersistedHistory(notifyListeners = true)
                    }
                }
            }
        } else {
            loadPersistedHistory(notifyListeners = false)
        }
    }

    @Volatile
    internal var permissionTimeoutMillis: Long = TimeUnit.MINUTES.toMillis(30)

    fun addListener(listener: HubStateListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: HubStateListener) {
        listeners.remove(listener)
    }

    fun listTasks(): List<TaskRecord> =
        tasks.values.sortedBy { it.createdAtMs }

    fun getTask(taskId: String): TaskRecord? = tasks[taskId]

    fun getBaseBranch(taskId: String): String = baseBranches[taskId] ?: "HEAD"

    fun getCachedLog(taskId: String): String? {
        logs[taskId]?.let { return synchronized(it) { it.toString() } }
        return if (historyStore == null) "" else null
    }

    fun getLog(taskId: String): String {
        logs[taskId]?.let { return synchronized(it) { it.toString() } }
        val loaded = historyStore?.loadLog(taskId).orEmpty()
        if (loaded.isNotEmpty() || tasks.containsKey(taskId)) {
            val created = StringBuilder(loaded)
            val sb = logs.putIfAbsent(taskId, created) ?: created
            return synchronized(sb) { sb.toString() }
        }
        return ""
    }

    fun findOrphanedWorktrees(): List<OrphanedWorktree> {
        if (!isProjectTrusted()) return emptyList()
        val root = runCatching { repoRootProvider() }.getOrNull() ?: return emptyList()
        return worktreeManager.findOrphanedWorktrees(root, tasks.keys)
    }

    fun hasUnmergedCommits(taskId: String): Boolean {
        if (!isProjectTrusted()) return false
        val rec = tasks[taskId] ?: return false
        if (rec.branchName.isBlank() || rec.branchName == "HEAD") return false
        val repoRoot = runCatching { repoRootProvider() }.getOrNull() ?: return false
        return runCatching { worktreeManager.hasUnmergedCommits(repoRoot, rec.branchName) }.getOrDefault(false)
    }

    fun mergeTaskBranch(taskId: String): Pair<Boolean, String> {
        requireTrustedProject()
        val rec = stateLock.withLock {
            val current = tasks[taskId] ?: return false to "Unknown taskId: $taskId"
            if (current.worktreeCleaned) {
                return false to "Worktree for task $taskId has already been cleaned."
            }
            if (current.state != TaskState.COMPLETED && current.state != TaskState.APPROVED) {
                return false to "Task $taskId is ${current.state}; only COMPLETED or APPROVED tasks can be merged."
            }
            if (current.branchName.isBlank() || current.branchName == "HEAD" || !current.branchName.startsWith("hub/")) {
                return false to "Task $taskId does not have an isolated Hub branch to merge."
            }
            current
        }
        // Stop any live executor session before inspecting dirty state and merging so it cannot mutate the branch concurrently.
        closeSession(taskId)

        if (Files.isDirectory(rec.worktreePath)) {
            val baseRef = rec.baseCommit.ifBlank { getBaseBranch(taskId) }
            val freshGit = runCatching { worktreeManager.gitSummary(rec.worktreePath, baseRef) }.getOrNull()
                ?: return false to "Could not verify worktree status in ${rec.worktreePath} before merging."
            if (freshGit.hasUncommittedChanges) {
                return false to "Task $taskId has uncommitted changes in ${rec.worktreePath}. Commit or stash them before merging."
            }
        }
        val repoRoot = runCatching { repoRootProvider() }.getOrElse { e ->
            return false to (e.message ?: "Failed to resolve repository root")
        }
        val result = worktreeManager.mergeBranch(
            repoRoot = repoRoot,
            branchName = rec.branchName,
            expectedCommitPrefix = rec.lastCommitHash,
        )
        if (result.first) {
            appendLog(taskId, "\n[MERGED] ${result.second}\n")
        } else {
            appendLog(taskId, "\n[MERGE FAILED] ${result.second}\n")
        }
        persistLogAsync(taskId)
        notifyTasksChanged()
        return result
    }

    fun dispatchTask(
        title: String,
        instructions: String,
        sessionTitle: String? = null,
    ): TaskRecord {
        requireTrustedProject()
        checkNotDisposed()

        val trimmedTitle = title.trim()
        val trimmedInstructions = instructions.trim()
        val trimmedSessionTitle = sessionTitle?.trim()?.take(MAX_SESSION_TITLE_LENGTH)?.takeIf { it.isNotEmpty() }
        require(trimmedTitle.isNotEmpty()) { "Task title cannot be blank" }
        require(trimmedTitle.length <= MAX_TITLE_LENGTH) {
            "Task title exceeds maximum length of $MAX_TITLE_LENGTH characters"
        }
        require(trimmedInstructions.isNotEmpty()) { "Task instructions cannot be blank" }
        require(trimmedInstructions.length <= MAX_INSTRUCTIONS_LENGTH) {
            "Task instructions exceed maximum length of $MAX_INSTRUCTIONS_LENGTH characters"
        }

        val (rawProfile, bootstrap, approvalPolicy) = configProvider()
        val effectiveAgentId = rawProfile.agentId
        val agent = agentResolver(effectiveAgentId)
            ?: throw IllegalStateException(
                "No runnable installed ACP agent found for '${effectiveAgentId.ifBlank { "default" }}'. Configure one under Settings | Tools | Orchestrator Hub.",
            )
        require(agent.authMode.canSpawnDirectly) {
            "${agent.displayName} uses JetBrains AI auth and cannot be spawned directly. Pick an externally authenticated agent in Settings | Tools | Orchestrator Hub."
        }

        val effectiveProfile = rawProfile.copy(
            agentId = agent.id,
            modelId = rawProfile.modelId ?: agent.defaultModel,
        )
        syncMaxParallel(effectiveProfile.maxParallelExecutors)

        val repoRoot = repoRootProvider()
        val taskId = "t-${UUID.randomUUID().toString().substring(0, 8)}"
        val worktreePath = if (bootstrap.enabled) {
            repoRoot.resolve(HubWorktreeManager.WORKTREES_DIR_NAME).resolve(taskId)
        } else {
            repoRoot
        }

        val initial = TaskRecord(
            taskId = taskId,
            title = trimmedTitle,
            sessionTitle = trimmedSessionTitle,
            instructions = trimmedInstructions,
            state = TaskState.QUEUED,
            revision = 1,
            branchName = if (bootstrap.enabled) "hub/$taskId" else "HEAD",
            worktreePath = worktreePath,
            agentId = agent.id,
            modelId = effectiveProfile.modelId,
        )

        stateLock.withLock {
            checkNotDisposed()
            check(countActiveTasksLocked() < MAX_ACTIVE_TASKS) {
                "Active task limit ($MAX_ACTIVE_TASKS) reached. Approve, cancel, or clean worktrees for existing tasks before dispatching more."
            }
            check(sessionDispatchCount < MAX_DISPATCHES_PER_SESSION) {
                "Session dispatch limit ($MAX_DISPATCHES_PER_SESSION) reached. Ask the user to click Stop All in Hub Executors to reset the batch limit."
            }
            sessionDispatchCount++
            tasks[taskId] = initial
            logs.putIfAbsent(taskId, StringBuilder())
            evictOldTasksLocked()
            stateChanged.signalAll()
        }
        notifyTasksChanged()

        submitWorkerTask(taskId) {
            executeInitialTurn(taskId, repoRoot, agent, effectiveProfile, bootstrap, approvalPolicy)
        }
        return initial
    }

    fun requestChanges(taskId: String, feedback: String): TaskRecord {
        requireTrustedProject()
        checkNotDisposed()

        val trimmedFeedback = feedback.trim()
        require(trimmedFeedback.isNotEmpty()) { "Review feedback cannot be blank" }
        require(trimmedFeedback.length <= MAX_FEEDBACK_LENGTH) {
            "Review feedback exceeds maximum length of $MAX_FEEDBACK_LENGTH characters"
        }

        val (rawProfile, _, approvalPolicy) = configProvider()
        val effectiveAgentId = rawProfile.agentId
        val configuredAgent = agentResolver(effectiveAgentId)
            ?: throw IllegalStateException(
                "No runnable installed ACP agent found for '${effectiveAgentId.ifBlank { "default" }}'. Configure one under Settings | Tools | Orchestrator Hub.",
            )
        require(configuredAgent.authMode.canSpawnDirectly) {
            "${configuredAgent.displayName} uses JetBrains AI auth and cannot be spawned directly. Pick an externally authenticated agent in Settings | Tools | Orchestrator Hub."
        }
        val effectiveProfile = rawProfile.copy(
            agentId = configuredAgent.id,
            modelId = rawProfile.modelId ?: configuredAgent.defaultModel,
        )
        syncMaxParallel(effectiveProfile.maxParallelExecutors)

        var mismatchedSessionToClose: AcpExecutorSession? = null
        val updated = stateLock.withLock {
            checkNotDisposed()
            val existing = tasks[taskId] ?: throw IllegalArgumentException("Unknown taskId: $taskId")
            require(existing.state == TaskState.COMPLETED || existing.state == TaskState.FAILED) {
                "Task $taskId is ${existing.state}; only COMPLETED or FAILED tasks accept request_changes."
            }
            require(existing.revision < MAX_REVISIONS_PER_TASK) {
                "Task $taskId reached the maximum revision cap ($MAX_REVISIONS_PER_TASK). Pause and escalate to the user."
            }
            if (existing.state == TaskState.FAILED && isRateLimitOrAuthError(existing.errorMessage)) {
                throw IllegalStateException(
                    "Task $taskId failed with a rate-limit, quota, or authentication error (${existing.errorMessage}). Stop automatic retries and escalate to the user.",
                )
            }
            require(!existing.worktreeCleaned && Files.isDirectory(existing.worktreePath)) {
                "Worktree for task $taskId has been cleaned or no longer exists."
            }
            if (existing.taskId in restoredTaskIds) {
                check(countActiveTasksLocked() < MAX_ACTIVE_TASKS) {
                    "Active task limit ($MAX_ACTIVE_TASKS) reached. Approve, cancel, or clean worktrees for existing tasks before reviving more."
                }
            }
            check(sessionDispatchCount < MAX_DISPATCHES_PER_SESSION) {
                "Session dispatch limit ($MAX_DISPATCHES_PER_SESSION) reached. Ask the user to click Stop All in Hub Executors to reset the batch limit."
            }
            sessionDispatchCount++

            val profileChanged = existing.agentId != effectiveProfile.agentId || existing.modelId != effectiveProfile.modelId
            if (profileChanged) {
                mismatchedSessionToClose = sessions.remove(taskId)
            }
            val next = existing.copy(
                state = TaskState.QUEUED,
                revision = existing.revision + 1,
                agentId = effectiveProfile.agentId,
                modelId = effectiveProfile.modelId,
                acpSessionId = if (profileChanged) null else existing.acpSessionId,
                summary = null,
                errorMessage = null,
                pendingPermission = null,
                updatedAtMs = System.currentTimeMillis(),
            )
            tasks[taskId] = next
            restoredTaskIds.remove(taskId)
            stateChanged.signalAll()
            next
        }
        mismatchedSessionToClose?.let { runCatching { it.close() } }
        notifyTasksChanged()
        appendLog(taskId, "\n--- Revision ${updated.revision} feedback ---\n$trimmedFeedback\n")

        submitWorkerTask(taskId) {
            executeRevisionTurn(taskId, trimmedFeedback, effectiveProfile, approvalPolicy)
        }
        return updated
    }

    fun retryTask(taskId: String): TaskRecord {
        requireTrustedProject()
        checkNotDisposed()

        val existingSnapshot = stateLock.withLock {
            checkNotDisposed()
            val existing = tasks[taskId] ?: throw IllegalArgumentException("Unknown taskId: $taskId")
            require(existing.state == TaskState.FAILED) {
                "Task $taskId is ${existing.state}; only FAILED tasks can be retried."
            }
            require(!existing.worktreeCleaned) {
                "Worktree for task $taskId has been cleaned and cannot be retried."
            }
            existing
        }

        val (rawProfile, bootstrap, approvalPolicy) = configProvider()
        val agent = agentResolver(existingSnapshot.agentId)
            ?: throw IllegalStateException("Agent '${existingSnapshot.agentId}' is no longer installed.")
        require(agent.authMode.canSpawnDirectly) {
            "${agent.displayName} uses JetBrains AI auth and cannot be spawned directly. Pick an externally authenticated agent in Settings | Tools | Orchestrator Hub."
        }
        val effectiveProfile = rawProfile.copy(
            agentId = agent.id,
            modelId = existingSnapshot.modelId ?: rawProfile.modelId ?: agent.defaultModel,
        )
        syncMaxParallel(effectiveProfile.maxParallelExecutors)
        val repoRoot = repoRootProvider()

        closeSession(taskId)

        val updated = stateLock.withLock {
            checkNotDisposed()
            val current = tasks[taskId] ?: throw IllegalArgumentException("Unknown taskId: $taskId")
            require(current.state == TaskState.FAILED) {
                "Task $taskId is ${current.state}; only FAILED tasks can be retried."
            }
            require(current.revision < MAX_REVISIONS_PER_TASK) {
                "Task $taskId reached the maximum revision cap ($MAX_REVISIONS_PER_TASK)."
            }
            require(!current.worktreeCleaned) {
                "Worktree for task $taskId has been cleaned and cannot be retried."
            }
            val next = current.copy(
                state = TaskState.QUEUED,
                revision = current.revision + 1,
                summary = null,
                errorMessage = null,
                pendingPermission = null,
                updatedAtMs = System.currentTimeMillis(),
            )
            tasks[taskId] = next
            restoredTaskIds.remove(taskId)
            stateChanged.signalAll()
            next
        }
        notifyTasksChanged()
        appendLog(taskId, "\n--- Retry (revision ${updated.revision}) ---\n")

        val isSameRoot = runCatching {
            updated.worktreePath.toRealPath() == repoRoot.toRealPath()
        }.getOrDefault(false)
        val hasReadyWorktree = isSameRoot || isIsolatedWorktreePath(repoRoot, updated.worktreePath)

        submitWorkerTask(taskId) {
            if (hasReadyWorktree) {
                executeRevisionTurn(taskId, feedback = null, effectiveProfile, approvalPolicy)
            } else {
                executeInitialTurn(taskId, repoRoot, agent, effectiveProfile, bootstrap, approvalPolicy)
            }
        }
        return updated
    }

    fun approveTask(taskId: String): TaskRecord {
        requireTrustedProject()
        var sessionToClose: AcpExecutorSession? = null
        val approved = stateLock.withLock {
            val existing = tasks[taskId] ?: throw IllegalArgumentException("Unknown taskId: $taskId")
            require(existing.state == TaskState.COMPLETED) {
                "Task $taskId is ${existing.state}; only COMPLETED tasks can be approved."
            }
            val next = existing.copy(
                state = TaskState.APPROVED,
                pendingPermission = null,
                updatedAtMs = System.currentTimeMillis(),
            )
            tasks[taskId] = next
            sessionToClose = sessions.remove(taskId)
            evictOldTasksLocked()
            stateChanged.signalAll()
            next
        }
        sessionToClose?.let { runCatching { it.close() } }
        notifyTasksChanged()
        return approved
    }

    fun cancelTask(taskId: String): TaskRecord? {
        // Mark CANCELLED atomically before killing the process so worker catch blocks never overwrite CANCELLED with FAILED
        var drainedFutures: List<CompletableFuture<String?>> = emptyList()
        var sessionToClose: AcpExecutorSession? = null
        val cancelled = stateLock.withLock {
            val existing = tasks[taskId] ?: return null
            if (existing.state.isTerminal) return existing
            val next = existing.copy(
                state = TaskState.CANCELLED,
                pendingPermission = null,
                updatedAtMs = System.currentTimeMillis(),
            )
            tasks[taskId] = next
            drainedFutures = drainPermissionsLocked(taskId)
            sessionToClose = sessions.remove(taskId)
            evictOldTasksLocked()
            stateChanged.signalAll()
            next
        }
        for (future in drainedFutures) {
            future.complete(null)
        }
        sessionToClose?.let {
            runCatching { it.cancel() }
            runCatching { it.close() }
        }
        persistLogAsync(taskId)
        notifyTasksChanged()
        return cancelled
    }

    fun finishSession(resetDispatchBudget: Boolean = false): List<TaskRecord> {
        val drainedFutures = mutableListOf<CompletableFuture<String?>>()
        val sessionsToCancelAndClose = mutableListOf<AcpExecutorSession>()
        val sessionsToCloseOnly = mutableListOf<AcpExecutorSession>()
        val cancelledTaskIds = mutableListOf<String>()
        var changed = false

        stateLock.withLock {
            val now = System.currentTimeMillis()
            for ((taskId, rec) in tasks.entries.toList()) {
                if (rec.state.isTerminal) continue
                if (rec.state == TaskState.RUNNING || rec.state == TaskState.QUEUED || rec.state == TaskState.WAITING_INPUT) {
                    tasks[taskId] = rec.copy(
                        state = TaskState.CANCELLED,
                        pendingPermission = null,
                        updatedAtMs = now,
                    )
                    drainedFutures.addAll(drainPermissionsLocked(taskId))
                    sessions.remove(taskId)?.let { sessionsToCancelAndClose.add(it) }
                    cancelledTaskIds.add(taskId)
                    changed = true
                } else {
                    sessions.remove(taskId)?.let { sessionsToCloseOnly.add(it) }
                }
            }
            if (resetDispatchBudget) {
                sessionDispatchCount = 0
            }
            if (changed) {
                evictOldTasksLocked()
                stateChanged.signalAll()
            }
        }

        for (future in drainedFutures) {
            future.complete(null)
        }

        val closeFutures = buildList {
            for (session in sessionsToCancelAndClose) {
                add(
                    CompletableFuture.runAsync {
                        runCatching { session.cancel() }
                        runCatching { session.close() }
                    },
                )
            }
            for (session in sessionsToCloseOnly) {
                add(
                    CompletableFuture.runAsync {
                        runCatching { session.close() }
                    },
                )
            }
        }
        if (closeFutures.isNotEmpty()) {
            runCatching {
                CompletableFuture.allOf(*closeFutures.toTypedArray()).get(5, TimeUnit.SECONDS)
            }
        }

        for (taskId in cancelledTaskIds) {
            persistLogAsync(taskId)
        }
        if (changed) {
            notifyTasksChanged()
        }
        return listTasks()
    }

    fun cleanWorktree(
        taskId: String,
        deleteBranch: Boolean = false,
        forceDeleteBranch: Boolean = false,
    ) {
        requireTrustedProject()
        val rec = tasks[taskId] ?: return
        if (rec.state == TaskState.RUNNING || rec.state == TaskState.QUEUED || rec.state == TaskState.WAITING_INPUT) {
            cancelTask(taskId)
        } else {
            closeSession(taskId)
        }
        val repoRoot = repoRootProvider()
        worktreeManager.removeWorktree(
            repoRoot = repoRoot,
            worktreePath = rec.worktreePath,
            branchName = rec.branchName,
            deleteBranch = deleteBranch,
            forceDeleteBranch = forceDeleteBranch,
        )
        stateLock.withLock {
            val latest = tasks[taskId]
            if (latest != null) {
                tasks[taskId] = latest.copy(
                    worktreeCleaned = true,
                    filesChanged = emptyList(),
                    changedFiles = emptyList(),
                    hasUncommittedChanges = false,
                    updatedAtMs = System.currentTimeMillis(),
                )
                evictOldTasksLocked()
                stateChanged.signalAll()
            }
        }
        baseBranches.remove(taskId)
        notifyTasksChanged()
    }

    fun cleanAllOrphanWorktrees(): Int {
        requireTrustedProject()
        val orphans = findOrphanedWorktrees()
        val repoRoot = runCatching { repoRootProvider() }.getOrNull() ?: return 0
        for (orphan in orphans) {
            worktreeManager.removeWorktree(repoRoot, orphan.worktreePath, orphan.branchName)
        }
        if (orphans.isNotEmpty()) notifyTasksChanged()
        return orphans.size
    }

    fun resolvePermission(taskId: String, optionId: String?, expectedRequestId: String? = null) {
        var resolvedFuture: CompletableFuture<String?>? = null
        var changed = false
        stateLock.withLock {
            val queue = permissionQueues[taskId]
            val peek = queue?.firstOrNull()
            if (expectedRequestId != null && peek?.first?.requestId != expectedRequestId) {
                return
            }
            val head = queue?.removeFirstOrNull()
            if (queue != null && queue.isEmpty()) {
                permissionQueues.remove(taskId)
            }
            resolvedFuture = head?.second
            val rec = tasks[taskId]
            if (rec != null && rec.state == TaskState.WAITING_INPUT) {
                val nextHead = queue?.firstOrNull()?.first
                tasks[taskId] = if (nextHead != null) {
                    rec.copy(
                        pendingPermission = nextHead,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                } else {
                    rec.copy(
                        state = TaskState.RUNNING,
                        pendingPermission = null,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                }
                stateChanged.signalAll()
                changed = true
            }
        }
        if (changed) notifyTasksChanged()
        resolvedFuture?.complete(optionId)
    }

    fun awaitReports(taskIds: List<String>, anyMode: Boolean = false, timeoutSeconds: Int = 35): Pair<String, List<TaskRecord>> {
        val ids = taskIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(ids.isNotEmpty()) { "At least one taskId is required" }
        val missing = ids.filter { !tasks.containsKey(it) }
        require(missing.isEmpty()) { "Unknown taskId(s): ${missing.joinToString(", ")}" }

        val clampedSec = timeoutSeconds.coerceIn(5, 45)
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(clampedSec.toLong())

        stateLock.withLock {
            while (true) {
                val snapshot = ids.mapNotNull { tasks[it] }
                if (disposed.get()) {
                    return "disposed" to snapshot
                }
                if (snapshot.any { it.state == TaskState.WAITING_INPUT }) {
                    return "waiting_input" to snapshot
                }
                val done = if (anyMode) {
                    snapshot.any { it.state.isReportable }
                } else {
                    snapshot.all { it.state.isReportable }
                }
                if (done) {
                    return "done" to snapshot
                }
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0L) {
                    return "running" to snapshot
                }
                try {
                    stateChanged.awaitNanos(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return "interrupted" to snapshot
                }
            }
        }
    }

    private fun executeInitialTurn(
        taskId: String,
        repoRoot: Path,
        agent: DiscoveredAgent,
        profile: ExecutorProfile,
        bootstrap: WorktreeBootstrapConfig,
        approvalPolicy: ApprovalPolicy,
    ) {
        if (!acquireWorkerSlot(taskId)) return
        try {
            val current = stateLock.withLock {
                val rec = tasks[taskId]
                if (rec == null || rec.state == TaskState.CANCELLED || disposed.get()) null else rec
            } ?: return

            appendLog(taskId, "Preparing worktree for ${current.taskId}...\n")
            val wt = worktreeManager.createWorktree(repoRoot, taskId, bootstrap)

            val runningAfterWt = stateLock.withLock {
                val latest = tasks[taskId]
                if (latest == null || latest.state == TaskState.CANCELLED || disposed.get()) {
                    null
                } else {
                    baseBranches[taskId] = wt.baseBranch
                    val next = latest.copy(
                        state = TaskState.RUNNING,
                        branchName = wt.branchName,
                        baseCommit = wt.baseCommit,
                        worktreePath = wt.worktreePath,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    tasks[taskId] = next
                    stateChanged.signalAll()
                    next
                }
            } ?: return
            notifyTasksChanged()

            appendLog(taskId, "Starting ${agent.displayName} (${profile.modelId ?: "agent default"}) in ${wt.worktreePath}...\n")
            val session = runner.startSession(
                taskId = taskId,
                agent = agent,
                profile = profile,
                worktreePath = wt.worktreePath,
                approvalPolicy = approvalPolicy,
                isIsolatedWorktree = bootstrap.enabled,
                onLog = { chunk -> appendLog(taskId, chunk) },
                onPermissionRequired = { perm -> awaitUserPermission(taskId, perm) },
            )

            val runningWithSession = stateLock.withLock {
                val latest = tasks[taskId]
                if (latest == null || latest.state == TaskState.CANCELLED || disposed.get()) {
                    null
                } else {
                    sessions[taskId] = session
                    val next = latest.copy(
                        acpSessionId = session.sessionId,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    tasks[taskId] = next
                    stateChanged.signalAll()
                    next
                }
            }
            if (runningWithSession == null) {
                runCatching { session.close() }
                return
            }
            notifyTasksChanged()

            val promptText = buildExecutorTaskPrompt(runningWithSession)
            val result = session.sendPrompt(promptText)
            finishTurn(taskId, wt.worktreePath, runningAfterWt.baseCommit.ifBlank { wt.baseBranch }, result.assistantText)
        } catch (e: Exception) {
            markFailed(taskId, e)
        } finally {
            releaseWorkerSlot()
        }
    }

    private fun executeRevisionTurn(
        taskId: String,
        feedback: String?,
        profile: ExecutorProfile,
        approvalPolicy: ApprovalPolicy,
    ) {
        if (!acquireWorkerSlot(taskId)) return
        try {
            val (current, existingSession, deadSessionToClose) = stateLock.withLock {
                val rec = tasks[taskId]
                if (rec == null || rec.state == TaskState.CANCELLED || disposed.get()) {
                    Triple(null, null, null)
                } else {
                    val running = rec.copy(
                        state = TaskState.RUNNING,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    tasks[taskId] = running
                    stateChanged.signalAll()
                    val candidate = sessions[taskId]
                    if (candidate != null && !candidate.isAlive()) {
                        sessions.remove(taskId, candidate)
                        Triple(running, null, candidate)
                    } else {
                        Triple(running, candidate, null)
                    }
                }
            }
            if (current == null) return
            deadSessionToClose?.let { runCatching { it.close() } }
            notifyTasksChanged()

            val session = existingSession ?: run {
                val agent = agentResolver(current.agentId)
                    ?: throw IllegalStateException("Agent '${current.agentId}' is no longer installed.")
                require(agent.authMode.canSpawnDirectly) {
                    "${agent.displayName} uses JetBrains AI auth and cannot be spawned directly. Pick an externally authenticated agent in Settings | Tools | Orchestrator Hub."
                }
                val repoRoot = runCatching { repoRootProvider() }.getOrNull()
                val isIsolated = repoRoot != null && isIsolatedWorktreePath(repoRoot, current.worktreePath)
                val respawned = runner.startSession(
                    taskId = taskId,
                    agent = agent,
                    profile = profile.copy(agentId = agent.id, modelId = current.modelId),
                    worktreePath = current.worktreePath,
                    approvalPolicy = approvalPolicy,
                    isIsolatedWorktree = isIsolated,
                    onLog = { chunk -> appendLog(taskId, chunk) },
                    onPermissionRequired = { perm -> awaitUserPermission(taskId, perm) },
                )
                val registered = stateLock.withLock {
                    val latest = tasks[taskId]
                    if (latest == null || latest.state == TaskState.CANCELLED || disposed.get()) {
                        null
                    } else {
                        sessions[taskId] = respawned
                        val next = latest.copy(
                            acpSessionId = respawned.sessionId,
                            updatedAtMs = System.currentTimeMillis(),
                        )
                        tasks[taskId] = next
                        stateChanged.signalAll()
                        next
                    }
                }
                if (registered == null) {
                    runCatching { respawned.close() }
                    return
                }
                notifyTasksChanged()
                respawned
            }

            val promptText = if (feedback != null) {
                """
                Review feedback for revision ${current.revision} of task "${current.title}":

                $feedback

                Apply every fix in this worktree, run verification checks, commit your changes on branch `${current.branchName}` if appropriate, and reply with a concise summary of what changed and what tests passed.
                """.trimIndent()
            } else {
                buildExecutorTaskPrompt(current)
            }

            val result = session.sendPrompt(promptText)
            finishTurn(taskId, current.worktreePath, current.baseCommit.ifBlank { getBaseBranch(taskId) }, result.assistantText)
        } catch (e: Exception) {
            markFailed(taskId, e)
        } finally {
            releaseWorkerSlot()
        }
    }

    private fun finishTurn(taskId: String, worktreePath: Path, baseRef: String, assistantText: String) {
        val git = if (Files.isDirectory(worktreePath)) {
            runCatching { worktreeManager.gitSummary(worktreePath, baseRef) }.getOrNull()
        } else {
            null
        }
        val didComplete = stateLock.withLock {
            val current = tasks[taskId]
            if (current == null || current.state.isTerminal) {
                false
            } else {
                tasks[taskId] = current.copy(
                    state = TaskState.COMPLETED,
                    lastCommitHash = git?.headCommit ?: current.lastCommitHash,
                    filesChanged = git?.changedFiles ?: current.filesChanged,
                    changedFiles = git?.detailedFiles ?: current.changedFiles,
                    hasUncommittedChanges = git?.hasUncommittedChanges ?: current.hasUncommittedChanges,
                    summary = assistantText.ifBlank { "Executor finished turn." }.take(MAX_IN_MEMORY_SUMMARY_CHARS),
                    pendingPermission = null,
                    updatedAtMs = System.currentTimeMillis(),
                )
                evictOldTasksLocked()
                stateChanged.signalAll()
                true
            }
        }
        if (didComplete) {
            evictExcessIdleSessions()
            persistLogAsync(taskId)
            notifyTasksChanged()
        }
    }

    private fun evictExcessIdleSessions() {
        val toClose = mutableListOf<AcpExecutorSession>()
        stateLock.withLock {
            if (sessions.size <= configuredMaxParallel) return
            val idleIds = tasks.values
                .filter { it.state == TaskState.COMPLETED && sessions.containsKey(it.taskId) }
                .sortedBy { it.updatedAtMs }
                .map { it.taskId }
            var excess = sessions.size - configuredMaxParallel
            for (id in idleIds) {
                if (excess <= 0) break
                sessions.remove(id)?.let {
                    toClose.add(it)
                    excess--
                }
            }
        }
        for (s in toClose) {
            runCatching { s.close() }
        }
    }

    private fun isRateLimitOrAuthError(message: String?): Boolean {
        val lower = message?.lowercase() ?: return false
        return listOf("429", "rate limit", "too many requests", "quota", "403", "unauthorized", "suspended", "banned")
            .any { lower.contains(it) }
    }

    private fun markFailed(taskId: String, err: Exception) {
        val msg = err.message ?: err.javaClass.simpleName
        val snapshotForGit = stateLock.withLock {
            val current = tasks[taskId]
            if (current == null || current.state.isTerminal) null else current
        } ?: return

        closeSession(taskId)

        val git = if (!snapshotForGit.worktreeCleaned && Files.isDirectory(snapshotForGit.worktreePath)) {
            val baseRef = snapshotForGit.baseCommit.ifBlank { getBaseBranch(taskId) }
            runCatching { worktreeManager.gitSummary(snapshotForGit.worktreePath, baseRef) }.getOrNull()
        } else {
            null
        }

        var drainedFutures: List<CompletableFuture<String?>> = emptyList()
        val didFail = stateLock.withLock {
            val current = tasks[taskId]
            if (current == null || current.state.isTerminal) {
                false
            } else {
                tasks[taskId] = current.copy(
                    state = TaskState.FAILED,
                    errorMessage = msg.take(MAX_IN_MEMORY_ERROR_CHARS),
                    pendingPermission = null,
                    lastCommitHash = git?.headCommit ?: current.lastCommitHash,
                    filesChanged = git?.changedFiles ?: current.filesChanged,
                    changedFiles = git?.detailedFiles ?: current.changedFiles,
                    hasUncommittedChanges = git?.hasUncommittedChanges ?: current.hasUncommittedChanges,
                    updatedAtMs = System.currentTimeMillis(),
                )
                drainedFutures = drainPermissionsLocked(taskId)
                evictOldTasksLocked()
                stateChanged.signalAll()
                true
            }
        }
        for (future in drainedFutures) {
            future.complete(null)
        }
        if (didFail) {
            appendLog(taskId, "\n[FAILED] $msg\n")
            persistLogAsync(taskId)
            notifyTasksChanged()
        }
    }

    internal fun awaitUserPermission(taskId: String, perm: PendingPermission): String? {
        val future = CompletableFuture<String?>()
        val entry = perm to future

        val entered = stateLock.withLock {
            val current = tasks[taskId]
            if (current == null || current.state.isTerminal || disposed.get()) {
                null
            } else {
                val queue = permissionQueues.getOrPut(taskId) { ArrayDeque() }
                if (queue.size >= MAX_QUEUED_PERMISSIONS_PER_TASK) {
                    null
                } else {
                    queue.addLast(entry)
                    val headPerm = queue.first().first
                    val next = current.copy(
                        state = TaskState.WAITING_INPUT,
                        pendingPermission = headPerm,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    tasks[taskId] = next
                    stateChanged.signalAll()
                    next
                }
            }
        } ?: return null

        notifyTasksChanged()
        appendLog(taskId, "\n[APPROVAL REQUIRED] ${perm.title}\n")
        persistLogAsync(taskId)

        if (!entered.worktreeCleaned && Files.isDirectory(entered.worktreePath)) {
            val baseRef = entered.baseCommit.ifBlank { getBaseBranch(taskId) }
            val git = runCatching { worktreeManager.gitSummary(entered.worktreePath, baseRef) }.getOrNull()
            if (git != null) {
                val refreshed = stateLock.withLock {
                    val current = tasks[taskId]
                    if (current != null && current.state == TaskState.WAITING_INPUT) {
                        tasks[taskId] = current.copy(
                            lastCommitHash = git.headCommit ?: current.lastCommitHash,
                            filesChanged = git.changedFiles,
                            changedFiles = git.detailedFiles,
                            hasUncommittedChanges = git.hasUncommittedChanges,
                            updatedAtMs = System.currentTimeMillis(),
                        )
                        true
                    } else {
                        false
                    }
                }
                if (refreshed) notifyTasksChanged()
            }
        }

        return try {
            future.get(permissionTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        } finally {
            var changed = false
            stateLock.withLock {
                val queue = permissionQueues[taskId]
                if (queue != null) {
                    val removed = queue.removeAll { it.second === future }
                    if (queue.isEmpty()) {
                        permissionQueues.remove(taskId)
                    }
                    if (removed) {
                        val current = tasks[taskId]
                        if (current != null && current.state == TaskState.WAITING_INPUT) {
                            val nextHead = queue.firstOrNull()?.first
                            tasks[taskId] = if (nextHead != null) {
                                current.copy(
                                    pendingPermission = nextHead,
                                    updatedAtMs = System.currentTimeMillis(),
                                )
                            } else {
                                current.copy(
                                    state = TaskState.RUNNING,
                                    pendingPermission = null,
                                    updatedAtMs = System.currentTimeMillis(),
                                )
                            }
                            stateChanged.signalAll()
                            changed = true
                        }
                    }
                }
            }
            if (changed) notifyTasksChanged()
        }
    }

    private fun buildExecutorTaskPrompt(task: TaskRecord): String = """
        You are executing scoped task ${task.taskId}: "${task.title}" inside isolated Git worktree `${task.worktreePath}` on branch `${task.branchName}`.

        Instructions:
        ${task.instructions}

        Rules:
        - Stay inside this worktree and implement only the requested scope.
        - Run the verification commands specified in the instructions.
        - Commit your verified changes on branch `${task.branchName}` if working in a Git worktree.
        - End your reply with a concise summary listing files changed and exact test results.
    """.trimIndent()

    private fun acquireWorkerSlot(taskId: String): Boolean {
        stateLock.withLock {
            while (activeWorkers >= configuredMaxParallel && !isCancelledLocked(taskId) && !disposed.get()) {
                try {
                    stateChanged.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            if (isCancelledLocked(taskId) || disposed.get()) {
                return false
            }
            activeWorkers++
            return true
        }
    }

    private fun releaseWorkerSlot() {
        stateLock.withLock {
            if (activeWorkers > 0) {
                activeWorkers--
            }
            stateChanged.signalAll()
        }
    }

    private fun countActiveTasksLocked(): Int =
        tasks.values.count { !it.state.isTerminal && !it.worktreeCleaned && it.taskId !in restoredTaskIds }

    private fun isCancelledLocked(taskId: String): Boolean {
        val rec = tasks[taskId] ?: return true
        return rec.state == TaskState.CANCELLED
    }

    private fun syncMaxParallel(desired: Int) {
        val clamped = desired.coerceIn(1, MAX_PARALLEL_WORKERS)
        stateLock.withLock {
            if (clamped != configuredMaxParallel) {
                configuredMaxParallel = clamped
                stateChanged.signalAll()
            }
        }
    }

    private fun drainPermissionsLocked(taskId: String): List<CompletableFuture<String?>> {
        val queue = permissionQueues.remove(taskId) ?: return emptyList()
        val futures = queue.map { it.second }
        queue.clear()
        return futures
    }

    internal fun isIsolatedWorktreePath(repoRoot: Path, worktreePath: Path): Boolean {
        if (Files.isSymbolicLink(worktreePath)) return false
        if (!Files.isDirectory(worktreePath, LinkOption.NOFOLLOW_LINKS)) return false
        val realRoot = runCatching { repoRoot.toRealPath() }.getOrNull() ?: return false
        val worktreesDir = realRoot.resolve(HubWorktreeManager.WORKTREES_DIR_NAME)
        if (Files.isSymbolicLink(worktreesDir) || !Files.isDirectory(worktreesDir, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        val realWorktreesDir = runCatching { worktreesDir.toRealPath() }.getOrNull() ?: return false
        val realWt = runCatching { worktreePath.toRealPath() }.getOrNull() ?: return false
        if (realWt == realRoot || realWt.parent != realWorktreesDir) return false
        val marker = realWt.resolve(HubWorktreeManager.MARKER_FILE_NAME)
        return !Files.isSymbolicLink(marker) && Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
    }

    private fun isProjectTrusted(): Boolean = projectTrustChecker()

    private fun requireTrustedProject() {
        if (!isProjectTrusted()) {
            throw SecurityException("Project is not trusted. Trust this project in PhpStorm before running Hub operations.")
        }
    }

    private fun checkNotDisposed() {
        check(!disposed.get()) { "HubCoordinatorService has been disposed." }
    }

    private fun submitWorkerTask(taskId: String, block: () -> Unit) {
        try {
            workerPool.submit(block)
        } catch (_: RejectedExecutionException) {
            stateLock.withLock {
                val current = tasks[taskId]
                if (current != null && !current.state.isTerminal) {
                    tasks[taskId] = current.copy(
                        state = TaskState.CANCELLED,
                        pendingPermission = null,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    stateChanged.signalAll()
                }
            }
        }
    }

    private fun evictOldTasksLocked() {
        val excess = tasks.size - MAX_IN_MEMORY_TASKS
        if (excess <= 0) return
        val candidates = tasks.values
            .asSequence()
            .filter {
                it.state != TaskState.QUEUED &&
                    it.state != TaskState.RUNNING &&
                    it.state != TaskState.WAITING_INPUT &&
                    !sessions.containsKey(it.taskId)
            }
            .sortedWith(
                compareByDescending<TaskRecord> { it.state.isTerminal }
                    .thenByDescending { it.worktreeCleaned }
                    .thenBy { it.updatedAtMs },
            )
            .take(excess)
            .toList()
        for (victim in candidates) {
            tasks.remove(victim.taskId)
            logs.remove(victim.taskId)
            restoredTaskIds.remove(victim.taskId)
            baseBranches.remove(victim.taskId)
            dirtyLogTaskIds.remove(victim.taskId)
        }
    }

    private fun loadPersistedHistory(notifyListeners: Boolean) {
        val store = historyStore ?: return
        val loaded = runCatching { store.loadTasks() }.getOrDefault(emptyList())
        if (loaded.isEmpty()) return
        var needsResave = false
        var insertedAny = false
        stateLock.withLock {
            for (task in loaded) {
                var reconciled = task
                if (reconciled.state == TaskState.QUEUED ||
                    reconciled.state == TaskState.RUNNING ||
                    reconciled.state == TaskState.WAITING_INPUT
                ) {
                    reconciled = reconciled.copy(
                        state = TaskState.FAILED,
                        errorMessage = reconciled.errorMessage ?: "Interrupted by IDE restart",
                        pendingPermission = null,
                        acpSessionId = null,
                    )
                    needsResave = true
                }
                if (!reconciled.worktreeCleaned && !Files.isDirectory(reconciled.worktreePath)) {
                    reconciled = reconciled.copy(
                        worktreeCleaned = true,
                        hasUncommittedChanges = false,
                    )
                    needsResave = true
                }
                if (tasks.putIfAbsent(reconciled.taskId, reconciled) == null) {
                    restoredTaskIds.add(reconciled.taskId)
                    insertedAny = true
                }
            }
            evictOldTasksLocked()
            if (insertedAny) {
                stateChanged.signalAll()
            }
        }
        if (needsResave) {
            persistTasksAsync()
        }
        if (notifyListeners && insertedAny) {
            notifyListenersOnly(listTasks())
        }
    }

    private fun persistTasksAsync() {
        val store = historyStore ?: return
        if (disposed.get()) return
        tasksDirty.set(true)
        if (!tasksPersistScheduled.compareAndSet(false, true)) return
        val submitted = runCatching {
            persistenceExecutor.execute {
                try {
                    while (!disposed.get() && tasksDirty.getAndSet(false)) {
                        runCatching { store.saveTasks(listTasks()) }
                    }
                } finally {
                    tasksPersistScheduled.set(false)
                    if (!disposed.get() && tasksDirty.get()) {
                        persistTasksAsync()
                    }
                }
            }
        }.isSuccess
        if (!submitted) {
            tasksPersistScheduled.set(false)
        }
    }

    private fun persistLogAsync(taskId: String) {
        val store = historyStore ?: return
        if (disposed.get()) return
        if (!dirtyLogTaskIds.contains(taskId)) return
        if (!logPersistScheduled.add(taskId)) return
        val submitted = runCatching {
            persistenceExecutor.execute {
                try {
                    while (!disposed.get() && dirtyLogTaskIds.remove(taskId)) {
                        val content = logs[taskId]?.let { synchronized(it) { it.toString() } }.orEmpty()
                        if (content.isNotEmpty()) {
                            runCatching { store.saveLog(taskId, content) }
                        }
                    }
                } finally {
                    logPersistScheduled.remove(taskId)
                    if (!disposed.get() && dirtyLogTaskIds.contains(taskId)) {
                        persistLogAsync(taskId)
                    }
                }
            }
        }.isSuccess
        if (!submitted) {
            logPersistScheduled.remove(taskId)
        }
    }

    private fun notifyTasksChanged() {
        val snapshot = listTasks()
        persistTasksAsync()
        notifyListenersOnly(snapshot)
    }

    private fun notifyListenersOnly(snapshot: List<TaskRecord>) {
        for (l in listeners) {
            runCatching { l.onTasksChanged(snapshot) }
        }
    }

    private fun appendLog(taskId: String, chunk: String) {
        if (chunk.isEmpty()) return
        var sb = logs[taskId]
        if (sb == null) {
            // Load persisted log outside the map lock so disk I/O never stalls concurrent map accesses.
            val persisted = historyStore?.loadLog(taskId).orEmpty()
            val created = StringBuilder(persisted)
            sb = logs.putIfAbsent(taskId, created) ?: created
        }
        synchronized(sb) {
            if (chunk.length >= MAX_IN_MEMORY_LOG_CHARS) {
                sb.setLength(0)
                sb.append(chunk, chunk.length - TRIMMED_IN_MEMORY_LOG_CHARS, chunk.length)
            } else {
                sb.append(chunk)
                if (sb.length > MAX_IN_MEMORY_LOG_CHARS) {
                    sb.delete(0, sb.length - TRIMMED_IN_MEMORY_LOG_CHARS)
                }
            }
        }
        dirtyLogTaskIds.add(taskId)
        for (l in listeners) {
            runCatching { l.onLogAppended(taskId, chunk) }
        }
    }

    private fun closeSession(taskId: String) {
        val session = stateLock.withLock { sessions.remove(taskId) }
        session?.let { runCatching { it.close() } }
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return

        val allFutures = mutableListOf<CompletableFuture<String?>>()
        var sessionsToClose: List<AcpExecutorSession> = emptyList()
        stateLock.withLock {
            for (queue in permissionQueues.values) {
                for ((_, future) in queue) {
                    allFutures.add(future)
                }
                queue.clear()
            }
            permissionQueues.clear()
            sessionsToClose = sessions.values.toList()
            sessions.clear()
            stateChanged.signalAll()
        }

        for (future in allFutures) {
            future.complete(null)
        }

        if (sessionsToClose.isNotEmpty()) {
            val closeFutures = sessionsToClose.map { session ->
                CompletableFuture.runAsync {
                    runCatching { session.close() }
                }
            }
            runCatching {
                CompletableFuture.allOf(*closeFutures.toTypedArray()).get(5, TimeUnit.SECONDS)
            }
        }

        workerPool.shutdownNow()

        persistenceExecutor.shutdown()
        runCatching { persistenceExecutor.awaitTermination(1, TimeUnit.SECONDS) }
        historyStore?.let { store ->
            for (taskId in dirtyLogTaskIds.toList()) {
                dirtyLogTaskIds.remove(taskId)
                val sb = logs[taskId] ?: continue
                val text = synchronized(sb) { sb.toString() }
                if (text.isNotEmpty()) {
                    runCatching { store.saveLog(taskId, text) }
                }
            }
            if (tasksDirty.getAndSet(false)) {
                runCatching { store.saveTasks(listTasks()) }
            }
        }
    }

    companion object {
        private const val MAX_PARALLEL_WORKERS = 3
        private const val MAX_ACTIVE_TASKS = 8
        private const val MAX_IN_MEMORY_TASKS = 50
        private const val MAX_IN_MEMORY_LOG_CHARS = 200_000
        private const val TRIMMED_IN_MEMORY_LOG_CHARS = 100_000
        private const val MAX_IN_MEMORY_SUMMARY_CHARS = 20_000
        private const val MAX_IN_MEMORY_ERROR_CHARS = 4_000
        private const val MAX_REVISIONS_PER_TASK = 5
        private const val MAX_DISPATCHES_PER_SESSION = 15
        private const val MAX_TITLE_LENGTH = 500
        private const val MAX_SESSION_TITLE_LENGTH = 120
        private const val MAX_INSTRUCTIONS_LENGTH = 50_000
        private const val MAX_FEEDBACK_LENGTH = 50_000
        private const val MAX_QUEUED_PERMISSIONS_PER_TASK = 16

        fun getInstance(project: Project): HubCoordinatorService = project.service()
    }
}
