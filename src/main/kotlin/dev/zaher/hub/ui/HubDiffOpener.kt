package dev.zaher.hub.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.util.concurrency.AppExecutorUtil
import dev.zaher.hub.domain.ChangedFile
import dev.zaher.hub.domain.HubRuntimeUtil
import dev.zaher.hub.domain.TaskRecord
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

        // Load git base contents and worktree files concurrently off the EDT using IntelliJ's pooled executor
        diffExecutor().execute {
            val pairs = loadDiffFilePairs(task.worktreePath, baseRef, files)

            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) return@invokeLater
                val contentFactory = DiffContentFactory.getInstance()
                val fileTypeManager = FileTypeManager.getInstance()
                val requests = pairs.map { pair ->
                    val fileType = fileTypeManager.getFileTypeByFileName(safeFileName(pair.relPath))
                    val beforeContent = contentFactory.create(project, pair.beforeText, fileType)
                    val afterContent = contentFactory.create(project, pair.afterText, fileType)
                    val displayPath = if (pair.oldPath != null && pair.oldPath != pair.relPath) {
                        "${pair.oldPath} -> ${pair.relPath}"
                    } else {
                        pair.relPath
                    }
                    SimpleDiffRequest(
                        "${task.taskId}: $displayPath (${task.branchName})",
                        beforeContent,
                        afterContent,
                        baseRef,
                        task.branchName,
                    )
                }
                DiffManager.getInstance().showDiff(project, SimpleDiffRequestChain(requests), DiffDialogHints.DEFAULT)
            }, ModalityState.any())
        }
    }

    internal fun loadDiffFilePairs(
        worktreePath: Path,
        baseRef: String,
        files: List<ChangedFile>,
    ): List<DiffFilePair> {
        val executor = diffExecutor()
        val futures = files.map { file ->
            CompletableFuture.supplyAsync({
                loadDiffFilePair(worktreePath, baseRef, file)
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
