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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable
import java.io.File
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
                title = sanitizeDisplayText(prompt.title, collapseWhitespace = true).ifEmpty { "Permission requested" },
                kind = prompt.kind?.let { sanitizeDisplayText(it, collapseWhitespace = true) }?.takeIf { it.isNotEmpty() },
                options = prompt.options.map { opt ->
                    opt.copy(
                        name = sanitizeDisplayText(opt.name, collapseWhitespace = true).ifEmpty { opt.optionId },
                        kind = opt.kind?.let { sanitizeDisplayText(it, collapseWhitespace = true) }?.takeIf { it.isNotEmpty() },
                    )
                },
                details = formatPermissionDetails(prompt.rawParams),
            ),
        )
    }

    private fun formatPermissionDetails(rawParams: JsonObject): String? {
        val parts = mutableListOf<String>()
        val toolCall = rawParams["toolCall"] as? JsonObject
        val locs = mutableListOf<String>()
        collectLocations(toolCall?.get("locations"), locs)
        collectLocations(rawParams["locations"], locs)
        if (locs.isNotEmpty()) {
            val sanitizedLocs = locs.map { sanitizeDisplayText(it, collapseWhitespace = true) }
                .filter { it.isNotEmpty() }
                .distinct()
            if (sanitizedLocs.isNotEmpty()) {
                parts.add("Targets: ${sanitizedLocs.joinToString(", ").take(300)}")
            }
        }
        val renderedInputs = listOfNotNull(toolCall?.get("rawInput"), rawParams["rawInput"])
            .filter { it !is JsonNull }
            .map { sanitizeDisplayText(it.toString(), collapseWhitespace = true) }
            .filter { it.isNotEmpty() && it != "{}" }
            .distinct()
        if (renderedInputs.isNotEmpty()) {
            parts.add("Input: ${renderedInputs.joinToString(" | ").take(400)}")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun sanitizeDisplayText(raw: String, collapseWhitespace: Boolean = false): String {
        val withoutAnsi = ANSI_ESCAPE_REGEX.replace(raw, "")
        val sb = StringBuilder(withoutAnsi.length)
        for (ch in withoutAnsi) {
            if (isBidiControl(ch)) continue
            val code = ch.code
            when {
                ch == '\r' || ch == '\n' || ch == '\t' -> sb.append(' ')
                code < 0x20 || code == 0x7F || code in 0x80..0x9F -> continue
                else -> sb.append(ch)
            }
        }
        val cleaned = sb.toString()
        return if (collapseWhitespace) {
            WHITESPACE_RUN_REGEX.replace(cleaned, " ").trim()
        } else {
            cleaned.trim()
        }
    }

    private fun isBidiControl(ch: Char): Boolean {
        val code = ch.code
        return code in 0x202A..0x202E ||
            code in 0x2066..0x2069 ||
            code == 0x200E ||
            code == 0x200F ||
            code == 0x061C
    }

    private data class ExtractedTargets(
        val paths: MutableList<String> = mutableListOf(),
        val globs: MutableList<String> = mutableListOf(),
        var hasRawInput: Boolean = false,
    )

    private fun isSafeWorktreeKind(kind: String?): Boolean {
        val k = kind?.lowercase().orEmpty()
        return k in SAFE_WORKTREE_KINDS
    }

    private fun isTargetWithinWorktree(prompt: AcpPermissionPrompt, worktreePath: Path): Boolean {
        val realWorktree = runCatching { worktreePath.toRealPath() }.getOrNull() ?: return false
        val kind = prompt.kind?.lowercase().orEmpty()
        val extracted = extractTargets(prompt.rawParams, kind) ?: return false

        if (kind == "think") {
            if (extracted.hasRawInput || extracted.globs.isNotEmpty()) return false
            return extracted.paths.all { rawPath -> isPathContainedInWorktree(rawPath, realWorktree, kind) }
        }

        if (kind in PATH_REQUIRED_KINDS && extracted.paths.isEmpty() && extracted.globs.isEmpty()) {
            return false
        }
        if (extracted.globs.isNotEmpty() && kind !in GLOB_ALLOWED_KINDS) {
            return false
        }
        val resolvedPaths = mutableListOf<Path>()
        for (rawPath in extracted.paths) {
            val resolved = resolveAllowedWorktreePath(rawPath, realWorktree, kind) ?: return false
            resolvedPaths.add(resolved)
        }
        return extracted.globs.all { rawGlob ->
            isGlobContainedInWorktree(rawGlob, realWorktree, resolvedPaths)
        }
    }

    private fun extractTargets(rawParams: JsonObject, kind: String): ExtractedTargets? {
        val targets = ExtractedTargets()
        val toolCallEl = rawParams["toolCall"]
        if (toolCallEl != null && toolCallEl !is JsonNull && toolCallEl !is JsonObject) {
            return null
        }
        val toolCall = toolCallEl as? JsonObject

        if (!collectLocations(toolCall?.get("locations"), targets.paths)) return null
        if (!collectLocations(rawParams["locations"], targets.paths)) return null

        val rawInputs = listOfNotNull(toolCall?.get("rawInput"), rawParams["rawInput"])
        for (element in rawInputs) {
            if (element is JsonNull) continue
            val parsed = parseRawInputObject(element) ?: return null
            if (parsed.isNotEmpty()) {
                targets.hasRawInput = true
            }
            if (!collectRawInputTargets(parsed, kind, targets)) return null
        }
        return targets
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

    private fun collectLocations(element: JsonElement?, out: MutableList<String>): Boolean {
        if (element == null || element is JsonNull) return true
        val arr = element as? JsonArray ?: return false
        var allValid = true
        for (item in arr) {
            when (item) {
                is JsonObject -> {
                    var foundPath = false
                    for ((key, value) in item) {
                        val lowerKey = key.lowercase()
                        when {
                            lowerKey == "path" || lowerKey == "uri" -> {
                                if (value is JsonNull) continue
                                val str = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                                if (str != null) {
                                    out.add(str)
                                    foundPath = true
                                } else {
                                    allValid = false
                                }
                            }
                            lowerKey in ALLOWED_LOCATION_META_KEYS -> {
                                if (!isLocationMetaValue(value)) allValid = false
                            }
                            else -> allValid = false
                        }
                    }
                    if (!foundPath) allValid = false
                }
                is JsonPrimitive -> {
                    if (item.isString && item.content.isNotBlank()) {
                        out.add(item.content)
                    } else {
                        allValid = false
                    }
                }
                else -> allValid = false
            }
        }
        return allValid
    }

    private fun isLocationMetaValue(value: JsonElement): Boolean = when (value) {
        is JsonNull, is JsonPrimitive -> true
        is JsonObject -> value.entries.all { (k, v) ->
            k.lowercase() in ALLOWED_LOCATION_META_KEYS && isLocationMetaValue(v)
        }
        is JsonArray -> value.all { it is JsonPrimitive }
    }

    private fun collectRawInputTargets(obj: JsonObject, kind: String, targets: ExtractedTargets): Boolean {
        val allowedNonPath = allowedNonPathKeysFor(kind)
        for ((key, value) in obj) {
            val lowerKey = key.lowercase()
            when {
                lowerKey in RAW_INPUT_PATH_KEYS -> {
                    if (!collectPathValue(value, kind, targets)) return false
                }
                lowerKey in GLOB_INPUT_KEYS -> {
                    if (!collectGlobValue(value, targets.globs)) return false
                }
                lowerKey in allowedNonPath -> {
                    if (!validateAllowedNonPathValue(lowerKey, value, kind, targets)) return false
                }
                else -> return false
            }
        }
        return true
    }

    private fun validateAllowedNonPathValue(
        lowerKey: String,
        value: JsonElement,
        kind: String,
        targets: ExtractedTargets,
    ): Boolean = when (value) {
        is JsonNull, is JsonPrimitive -> true
        is JsonObject -> lowerKey in NESTED_STRUCTURED_KEYS && collectRawInputTargets(value, kind, targets)
        is JsonArray -> when (lowerKey) {
            in NESTED_STRUCTURED_KEYS -> value.all { item ->
                item is JsonObject && collectRawInputTargets(item, kind, targets)
            }
            in SCALAR_ARRAY_KEYS -> value.all { it is JsonPrimitive }
            else -> false
        }
    }

    private fun collectPathValue(value: JsonElement, kind: String, targets: ExtractedTargets): Boolean {
        when (value) {
            is JsonNull -> return true
            is JsonPrimitive -> {
                if (!value.isString || value.content.isBlank()) return false
                targets.paths.add(value.content)
            }
            is JsonArray -> {
                for (item in value) {
                    when (item) {
                        is JsonPrimitive -> {
                            if (!item.isString || item.content.isBlank()) return false
                            targets.paths.add(item.content)
                        }
                        is JsonObject -> if (!collectRawInputTargets(item, kind, targets)) return false
                        is JsonArray -> if (!collectPathValue(item, kind, targets)) return false
                        is JsonNull -> return false
                    }
                }
            }
            is JsonObject -> if (!collectRawInputTargets(value, kind, targets)) return false
        }
        return true
    }

    private fun collectGlobValue(value: JsonElement, out: MutableList<String>): Boolean {
        when (value) {
            is JsonNull -> return true
            is JsonPrimitive -> {
                if (!value.isString || value.content.isBlank()) return false
                out.add(value.content)
            }
            is JsonArray -> {
                for (item in value) {
                    if (item !is JsonPrimitive || !item.isString || item.content.isBlank()) return false
                    out.add(item.content)
                }
            }
            is JsonObject -> return false
        }
        return true
    }

    private fun isPathContainedInWorktree(rawPath: String, realWorktree: Path, kind: String): Boolean =
        resolveAllowedWorktreePath(rawPath, realWorktree, kind) != null

    private fun resolveAllowedWorktreePath(
        rawPath: String,
        realWorktree: Path,
        kind: String,
        relativeBase: Path = realWorktree,
    ): Path? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.contains('\u0000')) return null
        if (trimmed.any { it == '*' || it == '?' || it == '{' || it == '}' }) return null
        if (kind == "search" && trimmed.any { it == '[' || it == ']' }) return null

        val isPosix = File.separatorChar == '/'
        val parsed: Path = when {
            trimmed.startsWith("file:", ignoreCase = true) -> {
                val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
                if (uri.isOpaque || !uri.authority.isNullOrEmpty()) return null
                runCatching { Path.of(uri) }.getOrNull() ?: return null
            }
            URI_SCHEME_REGEX.containsMatchIn(trimmed) -> return null
            trimmed == "~" -> {
                val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return null
                runCatching { Path.of(home) }.getOrNull() ?: return null
            }
            trimmed.startsWith("~/") || trimmed.startsWith("~\\") -> {
                if (isPosix && trimmed.contains('\\')) return null
                val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return null
                runCatching { Path.of(home).resolve(trimmed.substring(2)) }.getOrNull() ?: return null
            }
            trimmed.startsWith("~") -> {
                // Reject shell home expansion for other users (e.g. ~root/.ssh)
                return null
            }
            else -> {
                if (isPosix && (trimmed.contains('\\') || WINDOWS_DRIVE_PREFIX.containsMatchIn(trimmed))) {
                    return null
                }
                if (!isPosix && WINDOWS_DRIVE_PREFIX.containsMatchIn(trimmed)) {
                    val sep = trimmed.getOrNull(2)
                    if (sep != '\\' && sep != '/') return null
                }
                runCatching { Path.of(trimmed) }.getOrNull() ?: return null
            }
        }

        val candidate = if (parsed.isAbsolute) {
            parsed
        } else {
            relativeBase.resolve(parsed)
        }

        val resolved = resolveCanonicalPath(candidate) ?: return null
        if (!resolved.startsWith(realWorktree) || resolved == realWorktree) return null

        val rel = realWorktree.relativize(resolved)
        for (i in 0 until rel.nameCount) {
            val seg = rel.getName(i).toString().lowercase()
            if (isProtectedSegment(seg)) {
                return null
            }
        }

        if (kind in DIRECTORY_READ_KINDS && Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS)) {
            if (directoryContainsProtectedEntry(resolved)) return null
        }
        return resolved
    }

    private fun isGlobContainedInWorktree(
        rawGlob: String,
        realWorktree: Path,
        basePaths: List<Path>,
    ): Boolean {
        val trimmed = rawGlob.trim()
        if (trimmed.isEmpty() || trimmed.contains('\u0000')) return false
        if (trimmed.any { it == '{' || it == '}' || it == '[' || it == ']' || it == '?' || it == '\\' }) {
            return false
        }
        if (trimmed.startsWith("/") ||
            trimmed.startsWith("~") ||
            trimmed.startsWith("file:", ignoreCase = true) ||
            URI_SCHEME_REGEX.containsMatchIn(trimmed) ||
            WINDOWS_DRIVE_PREFIX.containsMatchIn(trimmed)
        ) {
            return false
        }

        val rawSegments = trimmed.split('/').filter { it.isNotEmpty() }
        if (rawSegments.isEmpty()) return false
        if (rawSegments.any { it == "." || it == ".." }) return false

        val leadingLiterals = rawSegments.takeWhile { !it.contains('*') }
        if (leadingLiterals.isNotEmpty()) {
            val literalPrefix = leadingLiterals.joinToString("/")
            if (resolveAllowedWorktreePath(literalPrefix, realWorktree, "search") == null) {
                return false
            }
            for (basePath in basePaths) {
                if (Files.isDirectory(basePath, LinkOption.NOFOLLOW_LINKS) &&
                    resolveAllowedWorktreePath(literalPrefix, realWorktree, "search", relativeBase = basePath) == null
                ) {
                    return false
                }
            }
        } else if (basePaths.isEmpty()) {
            // Unanchored glob without a validated subdirectory searches the worktree root.
            return false
        }

        for ((idx, seg) in rawSegments.withIndex()) {
            val lower = seg.lowercase()
            if (!lower.contains('*')) {
                if (isProtectedSegment(lower)) return false
                continue
            }
            if (lower == "**") {
                if (idx == rawSegments.lastIndex) return false
                continue
            }
            if (lower == "*" || lower == "*.*" || lower.startsWith(".")) return false
            if (wildcardSegmentMatchesProtected(lower)) return false
        }
        return true
    }

    private fun isProtectedSegment(lowerSegment: String): Boolean {
        if (lowerSegment in PROTECTED_PATH_SEGMENTS) return true
        return lowerSegment == ".env" || (lowerSegment.startsWith(".env.") && lowerSegment !in SAFE_ENV_TEMPLATE_NAMES)
    }

    private fun directoryContainsProtectedEntry(dir: Path): Boolean = runCatching {
        Files.newDirectoryStream(dir).use { stream ->
            stream.any { child ->
                val name = child.fileName?.toString()?.lowercase() ?: return@any false
                isProtectedSegment(name)
            }
        }
    }.getOrDefault(true)

    private fun wildcardSegmentMatchesProtected(pattern: String): Boolean =
        PROTECTED_GLOB_PROBE_NAMES.any { candidate -> wildcardMatches(pattern, candidate) }

    private fun wildcardMatches(pattern: String, text: String): Boolean {
        var p = 0
        var t = 0
        var starIdx = -1
        var matchIdx = 0
        while (t < text.length) {
            when {
                p < pattern.length && pattern[p] == text[t] -> {
                    p++
                    t++
                }
                p < pattern.length && pattern[p] == '*' -> {
                    starIdx = p
                    matchIdx = t
                    p++
                }
                starIdx != -1 -> {
                    p = starIdx + 1
                    matchIdx++
                    t = matchIdx
                }
                else -> return false
            }
        }
        while (p < pattern.length && pattern[p] == '*') p++
        return p == pattern.length
    }

    private fun allowedNonPathKeysFor(kind: String): Set<String> = when (kind) {
        "read" -> READ_NON_PATH_KEYS
        "edit", "write" -> EDIT_NON_PATH_KEYS
        "delete" -> DELETE_NON_PATH_KEYS
        "move" -> MOVE_NON_PATH_KEYS
        "search" -> SEARCH_NON_PATH_KEYS
        else -> emptySet()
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
        private val ANSI_ESCAPE_REGEX = Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]")
        private val WHITESPACE_RUN_REGEX = Regex("\\s+")
        private val URI_SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]+:")
        private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:")
        private val SAFE_WORKTREE_KINDS = setOf("read", "edit", "write", "delete", "move", "search", "think")
        private val PATH_REQUIRED_KINDS = setOf("read", "edit", "write", "delete", "move", "search")
        private val DIRECTORY_READ_KINDS = setOf("read", "search")
        private val GLOB_ALLOWED_KINDS = setOf("search")
        private val PROTECTED_PATH_SEGMENTS = setOf(
            ".git",
            ".gitmodules",
            ".gitattributes",
            ".hub-worktree.json",
            ".hub-worktrees",
            ".idea",
            ".agents",
            ".claude",
            ".gemini",
            ".codex",
            ".cursor",
            ".mcp.json",
            ".vscode",
            ".envrc",
        )
        private val SAFE_ENV_TEMPLATE_NAMES = setOf(
            ".env.example",
            ".env.sample",
            ".env.dist",
            ".env.template",
        )
        private val PROTECTED_GLOB_PROBE_NAMES = PROTECTED_PATH_SEGMENTS + setOf(
            ".env",
            ".env.local",
            ".env.testing",
            ".env.test",
            ".env.dev",
            ".env.development",
            ".env.prod",
            ".env.production",
            ".env.staging",
            ".env.secret",
        )
        private val GLOB_INPUT_KEYS = setOf(
            "glob",
            "include",
            "includes",
        )
        private val RAW_INPUT_PATH_KEYS = setOf(
            "path",
            "file",
            "filepath",
            "file_path",
            "filename",
            "file_name",
            "targetpath",
            "target_path",
            "targetfile",
            "target_file",
            "targetdir",
            "target_dir",
            "targeturi",
            "target_uri",
            "destination",
            "dest",
            "dst",
            "destpath",
            "dest_path",
            "destinationpath",
            "destination_path",
            "source",
            "src",
            "sourcefile",
            "source_file",
            "from",
            "to",
            "target",
            "oldpath",
            "old_path",
            "newpath",
            "new_path",
            "paths",
            "files",
            "filepaths",
            "file_paths",
            "directory",
            "dir",
            "dirpath",
            "dir_path",
            "folder",
            "folderpath",
            "folder_path",
            "searchpath",
            "search_path",
            "searchdirectory",
            "search_directory",
            "absolutepath",
            "absolute_path",
            "uri",
            "fileuri",
            "file_uri",
            "output",
            "outputpath",
            "output_path",
            "notebookpath",
            "notebook_path",
        )
        private val ALLOWED_LOCATION_META_KEYS = setOf(
            "line",
            "lines",
            "startline",
            "start_line",
            "endline",
            "end_line",
            "column",
            "col",
            "start",
            "end",
            "character",
            "range",
            "type",
        )
        private val COMMON_NON_PATH_KEYS = setOf(
            "description",
            "explanation",
            "reason",
            "summary",
        )
        private val READ_NON_PATH_KEYS = COMMON_NON_PATH_KEYS + setOf(
            "offset",
            "limit",
            "start_line",
            "startline",
            "end_line",
            "endline",
            "line",
            "lines",
            "line_number",
            "linenumber",
            "max_lines",
            "maxlines",
            "page",
            "pages",
            "encoding",
            "format",
            "view_range",
            "viewrange",
            "show_line_numbers",
            "recursive",
            "depth",
            "max_depth",
            "maxdepth",
            "include_hidden",
        )
        private val EDIT_NON_PATH_KEYS = COMMON_NON_PATH_KEYS + setOf(
            "content",
            "contents",
            "text",
            "new_string",
            "newstring",
            "old_string",
            "oldstring",
            "new_str",
            "newstr",
            "old_str",
            "oldstr",
            "replace_all",
            "replaceall",
            "replacement",
            "replacement_content",
            "replacementcontent",
            "target_content",
            "targetcontent",
            "edits",
            "chunks",
            "replacement_chunks",
            "replacementchunks",
            "start_line",
            "startline",
            "end_line",
            "endline",
            "line",
            "insert_line",
            "insertline",
            "allow_multiple",
            "allowmultiple",
            "create_if_missing",
            "createifmissing",
            "overwrite",
            "append",
            "code",
            "code_content",
            "codecontent",
            "new_source",
            "newsource",
            "cell_id",
            "cellid",
            "cell_number",
            "cellnumber",
            "cell_type",
            "celltype",
            "edit_mode",
            "editmode",
            "instruction",
            "empty_file",
            "emptyfile",
            "is_markdown",
            "ismarkdown",
            "complexity",
            "encoding",
        )
        private val DELETE_NON_PATH_KEYS = COMMON_NON_PATH_KEYS + setOf(
            "recursive",
            "force",
        )
        private val MOVE_NON_PATH_KEYS = COMMON_NON_PATH_KEYS + setOf(
            "overwrite",
            "force",
        )
        private val SEARCH_NON_PATH_KEYS = COMMON_NON_PATH_KEYS + setOf(
            "pattern",
            "query",
            "regex",
            "is_regex",
            "isregex",
            "fixed_strings",
            "fixedstrings",
            "literal",
            "case_sensitive",
            "casesensitive",
            "case_insensitive",
            "caseinsensitive",
            "ignore_case",
            "ignorecase",
            "match_per_line",
            "matchperline",
            "multiline",
            "output_mode",
            "outputmode",
            "type",
            "file_type",
            "filetype",
            "head_limit",
            "headlimit",
            "limit",
            "max_results",
            "maxresults",
            "max_depth",
            "maxdepth",
            "offset",
            "context",
            "before_context",
            "after_context",
            "a",
            "b",
            "c",
            "exclude",
            "excludes",
            "ignore",
        )
        private val NESTED_STRUCTURED_KEYS = setOf(
            "edits",
            "chunks",
            "replacement_chunks",
            "replacementchunks",
        )
        private val SCALAR_ARRAY_KEYS = setOf(
            "view_range",
            "viewrange",
            "lines",
            "pages",
            "exclude",
            "excludes",
            "ignore",
        )
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
