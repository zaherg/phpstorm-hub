package dev.zaher.hub.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.chains.DiffRequestProducer
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolder
import com.intellij.util.concurrency.AppExecutorUtil
import dev.zaher.hub.domain.ChangedFile
import dev.zaher.hub.domain.HubRuntimeUtil
import dev.zaher.hub.domain.TaskRecord
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object HubDiffOpener {
    internal const val MAX_DIFF_BYTES = 5 * 1024 * 1024

    internal data class DiffFilePair(
        val relPath: String,
        val beforeText: String,
        val afterText: String,
        val oldPath: String? = null,
    )

    private data class CappedReadResult(
        val bytes: ByteArray,
        val truncated: Boolean,
        val totalBytes: Long,
    )

    private val FALLBACK_DIFF_POOL: ExecutorService by lazy {
        Executors.newFixedThreadPool(4) { r ->
            Thread(r, "hub-diff-io").apply { isDaemon = true }
        }
    }

    fun showTaskDiff(project: Project, task: TaskRecord, baseBranch: String) {
        if (!TrustedProjects.isProjectTrusted(project)) {
            Messages.showErrorDialog(
                project,
                "Project is not trusted. Trust this project in PhpStorm before viewing Hub diffs.",
                "Hub Diff",
            )
            return
        }
        val files = task.changedFiles.ifEmpty { task.filesChanged.map { ChangedFile(it) } }
        if (files.isEmpty()) {
            Messages.showInfoMessage(
                project,
                "No changed files recorded yet for ${task.taskId} on branch ${task.branchName}.",
                "Hub Diff",
            )
            return
        }

        val baseRef = task.baseCommit.takeIf { it.isNotBlank() && it != "HEAD" } ?: baseBranch
        val producers = files.map { file ->
            val displayPath = if (file.oldPath != null && file.oldPath != file.path) {
                "${file.oldPath} -> ${file.path}"
            } else {
                file.path
            }
            val title = "${task.taskId}: $displayPath (${task.branchName})"
            object : DiffRequestProducer {
                override fun getName(): String = displayPath

                override fun process(context: UserDataHolder, indicator: ProgressIndicator): DiffRequest {
                    indicator.checkCanceled()
                    val pair = loadDiffFilePair(task.worktreePath, baseRef, file)
                    indicator.checkCanceled()
                    val fileType = FileTypeManager.getInstance().getFileTypeByFileName(safeFileName(pair.relPath))
                    val contentFactory = DiffContentFactory.getInstance()
                    val beforeContent = contentFactory.create(project, pair.beforeText, fileType)
                    val afterContent = contentFactory.create(project, pair.afterText, fileType)
                    return SimpleDiffRequest(
                        title,
                        beforeContent,
                        afterContent,
                        baseRef,
                        task.branchName,
                    )
                }
            }
        }
        DiffManager.getInstance().showDiff(
            project,
            SimpleDiffRequestChain.fromProducers(producers),
            DiffDialogHints.DEFAULT,
        )
    }

    internal fun loadDiffFilePairs(
        worktreePath: Path,
        baseRef: String,
        files: List<ChangedFile>,
    ): List<DiffFilePair> {
        if (files.isEmpty()) return emptyList()
        if (files.size == 1) {
            return listOf(loadDiffFilePair(worktreePath, baseRef, files[0]))
        }

        val batchSpecs = mutableListOf<Pair<Int, String>>()
        val canBatchRef = baseRef.isNotBlank() && !baseRef.startsWith("-") && baseRef.none { it.isWhitespace() }
        if (canBatchRef) {
            for ((idx, file) in files.withIndex()) {
                val beforeRel = file.oldPath ?: file.path
                if (!file.isUntracked &&
                    isSafeRelativePath(file.path) &&
                    isSafeRelativePath(beforeRel) &&
                    '\n' !in beforeRel &&
                    '\r' !in beforeRel
                ) {
                    batchSpecs.add(idx to beforeRel)
                }
            }
        }

        val batchedBefore: Map<Int, String> = if (batchSpecs.size >= 2) {
            readGitFilesBatch(worktreePath, baseRef, batchSpecs)
        } else {
            emptyMap()
        }

        val executor = diffExecutor()
        val futures = files.mapIndexed { idx, file ->
            CompletableFuture.supplyAsync({
                val relPath = file.path
                if (!isSafeRelativePath(relPath)) {
                    return@supplyAsync DiffFilePair(relPath = relPath, beforeText = "", afterText = "", oldPath = file.oldPath)
                }
                val beforeRelPath = file.oldPath ?: relPath
                val beforeText = when {
                    file.isUntracked || !isSafeRelativePath(beforeRelPath) -> ""
                    batchedBefore.containsKey(idx) -> batchedBefore.getValue(idx)
                    else -> readGitFileSafe(worktreePath, baseRef, beforeRelPath)
                }
                val containedAfterPath = resolveContainedPath(worktreePath, relPath)
                val afterText = if (containedAfterPath != null) {
                    readLocalFileSafe(containedAfterPath)
                } else {
                    ""
                }
                DiffFilePair(
                    relPath = relPath,
                    beforeText = beforeText,
                    afterText = afterText,
                    oldPath = file.oldPath,
                )
            }, executor)
        }
        return futures.map { it.join() }
    }

    internal fun loadDiffFilePair(
        worktreePath: Path,
        baseRef: String,
        file: ChangedFile,
    ): DiffFilePair {
        val relPath = file.path
        if (!isSafeRelativePath(relPath)) {
            return DiffFilePair(relPath = relPath, beforeText = "", afterText = "", oldPath = file.oldPath)
        }

        val beforeRelPath = file.oldPath ?: relPath
        val beforeText = if (!file.isUntracked && isSafeRelativePath(beforeRelPath)) {
            readGitFileSafe(worktreePath, baseRef, beforeRelPath)
        } else {
            ""
        }

        val containedAfterPath = resolveContainedPath(worktreePath, relPath)
        val afterText = if (containedAfterPath != null) {
            readLocalFileSafe(containedAfterPath)
        } else {
            ""
        }

        return DiffFilePair(
            relPath = relPath,
            beforeText = beforeText,
            afterText = afterText,
            oldPath = file.oldPath,
        )
    }

    internal fun safeFileName(relPath: String): String {
        val name = runCatching { Path.of(relPath).fileName?.toString() }.getOrNull()
        if (!name.isNullOrBlank()) return name
        return relPath.substringAfterLast('/').ifBlank { "file.txt" }
    }

    private fun isSafeRelativePath(relPath: String): Boolean {
        if (relPath.isBlank()) return false
        if (relPath.startsWith("/") || relPath.startsWith("\\")) return false
        if (relPath.indexOf('\u0000') >= 0) return false
        if (relPath.length >= 2 && relPath[0].isLetter() && relPath[1] == ':') return false
        val parsed = runCatching { Path.of(relPath) }.getOrNull() ?: return false
        if (parsed.isAbsolute) return false
        for (i in 0 until parsed.nameCount) {
            if (parsed.getName(i).toString() == "..") return false
        }
        if (relPath.split('/', '\\').any { it == ".." }) return false
        return true
    }

    private fun resolveContainedPath(worktreePath: Path, relPath: String): Path? {
        if (!isSafeRelativePath(relPath)) return null
        val realWorktree = runCatching { worktreePath.toRealPath() }.getOrNull() ?: return null
        val candidate = realWorktree.resolve(relPath).normalize()
        if (!candidate.startsWith(realWorktree) || candidate == realWorktree) return null
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return null
        val realCandidate = runCatching { candidate.toRealPath() }.getOrNull() ?: return null
        if (!realCandidate.startsWith(realWorktree) || realCandidate == realWorktree) return null
        return realCandidate
    }

    private fun readLocalFileSafe(path: Path): String {
        if (!Files.isRegularFile(path)) return ""
        val size = runCatching { Files.size(path) }.getOrNull() ?: return ""
        if (size > MAX_DIFF_BYTES) {
            return tooLargePlaceholder(size)
        }
        val result = runCatching {
            Files.newInputStream(path).use { readCappedBytes(it, MAX_DIFF_BYTES) }
        }.getOrNull() ?: return ""
        if (result.truncated) {
            return tooLargePlaceholder(result.totalBytes)
        }
        return decodeTextOrPlaceholder(result.bytes)
    }

    private fun readGitFileSafe(worktreePath: Path, ref: String, relPath: String): String {
        if (ref.isBlank() || ref.startsWith("-") || !isSafeRelativePath(relPath)) return ""
        val proc = runCatching {
            val pb = ProcessBuilder(
                "git", "-C", worktreePath.toString(),
                "-c", "core.fsmonitor=false",
                "-c", "core.hooksPath=/dev/null",
                "show", "--end-of-options", "$ref:$relPath",
            )
            val env = pb.environment()
            runCatching {
                HubRuntimeUtil.loginEnvironment().forEach { (k, v) -> env[k] = v }
            }
            pb.start()
        }.getOrNull() ?: return ""

        val outFuture = readCappedAsync(proc.inputStream, MAX_DIFF_BYTES)
        val errFuture = drainAsync(proc.errorStream)

        val finished = try {
            proc.waitFor(15, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            HubRuntimeUtil.terminateProcessTree(proc)
            Thread.currentThread().interrupt()
            return ""
        }
        if (!finished) {
            HubRuntimeUtil.terminateProcessTree(proc)
            return ""
        }
        runCatching { errFuture.get(500, TimeUnit.MILLISECONDS) }
        if (proc.exitValue() != 0) return ""
        val result = runCatching { outFuture.get(2, TimeUnit.SECONDS) }.getOrNull() ?: return ""
        if (result.truncated) {
            return tooLargePlaceholder(result.totalBytes)
        }
        return decodeTextOrPlaceholder(result.bytes)
    }

    private fun readGitFilesBatch(
        worktreePath: Path,
        ref: String,
        specs: List<Pair<Int, String>>,
    ): Map<Int, String> {
        val proc = runCatching {
            val pb = ProcessBuilder(
                "git", "-C", worktreePath.toString(),
                "-c", "core.fsmonitor=false",
                "-c", "core.hooksPath=/dev/null",
                "cat-file", "--batch",
            )
            val env = pb.environment()
            runCatching {
                HubRuntimeUtil.loginEnvironment().forEach { (k, v) -> env[k] = v }
            }
            pb.start()
        }.getOrNull() ?: return emptyMap()

        val errFuture = drainAsync(proc.errorStream)
        val writerThread = Thread({
            runCatching {
                proc.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                    for ((_, relPath) in specs) {
                        writer.write("$ref:$relPath\n")
                    }
                    writer.flush()
                }
            }
        }, "hub-diff-batch-stdin").apply {
            isDaemon = true
            start()
        }

        val results = HashMap<Int, String>(specs.size)
        var parseOk = true
        try {
            BufferedInputStream(proc.inputStream, 16_384).use { input ->
                for ((idx, _) in specs) {
                    val header = readHeaderLine(input)
                    if (header == null) {
                        parseOk = false
                        break
                    }
                    if (header.endsWith(" missing") || header.endsWith(" ambiguous")) {
                        results[idx] = ""
                        continue
                    }
                    val parts = header.split(' ')
                    val size = if (parts.size == 3) parts[2].toLongOrNull() else null
                    if (size == null || size < 0L) {
                        parseOk = false
                        break
                    }
                    val objType = parts[1]
                    if (objType != "blob") {
                        if (!skipExactBytes(input, size) || !consumeBatchNewline(input)) {
                            parseOk = false
                            break
                        }
                        results[idx] = ""
                    } else if (size > MAX_DIFF_BYTES) {
                        if (!skipExactBytes(input, size) || !consumeBatchNewline(input)) {
                            parseOk = false
                            break
                        }
                        results[idx] = tooLargePlaceholder(size)
                    } else {
                        val bytes = readExactBytes(input, size.toInt())
                        if (bytes == null || !consumeBatchNewline(input)) {
                            parseOk = false
                            break
                        }
                        results[idx] = decodeTextOrPlaceholder(bytes)
                    }
                }
            }
        } catch (_: Exception) {
            parseOk = false
        }

        runCatching { writerThread.join(2_000) }
        val finished = try {
            proc.waitFor(15, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            HubRuntimeUtil.terminateProcessTree(proc)
            Thread.currentThread().interrupt()
            return emptyMap()
        }
        if (!finished) {
            HubRuntimeUtil.terminateProcessTree(proc)
            return emptyMap()
        }
        runCatching { errFuture.get(500, TimeUnit.MILLISECONDS) }
        if (!parseOk || proc.exitValue() != 0) {
            return emptyMap()
        }
        return results
    }

    private fun readHeaderLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8)
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= 4096) return null
                out.write(b)
            }
        }
        return out.toString(StandardCharsets.UTF_8)
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray? {
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(bytes, offset, count - offset)
            if (n < 0) return null
            offset += n
        }
        return bytes
    }

    private fun skipExactBytes(input: InputStream, count: Long): Boolean {
        val buf = ByteArray(8192)
        var remaining = count
        while (remaining > 0L) {
            val toRead = minOf(remaining, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, toRead)
            if (n < 0) return false
            remaining -= n
        }
        return true
    }

    private fun consumeBatchNewline(input: InputStream): Boolean {
        val b = input.read()
        return b == '\n'.code
    }

    private fun readCappedAsync(stream: InputStream, maxBytes: Int): CompletableFuture<CappedReadResult> {
        val future = CompletableFuture<CappedReadResult>()
        val thread = Thread({
            try {
                future.complete(readCappedBytes(stream, maxBytes))
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }, "hub-diff-stdout")
        thread.isDaemon = true
        thread.start()
        return future
    }

    private fun drainAsync(stream: InputStream): CompletableFuture<Unit> {
        val future = CompletableFuture<Unit>()
        val thread = Thread({
            try {
                stream.use { input ->
                    val buf = ByteArray(4096)
                    while (input.read(buf) >= 0) {
                        // discard stderr bytes so process never blocks on full pipe
                    }
                }
                future.complete(Unit)
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }, "hub-diff-stderr")
        thread.isDaemon = true
        thread.start()
        return future
    }

    private fun readCappedBytes(stream: InputStream, maxBytes: Int): CappedReadResult {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        var truncated = false
        stream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (!truncated) {
                    val remaining = maxBytes - out.size()
                    if (n <= remaining) {
                        out.write(buf, 0, n)
                    } else {
                        if (remaining > 0) out.write(buf, 0, remaining)
                        truncated = true
                    }
                }
            }
        }
        return CappedReadResult(bytes = out.toByteArray(), truncated = truncated, totalBytes = total)
    }

    private fun tooLargePlaceholder(sizeBytes: Long): String =
        "[File too large to diff: $sizeBytes bytes (limit $MAX_DIFF_BYTES bytes)]"

    private fun decodeTextOrPlaceholder(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sampleLimit = minOf(bytes.size, 8192)
        for (i in 0 until sampleLimit) {
            if (bytes[i] == 0.toByte()) return "[Binary file, ${bytes.size} bytes]"
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun diffExecutor(): ExecutorService {
        if (runCatching { ApplicationManager.getApplication() }.getOrNull() != null) {
            runCatching { AppExecutorUtil.getAppExecutorService() }.getOrNull()?.let { return it }
        }
        return FALLBACK_DIFF_POOL
    }
}
