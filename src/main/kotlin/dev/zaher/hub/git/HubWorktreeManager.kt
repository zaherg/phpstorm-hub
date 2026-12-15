package dev.zaher.hub.git

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.util.concurrency.AppExecutorUtil
import dev.zaher.hub.domain.ChangedFile
import dev.zaher.hub.domain.HubRuntimeUtil
import dev.zaher.hub.domain.WorktreeBootstrapConfig
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class CreatedWorktree(
    val taskId: String,
    val branchName: String,
    val baseBranch: String,
    val worktreePath: Path,
    val baseCommit: String = "HEAD",
)

data class WorktreeGitSummary(
    val headCommit: String?,
    val changedFiles: List<String>,
    val detailedFiles: List<ChangedFile> = emptyList(),
    val hasUncommittedChanges: Boolean = false,
)

data class OrphanedWorktree(
    val taskId: String,
    val branchName: String,
    val worktreePath: Path,
)

class HubWorktreeManager(
    private val notifyVfs: Boolean = true,
) {
    fun createWorktree(
        repoRoot: Path,
        taskId: String,
        bootstrap: WorktreeBootstrapConfig,
    ): CreatedWorktree {
        val canonicalRoot = repoRoot.toAbsolutePath().normalize()
        val gitInfo = resolveGitLayout(canonicalRoot)
        val fastHead = readHeadFast(gitInfo)

        if (!bootstrap.enabled) {
            val baseBranch = fastHead?.first
                ?: if (gitInfo != null) {
                    runGit(canonicalRoot, listOf("rev-parse", "--abbrev-ref", "HEAD")).orEmpty().ifBlank { "HEAD" }
                } else {
                    "HEAD"
                }
            val baseCommit = fastHead?.second
                ?: if (gitInfo != null) {
                    runGit(canonicalRoot, listOf("rev-parse", "--verify", "HEAD")).orEmpty().ifBlank { "HEAD" }
                } else {
                    "HEAD"
                }
            return CreatedWorktree(
                taskId = taskId,
                branchName = baseBranch,
                baseBranch = baseBranch,
                worktreePath = canonicalRoot,
                baseCommit = baseCommit,
            )
        }

        if (gitInfo == null) {
            throw IllegalStateException(
                "Cannot create isolated worktree: '$canonicalRoot' is not a Git repository. Initialize Git with at least one commit or disable worktree isolation.",
            )
        }

        val baseCommit = fastHead?.second
            ?: runGit(canonicalRoot, listOf("rev-parse", "--verify", "HEAD"))
            ?: throw IllegalStateException(
                "Cannot create isolated worktree: Git repository at '$canonicalRoot' has no commits yet (HEAD does not resolve). Create an initial commit first.",
            )

        require(isValidTaskId(taskId)) {
            "Invalid taskId '$taskId': must match ${SAFE_TASK_ID_REGEX.pattern} and not be '.' or '..' or start with '-'."
        }

        val baseBranch = fastHead?.first
            ?: runGit(canonicalRoot, listOf("rev-parse", "--abbrev-ref", "HEAD")).orEmpty().ifBlank { "HEAD" }

        ensureExcludeEntry(canonicalRoot, gitInfo)

        val worktreesDir = canonicalRoot.resolve(WORKTREES_DIR_NAME)
        if (Files.isSymbolicLink(worktreesDir)) {
            throw IllegalStateException("Refusing to create worktree inside symlinked directory: $worktreesDir")
        }
        Files.createDirectories(worktreesDir)

        val branchName = "hub/$taskId"
        val worktreePath = worktreesDir.resolve(taskId)
        if (Files.exists(worktreePath, LinkOption.NOFOLLOW_LINKS)) {
            removeWorktree(canonicalRoot, worktreePath, branchName, deleteBranch = true, forceDeleteBranch = true)
        }

        try {
            val addRes = execProcess(
                command = listOf(
                    "git", "-C", canonicalRoot.toString(),
                    "-c", "core.fsmonitor=false",
                    "-c", "core.hooksPath=/dev/null",
                    "worktree", "add", "-B", branchName, "--", worktreePath.toString(), "HEAD",
                ),
                cwd = canonicalRoot,
                timeoutSeconds = 60,
            )
            if (addRes.exitCode != 0) {
                throw IllegalStateException("git worktree add failed: ${addRes.stderr.ifBlank { addRes.stdout }}")
            }

            writeMarker(worktreePath, taskId, branchName)
            bootstrapIgnoredPaths(canonicalRoot, worktreePath, bootstrap)
        } catch (t: Throwable) {
            runCatching {
                removeWorktree(
                    repoRoot = canonicalRoot,
                    worktreePath = worktreePath,
                    branchName = branchName,
                    deleteBranch = true,
                    forceDeleteBranch = true,
                )
            }
            throw t
        }

        refreshVfs()

        return CreatedWorktree(
            taskId = taskId,
            branchName = branchName,
            baseBranch = baseBranch,
            worktreePath = worktreePath,
            baseCommit = baseCommit,
        )
    }

    fun gitSummary(worktreePath: Path, baseRef: String = "HEAD"): WorktreeGitSummary {
        val canonicalWt = worktreePath.toAbsolutePath().normalize()
        val fastHead = resolveGitLayout(canonicalWt)?.let { readHeadFast(it)?.second }
        val executor = ioExecutor()

        val statusFuture = CompletableFuture.supplyAsync({
            runGitResult(canonicalWt, listOf("-c", "core.quotepath=false", "status", "--porcelain", "-uall"))
        }, executor)

        val diffFuture = if (baseRef.isNotBlank() && baseRef != "HEAD") {
            CompletableFuture.supplyAsync({
                runGit(
                    canonicalWt,
                    listOf("-c", "core.quotepath=false", "diff", "--name-status", "-M", "--end-of-options", "$baseRef...HEAD"),
                )
            }, executor)
        } else {
            CompletableFuture.completedFuture(null)
        }

        val headFuture = if (fastHead != null) {
            CompletableFuture.completedFuture(fastHead)
        } else {
            CompletableFuture.supplyAsync({
                runGit(canonicalWt, listOf("rev-parse", "--verify", "HEAD"))
            }, executor)
        }

        val statusRes = statusFuture.join()
        if (statusRes.exitCode != 0) {
            throw IllegalStateException(
                "git status failed in $canonicalWt: ${statusRes.stderr.ifBlank { statusRes.stdout }}",
            )
        }

        val byPath = LinkedHashMap<String, ChangedFile>()

        parseDiffNameStatus(diffFuture.join()).forEach { file ->
            byPath[file.path] = file
        }

        val statusFiles = parseStatusPorcelain(statusRes.stdout.trimEnd('\r', '\n'))
        val hasUncommitted = statusFiles.isNotEmpty()
        statusFiles.forEach { file ->
            val existing = byPath[file.path]
            byPath[file.path] = if (existing != null) {
                existing.copy(
                    oldPath = file.oldPath ?: existing.oldPath,
                    isUntracked = existing.isUntracked && file.isUntracked,
                )
            } else {
                file
            }
        }

        val detailed = capChangedFiles(byPath.values)
        return WorktreeGitSummary(
            headCommit = headFuture.join(),
            changedFiles = detailed.map { it.path },
            detailedFiles = detailed,
            hasUncommittedChanges = hasUncommitted,
        )
    }

    private fun capChangedFiles(files: Collection<ChangedFile>): List<ChangedFile> {
        if (files.size <= MAX_CHANGED_FILES) return files.toList()
        val capped = ArrayList<ChangedFile>(MAX_CHANGED_FILES)
        for (file in files) {
            if (!file.isUntracked) {
                capped.add(file)
                if (capped.size >= MAX_CHANGED_FILES) return capped
            }
        }
        for (file in files) {
            if (file.isUntracked) {
                capped.add(file)
                if (capped.size >= MAX_CHANGED_FILES) return capped
            }
        }
        return capped
    }

    fun removeWorktree(
        repoRoot: Path,
        worktreePath: Path,
        branchName: String? = null,
        deleteBranch: Boolean = true,
        forceDeleteBranch: Boolean = true,
    ) {
        val canonicalRoot = repoRoot.toAbsolutePath().normalize()
        val worktreesDir = canonicalRoot.resolve(WORKTREES_DIR_NAME)
        val canonicalWt = worktreePath.toAbsolutePath().normalize()
        if (canonicalWt == canonicalRoot) return
        if (Files.isSymbolicLink(worktreesDir) || Files.isSymbolicLink(worktreePath) || Files.isSymbolicLink(canonicalWt)) {
            return
        }

        val safeWt: Path? = if (Files.exists(worktreesDir, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(worktreesDir, LinkOption.NOFOLLOW_LINKS)) return
            val realWorktreesDir = runCatching { worktreesDir.toRealPath() }.getOrNull() ?: return
            val wtParent = canonicalWt.parent ?: return
            val realWtParent = if (Files.exists(wtParent, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(wtParent)) return
                runCatching { wtParent.toRealPath() }.getOrNull() ?: return
            } else {
                return
            }
            if (realWtParent != realWorktreesDir) return
            val fileName = canonicalWt.fileName ?: return
            val candidate = realWorktreesDir.resolve(fileName)
            if (Files.isSymbolicLink(candidate)) return
            if (candidate.toAbsolutePath().normalize().parent != realWorktreesDir) return
            candidate
        } else {
            if (canonicalWt.parent != worktreesDir) return
            null
        }

        if (safeWt != null) {
            execProcess(
                command = listOf(
                    "git", "-C", canonicalRoot.toString(),
                    "-c", "core.fsmonitor=false",
                    "-c", "core.hooksPath=/dev/null",
                    "worktree", "remove", "--force", "--", safeWt.toString(),
                ),
                cwd = canonicalRoot,
                timeoutSeconds = 30,
            )
            if (Files.exists(safeWt, LinkOption.NOFOLLOW_LINKS)) {
                runCatching { deleteRecursivelyNoFollow(safeWt) }
            }
        }

        execProcess(
            command = listOf(
                "git", "-C", canonicalRoot.toString(),
                "-c", "core.fsmonitor=false",
                "-c", "core.hooksPath=/dev/null",
                "worktree", "prune",
            ),
            cwd = canonicalRoot,
            timeoutSeconds = 15,
        )
        if (deleteBranch && !branchName.isNullOrBlank() && isSafeHubBranch(branchName)) {
            val deleteFlag = if (forceDeleteBranch) "-D" else "-d"
            execProcess(
                command = listOf(
                    "git", "-C", canonicalRoot.toString(),
                    "-c", "core.fsmonitor=false",
                    "-c", "core.hooksPath=/dev/null",
                    "branch", deleteFlag, "--", branchName,
                ),
                cwd = canonicalRoot,
                timeoutSeconds = 15,
            )
        }
        refreshVfs()
    }

    fun hasUnmergedCommits(repoRoot: Path, branchName: String): Boolean {
        if (!isSafeRefName(branchName)) return false
        val canonicalRoot = repoRoot.toAbsolutePath().normalize()
        val countStr = runGit(
            canonicalRoot,
            listOf("rev-list", "--count", "--end-of-options", "HEAD..$branchName"),
        ) ?: return false
        return (countStr.trim().toIntOrNull() ?: 0) > 0
    }

    fun mergeBranch(
        repoRoot: Path,
        branchName: String,
        expectedCommitPrefix: String? = null,
    ): Pair<Boolean, String> {
        if (!isSafeHubBranch(branchName)) {
            return false to "Refusing to merge invalid or non-hub branch: '$branchName'"
        }
        val canonicalRoot = repoRoot.toAbsolutePath().normalize()
        val pinnedSha = expectedCommitPrefix?.trim()?.takeIf { it.isNotEmpty() }
            ?: return false to "Refusing to merge '$branchName' without a pinned full commit SHA. Re-review the task before merging."
        if (!FULL_COMMIT_SHA_REGEX.matches(pinnedSha)) {
            return false to "Refusing to merge '$branchName': expected a full 40-character commit SHA, got '$pinnedSha'."
        }
        val tipSha = runGit(canonicalRoot, listOf("rev-parse", "--verify", "refs/heads/$branchName"))?.trim()
            ?: return false to "Could not resolve branch tip for '$branchName'."
        if (!tipSha.equals(pinnedSha, ignoreCase = true)) {
            return false to "Branch '$branchName' changed since review (expected ${pinnedSha.take(12)}, found ${tipSha.take(12)}). Re-review the diff before merging."
        }
        val res = execProcess(
            command = listOf(
                "git", "-C", canonicalRoot.toString(),
                "merge", "--no-ff", "--no-edit", "--", tipSha,
            ),
            cwd = canonicalRoot,
            timeoutSeconds = 60,
        )
        return if (res.exitCode == 0) {
            refreshVfs()
            true to res.stdout.trim().ifEmpty { "Merged $branchName into current branch." }
        } else {
            val err = res.stderr.ifBlank { res.stdout }.trim()
            false to err.ifEmpty { "git merge failed with exit code ${res.exitCode}" }
        }
    }

    fun findOrphanedWorktrees(repoRoot: Path, activeTaskIds: Set<String> = emptySet()): List<OrphanedWorktree> {
        val dir = repoRoot.toAbsolutePath().normalize().resolve(WORKTREES_DIR_NAME)
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return Files.list(dir).use { stream ->
            stream.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                .toList()
                .mapNotNull { wtDir ->
                    val marker = wtDir.resolve(MARKER_FILE_NAME)
                    if (Files.isSymbolicLink(marker) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                        return@mapNotNull null
                    }
                    val taskId = wtDir.fileName?.toString() ?: return@mapNotNull null
                    if (!isValidTaskId(taskId)) return@mapNotNull null
                    if (taskId in activeTaskIds) return@mapNotNull null
                    OrphanedWorktree(
                        taskId = taskId,
                        branchName = "hub/$taskId",
                        worktreePath = wtDir,
                    )
                }
        }
    }

    internal fun bootstrapIgnoredPaths(
        repoRoot: Path,
        worktreePath: Path,
        bootstrap: WorktreeBootstrapConfig,
    ) {
        val osName = System.getProperty("os.name").orEmpty()
        val isMac = osName.contains("mac", ignoreCase = true)
        val isWindows = osName.contains("win", ignoreCase = true)
        val realRepoRoot = repoRoot.toRealPath()
        val realWorktreePath = worktreePath.toRealPath()

        val pairs = bootstrap.pathsToClone.mapNotNull { rel ->
            val clean = rel.trim().removePrefix("/")
            if (clean.isEmpty() || clean.contains("..") || clean.startsWith("\\")) return@mapNotNull null
            val relPath = runCatching { Path.of(clean) }.getOrNull() ?: return@mapNotNull null
            if (relPath.isAbsolute) return@mapNotNull null
            for (i in 0 until relPath.nameCount) {
                val seg = relPath.getName(i).toString().lowercase()
                if (seg == ".git" || seg == WORKTREES_DIR_NAME || seg == MARKER_FILE_NAME) {
                    return@mapNotNull null
                }
            }

            val src = repoRoot.resolve(relPath).normalize()
            val dst = worktreePath.resolve(relPath).normalize()
            if (!src.startsWith(repoRoot) || !dst.startsWith(worktreePath)) return@mapNotNull null
            if (!Files.exists(src, LinkOption.NOFOLLOW_LINKS) || Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
                return@mapNotNull null
            }
            if (Files.isSymbolicLink(src)) return@mapNotNull null

            val realSrc = runCatching { src.toRealPath() }.getOrNull() ?: return@mapNotNull null
            if (!realSrc.startsWith(realRepoRoot) || realSrc == realRepoRoot) return@mapNotNull null
            val normalizedDst = realWorktreePath.resolve(relPath).normalize()
            if (!normalizedDst.startsWith(realWorktreePath) || normalizedDst == realWorktreePath) {
                return@mapNotNull null
            }
            if (!hasNoSymlinkAncestors(realWorktreePath, relPath)) return@mapNotNull null
            realSrc to normalizedDst
        }

        if (pairs.size == 1) {
            cloneSinglePath(pairs[0].first, pairs[0].second, realWorktreePath, isMac)
        } else if (pairs.size > 1) {
            val executor = ioExecutor()
            val futures = pairs.map { (src, dst) ->
                CompletableFuture.runAsync({ cloneSinglePath(src, dst, realWorktreePath, isMac) }, executor)
            }
            try {
                CompletableFuture.allOf(*futures.toTypedArray()).join()
            } catch (e: CompletionException) {
                when (val cause = e.cause) {
                    is RuntimeException -> throw cause
                    is Error -> throw cause
                    null -> throw e
                    else -> throw IllegalStateException("Worktree bootstrap failed: ${cause.message}", cause)
                }
            }
        }

        val postCmd = bootstrap.customPostCreateCommand?.trim()
        if (!postCmd.isNullOrEmpty()) {
            val command = if (isWindows) {
                listOf("cmd.exe", "/c", postCmd)
            } else {
                listOf("/bin/sh", "-c", postCmd)
            }
            val res = execProcess(
                command = command,
                cwd = worktreePath,
                timeoutSeconds = 300,
            )
            if (res.exitCode != 0) {
                throw IllegalStateException("Worktree post-create command failed: ${res.stderr.ifBlank { res.stdout }}")
            }
        }
    }

    private fun cloneSinglePath(src: Path, dst: Path, realWorktreePath: Path, isMac: Boolean) {
        dst.parent?.let { parent ->
            val relParent = runCatching { realWorktreePath.relativize(parent) }.getOrNull() ?: return
            if (!hasNoSymlinkAncestors(realWorktreePath, relParent)) return
            Files.createDirectories(parent)
            val realParent = runCatching { parent.toRealPath() }.getOrNull() ?: return
            if (!realParent.startsWith(realWorktreePath)) return
        }
        if (Files.isSymbolicLink(dst)) return

        val cloned = if (isMac) {
            val fastCloned = MacClonefile.tryCloneNoFollow(src, dst)
            val macCloned = if (fastCloned) {
                true
            } else {
                if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { deleteRecursivelyNoFollow(dst) }
                }
                val res = execProcess(
                    command = listOf("cp", "-cR", "--", src.toString(), dst.toString()),
                    cwd = realWorktreePath,
                    timeoutSeconds = 60,
                )
                if (res.exitCode == 0) {
                    true
                } else {
                    if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
                        runCatching { deleteRecursivelyNoFollow(dst) }
                    }
                    false
                }
            }
            if (macCloned && Files.isDirectory(dst, LinkOption.NOFOLLOW_LINKS)) {
                stripEscapingSymlinks(dst, isMac = true)
            }
            macCloned
        } else {
            false
        }

        if (!cloned) {
            // Never fall back to a writable symlink pointing into the main checkout; always copy with NOFOLLOW_LINKS
            if (Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS)
            } else if (Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS)) {
                copyDirectoryFallback(src, dst)
            }
        }
    }

    private fun hasNoSymlinkAncestors(realBase: Path, relPath: Path): Boolean {
        var cur = realBase
        for (i in 0 until relPath.nameCount) {
            cur = cur.resolve(relPath.getName(i))
            if (Files.isSymbolicLink(cur)) return false
        }
        return true
    }

    private fun stripEscapingSymlinks(root: Path, isMac: Boolean) {
        val realRoot = runCatching { root.toRealPath() }.getOrNull() ?: return
        if (isMac) {
            // BSD find -P uses dirent d_type and avoids lstat() on regular files inside large vendor/ trees.
            val res = runCatching {
                execProcess(
                    command = listOf("find", "-P", realRoot.toString(), "-type", "l", "-print0"),
                    cwd = realRoot,
                    timeoutSeconds = 60,
                )
            }.getOrNull()
            if (res != null && res.exitCode == 0 && !res.stdoutTruncated) {
                for (raw in res.stdout.split('\u0000')) {
                    if (raw.isEmpty()) continue
                    val link = Path.of(raw)
                    if (!isSafeInternalSymlink(link, realRoot)) {
                        runCatching { Files.deleteIfExists(link) }
                    }
                }
                return
            }
        }
        stripEscapingSymlinksWalk(realRoot)
    }

    private fun stripEscapingSymlinksWalk(realRoot: Path) {
        Files.walkFileTree(
            realRoot,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (Files.isSymbolicLink(dir) || attrs.isSymbolicLink) {
                        if (!isSafeInternalSymlink(dir, realRoot)) {
                            runCatching { Files.deleteIfExists(dir) }
                        }
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (Files.isSymbolicLink(file) || attrs.isSymbolicLink) {
                        if (!isSafeInternalSymlink(file, realRoot)) {
                            runCatching { Files.deleteIfExists(file) }
                        }
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    internal fun isSafeInternalSymlink(link: Path, realRoot: Path): Boolean {
        val rawTarget = runCatching { Files.readSymbolicLink(link) }.getOrNull() ?: return false
        if (rawTarget.isAbsolute) return false
        val parent = link.parent ?: return false
        val normalizedLink = link.toAbsolutePath().normalize()
        if (!normalizedLink.startsWith(realRoot) || normalizedLink == realRoot) return false
        val lexicalTarget = parent.resolve(rawTarget).normalize()
        if (!lexicalTarget.startsWith(realRoot) || lexicalTarget == realRoot) return false
        val realTarget = runCatching { link.toRealPath() }.getOrNull() ?: return false
        if (!realTarget.startsWith(realRoot) || realTarget == realRoot) return false
        if (normalizedLink.startsWith(realTarget)) return false
        return true
    }

    internal fun copyDirectoryFallback(src: Path, dst: Path) {
        val realSrc = src.toRealPath()
        val pendingSymlinks = mutableListOf<Pair<Path, Path>>()
        Files.walkFileTree(
            realSrc,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (Files.isSymbolicLink(dir) || attrs.isSymbolicLink) {
                        collectRelativeSymlink(dir, realSrc, pendingSymlinks)
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    val target = dst.resolve(realSrc.relativize(dir))
                    Files.createDirectories(target)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (Files.isSymbolicLink(file) || attrs.isSymbolicLink) {
                        collectRelativeSymlink(file, realSrc, pendingSymlinks)
                        return FileVisitResult.CONTINUE
                    }
                    if (attrs.isRegularFile) {
                        val target = dst.resolve(realSrc.relativize(file))
                        target.parent?.let { Files.createDirectories(it) }
                        Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS)
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        if (pendingSymlinks.isNotEmpty() && Files.isDirectory(dst, LinkOption.NOFOLLOW_LINKS)) {
            val realDst = dst.toRealPath()
            for ((relPath, rawTarget) in pendingSymlinks) {
                val dstLink = realDst.resolve(relPath).normalize()
                if (!dstLink.startsWith(realDst) || dstLink == realDst) continue
                if (Files.exists(dstLink, LinkOption.NOFOLLOW_LINKS)) continue
                dstLink.parent?.let { Files.createDirectories(it) }
                runCatching { Files.createSymbolicLink(dstLink, rawTarget) }
            }
            for ((relPath, _) in pendingSymlinks) {
                val dstLink = realDst.resolve(relPath).normalize()
                if (Files.isSymbolicLink(dstLink) && !isSafeInternalSymlink(dstLink, realDst)) {
                    runCatching { Files.deleteIfExists(dstLink) }
                }
            }
        }
    }

    private fun collectRelativeSymlink(link: Path, realSrc: Path, out: MutableList<Pair<Path, Path>>) {
        val rawTarget = runCatching { Files.readSymbolicLink(link) }.getOrNull() ?: return
        if (rawTarget.isAbsolute) return
        val relPath = runCatching { realSrc.relativize(link) }.getOrNull() ?: return
        val lexicalTarget = link.parent?.resolve(rawTarget)?.normalize() ?: return
        if (!lexicalTarget.startsWith(realSrc) || lexicalTarget == realSrc) return
        out.add(relPath to rawTarget)
    }

    internal fun deleteRecursivelyNoFollow(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(path)
            return
        }
        Files.walkFileTree(
            path,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun ensureExcludeEntry(repoRoot: Path, gitInfo: GitLayout?) {
        val commonDir = gitInfo?.commonDir
            ?: runGit(repoRoot, listOf("rev-parse", "--git-common-dir"))?.let { repoRoot.resolve(it).normalize() }
            ?: return
        val excludeFile = commonDir.resolve("info/exclude")
        synchronized(EXCLUDE_LOCK) {
            Files.createDirectories(excludeFile.parent)
            val existing = if (Files.isRegularFile(excludeFile)) Files.readString(excludeFile) else ""
            val lines = existing.lines().map { it.trim() }
            val needed = listOf("$WORKTREES_DIR_NAME/", MARKER_FILE_NAME)
            val missing = needed.filter { it !in lines }
            if (missing.isNotEmpty()) {
                val prefix = if (existing.isEmpty() || existing.endsWith("\n")) "" else "\n"
                val toAppend = prefix + missing.joinToString("\n") + "\n"
                Files.writeString(
                    excludeFile,
                    toAppend,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND,
                )
            }
        }
    }

    private data class GitLayout(val gitDir: Path, val commonDir: Path)

    private fun resolveGitLayout(dir: Path): GitLayout? {
        val dotGit = dir.resolve(".git")
        if (Files.isDirectory(dotGit)) {
            return GitLayout(dotGit, dotGit)
        }
        if (Files.isRegularFile(dotGit)) {
            val raw = runCatching { Files.readString(dotGit) }.getOrNull() ?: return null
            val match = GITDIR_REGEX.find(raw) ?: return null
            val gitDir = dir.resolve(match.groupValues[1].trim()).normalize()
            val commonFile = gitDir.resolve("commondir")
            val commonDir = if (Files.isRegularFile(commonFile)) {
                gitDir.resolve(Files.readString(commonFile).trim()).normalize()
            } else {
                gitDir
            }
            return GitLayout(gitDir, commonDir)
        }
        return null
    }

    private fun readHeadFast(layout: GitLayout?): Pair<String, String?>? {
        if (layout == null) return null
        val headFile = layout.gitDir.resolve("HEAD")
        if (!Files.isRegularFile(headFile)) return null
        val raw = runCatching { Files.readString(headFile).trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        if (raw.startsWith("ref:")) {
            val ref = raw.removePrefix("ref:").trim()
            if (ref.isBlank() || ref.startsWith("-")) return null
            val branch = ref.removePrefix("refs/heads/")
            if (branch.isBlank() || branch.startsWith("-")) return null
            val normalizedCommon = layout.commonDir.normalize()
            val looseRef = normalizedCommon.resolve(ref).normalize()
            val fullSha = if (looseRef.startsWith(normalizedCommon) && Files.isRegularFile(looseRef)) {
                runCatching {
                    val content = Files.readString(looseRef).trim()
                    if (FULL_COMMIT_SHA_REGEX.matches(content)) content.lowercase() else null
                }.getOrNull()
            } else {
                null
            }
            return branch to fullSha
        }
        if (!FULL_COMMIT_SHA_REGEX.matches(raw)) return null
        return "HEAD" to raw.lowercase()
    }

    private fun parseDiffNameStatus(output: String?): List<ChangedFile> {
        if (output.isNullOrBlank()) return emptyList()
        return output.lines().mapNotNull { rawLine ->
            val line = rawLine.trimEnd('\r')
            if (line.isBlank()) return@mapNotNull null
            val parts = line.split('\t')
            if (parts.size < 2) return@mapNotNull null
            val status = parts[0].trim()
            val isRenameOrCopy = status.startsWith("R") || status.startsWith("C")
            if (isRenameOrCopy && parts.size >= 3) {
                val oldPath = unquotePorcelainPath(parts[1])
                val newPath = unquotePorcelainPath(parts[2])
                if (newPath.isEmpty() || newPath == MARKER_FILE_NAME) return@mapNotNull null
                ChangedFile(path = newPath, oldPath = oldPath.ifEmpty { null }, isUntracked = false)
            } else {
                val path = unquotePorcelainPath(parts[1])
                if (path.isEmpty() || path == MARKER_FILE_NAME) return@mapNotNull null
                ChangedFile(path = path, oldPath = null, isUntracked = false)
            }
        }
    }

    private fun parseStatusPorcelain(output: String?): List<ChangedFile> {
        if (output.isNullOrBlank()) return emptyList()
        return output.lines().mapNotNull { rawLine ->
            val line = rawLine.trimEnd('\r')
            if (line.length < 4) return@mapNotNull null
            val xy = line.substring(0, 2)
            val rest = line.substring(3)
            val isUntracked = xy == "??"
            val isRenameOrCopy = 'R' in xy || 'C' in xy
            val (path, oldPath) = if (isRenameOrCopy) {
                val pair = splitPorcelainRename(rest)
                if (pair != null) {
                    pair.second to pair.first.ifEmpty { null }
                } else {
                    unquotePorcelainPath(rest) to null
                }
            } else {
                unquotePorcelainPath(rest) to null
            }
            if (path.isEmpty() || path == MARKER_FILE_NAME) return@mapNotNull null
            ChangedFile(path = path, oldPath = oldPath, isUntracked = isUntracked)
        }
    }

    private fun splitPorcelainRename(raw: String): Pair<String, String>? {
        var inQuotes = false
        var escaped = false
        var i = 0
        while (i <= raw.length - 4) {
            val c = raw[i]
            if (escaped) {
                escaped = false
                i++
                continue
            }
            if (inQuotes) {
                if (c == '\\') escaped = true else if (c == '"') inQuotes = false
                i++
                continue
            }
            if (c == '"') {
                inQuotes = true
                i++
                continue
            }
            if (raw.startsWith(" -> ", i)) {
                val oldPath = unquotePorcelainPath(raw.substring(0, i))
                val newPath = unquotePorcelainPath(raw.substring(i + 4))
                return oldPath to newPath
            }
            i++
        }
        return null
    }

    private fun unquotePorcelainPath(raw: String): String {
        if (raw.length < 2 || raw.first() != '"' || raw.last() != '"') return raw
        val inner = raw.substring(1, raw.length - 1)
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c == '\\' && i + 1 < inner.length) {
                when (inner[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    else -> { sb.append(c); i += 1 }
                }
            } else {
                sb.append(c)
                i += 1
            }
        }
        return sb.toString()
    }

    private fun writeMarker(worktreePath: Path, taskId: String, branchName: String) {
        if (Files.isSymbolicLink(worktreePath)) {
            throw IllegalStateException("Refusing to write marker into symlinked worktree: $worktreePath")
        }
        val realWorktree = worktreePath.toRealPath()
        val marker = realWorktree.resolve(MARKER_FILE_NAME)
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(marker)) {
            throw IllegalStateException(
                "Refusing to overwrite pre-existing $MARKER_FILE_NAME in worktree: $marker",
            )
        }
        val payload = buildJsonObject {
            put("taskId", taskId)
            put("branchName", branchName)
            put("createdAtMs", System.currentTimeMillis())
        }
        Files.writeString(
            marker,
            payload.toString(),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        )
    }

    private fun runGit(cwd: Path, args: List<String>): String? {
        val res = runGitResult(cwd, args)
        return if (res.exitCode == 0) res.stdout.trimEnd('\r', '\n').ifEmpty { null } else null
    }

    private fun runGitResult(cwd: Path, args: List<String>): ProcessResult {
        val cmd = listOf(
            "git", "-C", cwd.toString(),
            "-c", "core.fsmonitor=false",
            "-c", "core.hooksPath=/dev/null",
        ) + args
        return execProcess(cmd, cwd, timeoutSeconds = 20)
    }

    private fun refreshVfs() {
        if (!notifyVfs) return
        runCatching { VirtualFileManager.getInstance().asyncRefresh(null) }
    }

    private fun ioExecutor(): ExecutorService {
        if (runCatching { ApplicationManager.getApplication() }.getOrNull() != null) {
            runCatching { AppExecutorUtil.getAppExecutorService() }.getOrNull()?.let { return it }
        }
        return FALLBACK_IO_POOL
    }

    private data class CappedStreamOutput(val text: String, val truncated: Boolean)

    private fun drainStreamAsync(
        stream: InputStream,
        maxBytes: Int = MAX_PROCESS_OUTPUT_BYTES,
    ): CompletableFuture<CappedStreamOutput> {
        val future = CompletableFuture<CappedStreamOutput>()
        val thread = Thread({
            try {
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var truncated = false
                stream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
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
                future.complete(CappedStreamOutput(String(out.toByteArray(), StandardCharsets.UTF_8), truncated))
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }, "hub-worktree-stream")
        thread.isDaemon = true
        thread.start()
        return future
    }

    internal data class ProcessResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val stdoutTruncated: Boolean = false,
        val stderrTruncated: Boolean = false,
    )

    // Drains stdout and stderr concurrently so large stderr output cannot deadlock and timeout always fires
    internal fun execProcess(
        command: List<String>,
        cwd: Path,
        timeoutSeconds: Long,
        maxOutputBytes: Int = MAX_PROCESS_OUTPUT_BYTES,
    ): ProcessResult {
        val pb = ProcessBuilder(command).directory(File(cwd.toString()))
        val env = pb.environment()
        runCatching {
            HubRuntimeUtil.loginEnvironment().forEach { (k, v) -> env[k] = v }
        }
        val proc = pb.start()
        val stdoutFuture = drainStreamAsync(proc.inputStream, maxOutputBytes)
        val stderrFuture = drainStreamAsync(proc.errorStream, maxOutputBytes)

        val finished = try {
            proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            HubRuntimeUtil.terminateProcessTree(proc)
            Thread.currentThread().interrupt()
            throw e
        }

        if (!finished) {
            HubRuntimeUtil.terminateProcessTree(proc)
            val out = getFutureSafely(stdoutFuture, 500, proc)
            val err = getFutureSafely(stderrFuture, 500, proc)
            return ProcessResult(
                exitCode = -1,
                stdout = out.text,
                stderr = if (err.text.isBlank()) "Timed out after ${timeoutSeconds}s" else "${err.text}\nTimed out after ${timeoutSeconds}s",
                stdoutTruncated = out.truncated,
                stderrTruncated = err.truncated,
            )
        }

        val stdout = getFutureSafely(stdoutFuture, 2000, proc)
        val stderr = getFutureSafely(stderrFuture, 2000, proc)
        return ProcessResult(
            exitCode = proc.exitValue(),
            stdout = stdout.text,
            stderr = stderr.text,
            stdoutTruncated = stdout.truncated,
            stderrTruncated = stderr.truncated,
        )
    }

    private fun getFutureSafely(
        future: CompletableFuture<CappedStreamOutput>,
        timeoutMs: Long,
        proc: Process,
    ): CappedStreamOutput {
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            HubRuntimeUtil.terminateProcessTree(proc)
            Thread.currentThread().interrupt()
            throw e
        } catch (_: Exception) {
            CappedStreamOutput("", false)
        }
    }

    private fun isValidTaskId(taskId: String): Boolean {
        return taskId.isNotEmpty() &&
            taskId != "." &&
            taskId != ".." &&
            !taskId.startsWith("-") &&
            !taskId.contains("..") &&
            SAFE_TASK_ID_REGEX.matches(taskId)
    }

    private fun isSafeHubBranch(branchName: String): Boolean {
        if (!branchName.startsWith("hub/")) return false
        return isValidTaskId(branchName.removePrefix("hub/"))
    }

    private fun isSafeRefName(refName: String): Boolean {
        return refName.isNotBlank() &&
            !refName.startsWith("-") &&
            !refName.contains("..") &&
            SAFE_REF_REGEX.matches(refName)
    }

    private object MacClonefile {
        private const val CLONE_NOFOLLOW = 0x0001

        private val clonefileHandle: MethodHandle? by lazy {
            runCatching {
                val linker = Linker.nativeLinker()
                val symbol = linker.defaultLookup().find("clonefile").orElse(null) ?: return@runCatching null
                linker.downcallHandle(
                    symbol,
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                    ),
                )
            }.getOrNull()
        }

        fun tryCloneNoFollow(src: Path, dst: Path): Boolean {
            val handle = clonefileHandle ?: return false
            return runCatching {
                Arena.ofConfined().use { arena ->
                    val srcMem = arena.allocateFrom(src.toString())
                    val dstMem = arena.allocateFrom(dst.toString())
                    (handle.invokeExact(srcMem, dstMem, CLONE_NOFOLLOW) as Int) == 0
                }
            }.getOrDefault(false)
        }
    }

    companion object {
        const val WORKTREES_DIR_NAME = ".hub-worktrees"
        const val MARKER_FILE_NAME = ".hub-worktree.json"
        internal const val MAX_PROCESS_OUTPUT_BYTES = 2 * 1024 * 1024
        internal const val MAX_CHANGED_FILES = 1_000
        private val GITDIR_REGEX = Regex("^gitdir:\\s*(.+)$", RegexOption.MULTILINE)
        private val FULL_COMMIT_SHA_REGEX = Regex("^[0-9a-fA-F]{40}([0-9a-fA-F]{24})?$")
        private val SAFE_TASK_ID_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private val SAFE_REF_REGEX = Regex("^[A-Za-z0-9._/-]+$")
        private val EXCLUDE_LOCK = Any()
        private val FALLBACK_IO_POOL: ExecutorService by lazy {
            Executors.newFixedThreadPool(4) { r ->
                Thread(r, "hub-worktree-io").apply { isDaemon = true }
            }
        }
    }
}
