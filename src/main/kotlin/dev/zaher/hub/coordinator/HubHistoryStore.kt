package dev.zaher.hub.coordinator

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import dev.zaher.hub.domain.ChangedFile
import dev.zaher.hub.domain.TaskRecord
import dev.zaher.hub.domain.TaskState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/**
 * Lightweight on-disk task metadata and executor log store located outside the user's Git repository
 * (under IntelliJ's system path) so history survives PhpStorm restarts without polluting repos.
 */
class HubHistoryStore(private val rootDir: Path) {
    private val log = logger<HubHistoryStore>()
    private val json = Json { ignoreUnknownKeys = true }
    private val tasksLock = Any()
    private val logLock = Any()
    private var lastPersistedIds: Set<String>? = null

    private val tasksFile: Path
        get() = rootDir.resolve("tasks.json")

    private val logsDir: Path
        get() = rootDir.resolve("logs")

    fun loadTasks(): List<TaskRecord> = synchronized(tasksLock) {
        if (!Files.isRegularFile(tasksFile)) return emptyList()
        val raw = runCatching { Files.readString(tasksFile, StandardCharsets.UTF_8) }.getOrNull() ?: return emptyList()
        val rootObj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
        val array = rootObj["tasks"] as? JsonArray ?: return emptyList()
        array.mapNotNull { el -> runCatching { decodeTask(el.jsonObject) }.getOrNull() }
    }

    fun saveTasks(tasks: List<TaskRecord>) = synchronized(tasksLock) {
        val kept = tasks
            .sortedByDescending { it.updatedAtMs }
            .take(MAX_PERSISTED_TASKS)
            .sortedBy { it.createdAtMs }

        val payload = buildJsonObject {
            put("version", 1)
            put("tasks", buildJsonArray {
                for (t in kept) add(encodeTask(t))
            })
        }.toString()

        if (!writeAtomic(tasksFile, payload)) return@synchronized
        val keptIds = kept.mapTo(HashSet()) { it.taskId }
        val prevIds = lastPersistedIds
        lastPersistedIds = keptIds
        if (prevIds == null || prevIds.any { it !in keptIds }) {
            pruneUnreferencedLogs(keptIds)
        }
    }

    fun saveLog(taskId: String, logText: String) {
        if (!SAFE_TASK_ID.matches(taskId)) return
        val capped = if (logText.length > MAX_LOG_CHARS) {
            logText.substring(logText.length - MAX_LOG_CHARS)
        } else {
            logText
        }
        synchronized(logLock) {
            writeAtomic(logsDir.resolve("$taskId.log"), capped)
        }
    }

    fun loadLog(taskId: String): String {
        if (!SAFE_TASK_ID.matches(taskId)) return ""
        val file = logsDir.resolve("$taskId.log")
        if (!Files.isRegularFile(file)) return ""
        return runCatching { Files.readString(file, StandardCharsets.UTF_8) }.getOrDefault("")
    }

    private fun pruneUnreferencedLogs(validIds: Set<String>) {
        if (!Files.isDirectory(logsDir)) return
        runCatching {
            Files.list(logsDir).use { stream ->
                stream.forEach { file ->
                    val name = file.fileName?.toString() ?: return@forEach
                    if (!name.endsWith(".log")) return@forEach
                    val id = name.removeSuffix(".log")
                    if (id !in validIds) {
                        synchronized(logLock) {
                            runCatching { Files.deleteIfExists(file) }
                        }
                    }
                }
            }
        }
    }

    private fun writeAtomic(target: Path, content: String): Boolean =
        runCatching {
            Files.createDirectories(target.parent)
            restrictPermissions(target.parent, OWNER_DIR_PERMS)
            val tmp = Files.createTempFile(target.parent, "${target.fileName}.", ".tmp")
            try {
                restrictPermissions(tmp, OWNER_FILE_PERMS)
                Files.writeString(tmp, content, StandardCharsets.UTF_8)
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
                restrictPermissions(target, OWNER_FILE_PERMS)
            } catch (t: Throwable) {
                runCatching { Files.deleteIfExists(tmp) }
                throw t
            }
        }.onFailure { err ->
            log.warn("Failed to write Hub history file at $target", err)
        }.isSuccess

    private fun restrictPermissions(path: Path, perms: String) {
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms))
        }
    }

    private fun encodeTask(task: TaskRecord): JsonObject = buildJsonObject {
        put("taskId", task.taskId)
        put("title", task.title)
        task.sessionTitle?.let { put("sessionTitle", it) }
        put("instructions", task.instructions.take(MAX_STORED_INSTRUCTIONS))
        put("state", task.state.name)
        put("revision", task.revision)
        put("branchName", task.branchName)
        put("baseCommit", task.baseCommit)
        put("worktreePath", task.worktreePath.toString())
        put("agentId", task.agentId)
        task.modelId?.let { put("modelId", it) }
        task.lastCommitHash?.let { put("lastCommitHash", it) }
        put("filesChanged", buildJsonArray {
            for (f in task.filesChanged) add(JsonPrimitive(f))
        })
        put("changedFiles", buildJsonArray {
            for (cf in task.changedFiles) {
                add(buildJsonObject {
                    put("path", cf.path)
                    cf.oldPath?.let { put("oldPath", it) }
                    put("isUntracked", cf.isUntracked)
                })
            }
        })
        put("hasUncommittedChanges", task.hasUncommittedChanges)
        put("worktreeCleaned", task.worktreeCleaned)
        task.summary?.let { put("summary", it.take(MAX_STORED_SUMMARY)) }
        task.errorMessage?.let { put("errorMessage", it.take(MAX_STORED_ERROR)) }
        put("createdAtMs", task.createdAtMs)
        put("updatedAtMs", task.updatedAtMs)
    }

    private fun decodeTask(obj: JsonObject): TaskRecord? {
        val taskId = obj["taskId"]?.jsonPrimitive?.contentOrNull?.takeIf { SAFE_TASK_ID.matches(it) } ?: return null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val sessionTitle = obj["sessionTitle"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val instructions = obj["instructions"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val stateName = obj["state"]?.jsonPrimitive?.contentOrNull ?: TaskState.COMPLETED.name
        val state = runCatching { TaskState.valueOf(stateName) }.getOrDefault(TaskState.FAILED)
        val revision = obj["revision"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(1) ?: 1
        val branchName = obj["branchName"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "HEAD" }
        val baseCommit = obj["baseCommit"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "HEAD" }
        val worktreePathStr = obj["worktreePath"]?.jsonPrimitive?.contentOrNull ?: return null
        val agentId = obj["agentId"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val modelId = obj["modelId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val lastCommitHash = obj["lastCommitHash"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val filesChanged = (obj["filesChanged"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?: emptyList()
        val changedFiles = (obj["changedFiles"] as? JsonArray)
            ?.mapNotNull { el ->
                val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                val path = o["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                ChangedFile(
                    path = path,
                    oldPath = o["oldPath"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                    isUntracked = o["isUntracked"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }
            ?: emptyList()
        val hasUncommittedChanges = obj["hasUncommittedChanges"]?.jsonPrimitive?.booleanOrNull ?: false
        val worktreeCleaned = obj["worktreeCleaned"]?.jsonPrimitive?.booleanOrNull ?: false
        val summary = obj["summary"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val errorMessage = obj["errorMessage"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val createdAtMs = obj["createdAtMs"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        val updatedAtMs = obj["updatedAtMs"]?.jsonPrimitive?.longOrNull ?: createdAtMs

        return TaskRecord(
            taskId = taskId,
            title = title,
            sessionTitle = sessionTitle,
            instructions = instructions,
            state = state,
            revision = revision,
            branchName = branchName,
            baseCommit = baseCommit,
            worktreePath = Path.of(worktreePathStr),
            agentId = agentId,
            modelId = modelId,
            acpSessionId = null,
            lastCommitHash = lastCommitHash,
            filesChanged = filesChanged,
            changedFiles = changedFiles,
            hasUncommittedChanges = hasUncommittedChanges,
            worktreeCleaned = worktreeCleaned,
            summary = summary,
            errorMessage = errorMessage,
            pendingPermission = null,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs,
        )
    }

    companion object {
        private const val MAX_PERSISTED_TASKS = 50
        private const val MAX_LOG_CHARS = 200_000
        private const val MAX_STORED_INSTRUCTIONS = 20_000
        private const val MAX_STORED_SUMMARY = 20_000
        private const val MAX_STORED_ERROR = 4_000
        private const val OWNER_DIR_PERMS = "rwx------"
        private const val OWNER_FILE_PERMS = "rw-------"
        private val SAFE_TASK_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        fun forProjectRoot(repoRoot: Path): HubHistoryStore {
            val normalized = repoRoot.toAbsolutePath().normalize().toString()
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(normalized.toByteArray(StandardCharsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }
            val systemDir = runCatching { Path.of(PathManager.getSystemPath()) }
                .getOrElse { Path.of(System.getProperty("user.home")).resolve(".cache") }
            return HubHistoryStore(systemDir.resolve("phpstorm-hub").resolve("history").resolve(digest))
        }
    }
}
