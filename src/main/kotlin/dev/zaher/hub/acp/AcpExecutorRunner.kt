package dev.zaher.hub.acp

import dev.zaher.hub.domain.ApprovalPolicy
import dev.zaher.hub.domain.DiscoveredAgent
import dev.zaher.hub.domain.ExecutorProfile
import dev.zaher.hub.domain.PendingPermission
import dev.zaher.hub.domain.findModeOption
import dev.zaher.hub.domain.findModelOption
import dev.zaher.hub.domain.findThoughtLevelOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class AcpExecutorSession(
    val taskId: String,
    val agent: DiscoveredAgent,
    val worktreePath: Path,
    private val client: AcpStdioClient,
    val sessionId: String,
) : Closeable {
    fun sendPrompt(text: String): AcpPromptResult = client.prompt(sessionId, text)

    fun cancel() {
        client.cancel(sessionId)
    }

    override fun close() {
        client.close()
    }
}

class AcpExecutorRunner {
    fun startSession(
        taskId: String,
        agent: DiscoveredAgent,
        profile: ExecutorProfile,
        worktreePath: Path,
        approvalPolicy: ApprovalPolicy,
        isIsolatedWorktree: Boolean = true,
        onLog: (String) -> Unit,
        onPermissionRequired: (PendingPermission) -> String?,
    ): AcpExecutorSession {
        require(agent.authMode.canSpawnDirectly) {
            "${agent.displayName} uses JetBrains AI auth and cannot be spawned directly. Configure external CLI auth or select another installed ACP agent."
        }

        val client = AcpStdioClient.spawn(
            launchSpec = agent.launchSpec,
            cwd = worktreePath,
            onTextChunk = onLog,
            onStatusLine = { status -> onLog("\n$status\n") },
            onPermissionRequest = { prompt ->
                resolvePermission(
                    taskId = taskId,
                    prompt = prompt,
                    policy = approvalPolicy,
                    worktreePath = worktreePath,
                    isIsolatedWorktree = isIsolatedWorktree,
                    onPermissionRequired = onPermissionRequired,
                )
            },
        )

        try {
            client.initialize()
            val session = client.newSession(worktreePath)
            applyProfileOptions(client, session, profile, onLog)
            return AcpExecutorSession(
                taskId = taskId,
                agent = agent,
                worktreePath = worktreePath,
                client = client,
                sessionId = session.sessionId,
            )
        } catch (e: Exception) {
            client.close()
            throw e
        }
    }

    private fun applyProfileOptions(
        client: AcpStdioClient,
        session: AcpSessionInfo,
        profile: ExecutorProfile,
        onLog: (String) -> Unit,
    ) {
        var currentOptions = session.configOptions

        profile.modelId?.takeIf { it.isNotBlank() }?.let { desiredModel ->
            val modelOpt = currentOptions.findModelOption()
            if (modelOpt != null) {
                currentOptions = runCatching {
                    client.setConfigOption(session.sessionId, modelOpt.id, desiredModel)
                }.onFailure { err ->
                    onLog("[warn] Failed to set model '$desiredModel': ${err.message ?: err.javaClass.simpleName}\n")
                }.getOrDefault(currentOptions)
            } else if (session.legacyModels.isNotEmpty()) {
                runCatching { client.setLegacyModel(session.sessionId, desiredModel) }
                    .onFailure { err ->
                        onLog("[warn] Failed to set legacy model '$desiredModel': ${err.message ?: err.javaClass.simpleName}\n")
                    }
            }
        }

        profile.modeId?.takeIf { it.isNotBlank() }?.let { desiredMode ->
            val modeOpt = currentOptions.findModeOption()
            if (modeOpt != null) {
                currentOptions = runCatching {
                    client.setConfigOption(session.sessionId, modeOpt.id, desiredMode)
                }.onFailure { err ->
                    onLog("[warn] Failed to set mode '$desiredMode': ${err.message ?: err.javaClass.simpleName}\n")
                }.getOrDefault(currentOptions)
            }
        }

        profile.thoughtLevel?.takeIf { it.isNotBlank() }?.let { desiredThought ->
            val thoughtOpt = currentOptions.findThoughtLevelOption()
            if (thoughtOpt != null) {
                runCatching { client.setConfigOption(session.sessionId, thoughtOpt.id, desiredThought) }
                    .onFailure { err ->
                        onLog("[warn] Failed to set thought level '$desiredThought': ${err.message ?: err.javaClass.simpleName}\n")
                    }
            }
        }
    }

    internal fun resolvePermission(
        taskId: String,
        prompt: AcpPermissionPrompt,
        policy: ApprovalPolicy,
        worktreePath: Path,
        isIsolatedWorktree: Boolean = true,
        onPermissionRequired: (PendingPermission) -> String?,
    ): String? {
        if (policy == ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS &&
            isIsolatedWorktree &&
            isSafeWorktreeKind(prompt.kind) &&
            isTargetWithinWorktree(prompt, worktreePath)
        ) {
            val allowOption = prompt.options.firstOrNull {
                it.kind.equals("allow_once", ignoreCase = true)
            }
            if (allowOption != null) return allowOption.optionId
        }

        return onPermissionRequired(
            PendingPermission(
                requestId = prompt.requestId,
                taskId = taskId,
                title = prompt.title,
                kind = prompt.kind,
                options = prompt.options,
            ),
        )
    }

    private fun isSafeWorktreeKind(kind: String?): Boolean {
        val k = kind?.lowercase().orEmpty()
        return k in SAFE_WORKTREE_KINDS
    }

    private fun isTargetWithinWorktree(prompt: AcpPermissionPrompt, worktreePath: Path): Boolean {
        val realWorktree = runCatching { worktreePath.toRealPath() }.getOrNull() ?: return false
        val targetPaths = extractTargetPaths(prompt.rawParams)
        val kind = prompt.kind?.lowercase().orEmpty()
        if (kind in PATH_REQUIRED_KINDS && targetPaths.isEmpty()) {
            return false
        }
        return targetPaths.all { rawPath -> isPathContainedInWorktree(rawPath, realWorktree) }
    }

    private fun extractTargetPaths(rawParams: JsonObject): List<String> {
        val paths = mutableListOf<String>()
        val toolCall = rawParams["toolCall"] as? JsonObject

        collectLocations(toolCall?.get("locations"), paths)
        collectLocations(rawParams["locations"], paths)

        val rawInput = parseRawInputObject(toolCall?.get("rawInput"))
            ?: parseRawInputObject(rawParams["rawInput"])
        if (rawInput != null) {
            collectRawInputPaths(rawInput, paths)
        }
        return paths
    }

    private fun parseRawInputObject(element: JsonElement?): JsonObject? = when (element) {
        is JsonObject -> element
        is JsonPrimitive -> if (element.isString && element.content.trimStart().startsWith("{")) {
            runCatching { Json.parseToJsonElement(element.content) as? JsonObject }.getOrNull()
        } else {
            null
        }
        else -> null
    }

    private fun collectLocations(element: JsonElement?, out: MutableList<String>) {
        val arr = element as? JsonArray ?: return
        for (item in arr) {
            when (item) {
                is JsonObject -> {
                    item.str("path")?.takeIf { it.isNotBlank() }?.let { out.add(it) }
                    item.str("uri")?.takeIf { it.isNotBlank() }?.let { out.add(it) }
                }
                is JsonPrimitive -> if (item.isString && item.content.isNotBlank()) out.add(item.content)
                else -> {}
            }
        }
    }

    private fun collectRawInputPaths(obj: JsonObject, out: MutableList<String>) {
        for ((key, value) in obj) {
            val lowerKey = key.lowercase()
            if (lowerKey in RAW_INPUT_PATH_KEYS) {
                collectPathValue(value, out)
            } else if (value is JsonObject) {
                collectRawInputPaths(value, out)
            } else if (value is JsonArray) {
                for (item in value) {
                    if (item is JsonObject) {
                        collectRawInputPaths(item, out)
                    }
                }
            }
        }
    }

    private fun collectPathValue(value: JsonElement, out: MutableList<String>) {
        when (value) {
            is JsonPrimitive -> if (value.isString && value.content.isNotBlank()) out.add(value.content)
            is JsonArray -> {
                for (item in value) {
                    when (item) {
                        is JsonPrimitive -> if (item.isString && item.content.isNotBlank()) out.add(item.content)
                        is JsonObject -> collectRawInputPaths(item, out)
                        else -> {}
                    }
                }
            }
            is JsonObject -> collectRawInputPaths(value, out)
        }
    }

    private fun isPathContainedInWorktree(rawPath: String, realWorktree: Path): Boolean {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.contains('\u0000')) return false

        val parsed: Path = when {
            trimmed.startsWith("file://", ignoreCase = true) -> {
                runCatching { Path.of(URI(trimmed)) }.getOrNull() ?: return false
            }
            trimmed == "~" -> {
                val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return false
                runCatching { Path.of(home) }.getOrNull() ?: return false
            }
            trimmed.startsWith("~/") || trimmed.startsWith("~\\") -> {
                val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return false
                runCatching { Path.of(home).resolve(trimmed.substring(2)) }.getOrNull() ?: return false
            }
            trimmed.startsWith("~") -> {
                // Reject shell home expansion for other users (e.g. ~root/.ssh)
                return false
            }
            else -> {
                runCatching { Path.of(trimmed) }.getOrNull() ?: return false
            }
        }

        val candidate = if (parsed.isAbsolute) {
            parsed
        } else {
            realWorktree.resolve(parsed)
        }

        val resolved = resolveCanonicalPath(candidate) ?: return false
        if (!resolved.startsWith(realWorktree)) return false

        if (resolved != realWorktree) {
            val rel = realWorktree.relativize(resolved)
            for (i in 0 until rel.nameCount) {
                val seg = rel.getName(i).toString().lowercase()
                if (seg == ".git" || seg == ".hub-worktree.json") {
                    return false
                }
            }
        }
        return true
    }

    private fun resolveCanonicalPath(path: Path): Path? {
        val absolute = path.toAbsolutePath()
        val remaining = ArrayDeque<Path>()
        var current: Path? = absolute
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            val name = current.fileName ?: return null
            remaining.addFirst(name)
            current = current.parent
        }
        if (current == null) return null
        var resolved = runCatching { current.toRealPath() }.getOrNull() ?: return null
        for (segment in remaining) {
            resolved = resolved.resolve(segment).normalize()
        }
        return resolved.normalize()
    }

    companion object {
        private val SAFE_WORKTREE_KINDS = setOf("read", "edit", "write", "delete", "move", "search", "think")
        private val PATH_REQUIRED_KINDS = setOf("read", "edit", "write", "delete", "move")
        private val RAW_INPUT_PATH_KEYS = setOf(
            "path",
            "file",
            "filepath",
            "file_path",
            "targetpath",
            "target_path",
            "destination",
            "dest",
            "source",
            "oldpath",
            "old_path",
            "newpath",
            "new_path",
            "paths",
            "files",
            "directory",
            "dir",
        )
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
