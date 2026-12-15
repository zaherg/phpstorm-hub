package dev.zaher.hub.git

import dev.zaher.hub.domain.WorktreeBootstrapConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class HubWorktreeManagerTest {
    private val manager = HubWorktreeManager(notifyVfs = false)

    @Test
    fun `creates isolated worktree, clones gitignored vendor and env without mutating main, and cleans up idempotently`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("php-app"))

        // Create gitignored PHP artifacts
        Files.createDirectories(repo.resolve("vendor/bin"))
        Files.writeString(repo.resolve("vendor/autoload.php"), "<?php // autoload\n")
        Files.writeString(repo.resolve(".env"), "APP_ENV=local\n")

        val wt = manager.createWorktree(
            repoRoot = repo,
            taskId = "task-01",
            bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = listOf("vendor", ".env")),
        )

        assertEquals("hub/task-01", wt.branchName)
        assertTrue(wt.baseCommit.isNotBlank() && wt.baseCommit != "HEAD")
        assertTrue(Files.isRegularFile(wt.worktreePath.resolve("vendor/autoload.php")))
        assertTrue(Files.isRegularFile(wt.worktreePath.resolve(".env")))

        // Mutating .env inside the worktree must never mutate main checkout's .env
        Files.writeString(wt.worktreePath.resolve(".env"), "APP_ENV=testing\n")
        assertEquals("APP_ENV=local\n", Files.readString(repo.resolve(".env")))

        // Mutating tracked file shows up in gitSummary
        Files.writeString(wt.worktreePath.resolve("index.php"), "<?php echo 'updated';\n")
        val summary = manager.gitSummary(wt.worktreePath, wt.baseBranch)
        assertTrue("index.php" in summary.changedFiles)
        assertTrue(summary.hasUncommittedChanges)

        // Orphan detection sees the worktree when not in activeTaskIds
        val orphans = manager.findOrphanedWorktrees(repo, activeTaskIds = emptySet())
        assertEquals(listOf("task-01"), orphans.map { it.taskId })
        assertTrue(manager.findOrphanedWorktrees(repo, activeTaskIds = setOf("task-01")).isEmpty())

        // Idempotent cleanup removes worktree and branch cleanly even when called twice
        manager.removeWorktree(repo, wt.worktreePath, wt.branchName)
        manager.removeWorktree(repo, wt.worktreePath, wt.branchName)
        assertFalse(Files.exists(wt.worktreePath))
    }

    @Test
    fun `execProcess drains heavy stderr without deadlocking and enforces timeouts`(@TempDir tmp: Path) {
        val heavyErr = manager.execProcess(
            command = listOf("/bin/sh", "-c", "yes 'stderr-payload-line-0123456789' | head -n 5000 >&2; echo ok"),
            cwd = tmp,
            timeoutSeconds = 10,
        )
        assertEquals(0, heavyErr.exitCode)
        assertEquals("ok\n", heavyErr.stdout)
        assertTrue(heavyErr.stderr.length > 100_000)

        val timedOut = manager.execProcess(
            command = listOf("/bin/sh", "-c", "sleep 30"),
            cwd = tmp,
            timeoutSeconds = 1,
        )
        assertEquals(-1, timedOut.exitCode)
        assertTrue(timedOut.stderr.contains("Timed out"))
    }

    @Test
    fun `non-Git directory and repo with zero commits fail without creating worktrees directory`(@TempDir tmp: Path) {
        val nonGitDir = tmp.resolve("plain-dir")
        Files.createDirectories(nonGitDir)

        assertThrows(IllegalStateException::class.java) {
            manager.createWorktree(
                repoRoot = nonGitDir,
                taskId = "task-nogit",
                bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
            )
        }
        assertFalse(Files.exists(nonGitDir.resolve(HubWorktreeManager.WORKTREES_DIR_NAME), LinkOption.NOFOLLOW_LINKS))

        val unbornRepo = tmp.resolve("unborn-repo")
        Files.createDirectories(unbornRepo)
        runGit(unbornRepo, "init", "-b", "main")

        assertThrows(IllegalStateException::class.java) {
            manager.createWorktree(
                repoRoot = unbornRepo,
                taskId = "task-unborn",
                bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
            )
        }
        assertFalse(Files.exists(unbornRepo.resolve(HubWorktreeManager.WORKTREES_DIR_NAME), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `rolls back worktree and branch when postCreateCommand fails`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("rollback-app"))

        assertThrows(IllegalStateException::class.java) {
            manager.createWorktree(
                repoRoot = repo,
                taskId = "task-rollback",
                bootstrap = WorktreeBootstrapConfig(
                    enabled = true,
                    pathsToClone = emptyList(),
                    customPostCreateCommand = "exit 1",
                ),
            )
        }

        val wtDir = repo.resolve(HubWorktreeManager.WORKTREES_DIR_NAME).resolve("task-rollback")
        assertFalse(Files.exists(wtDir, LinkOption.NOFOLLOW_LINKS))
        val remainingBranches = runGitOutput(repo, "branch", "--list", "hub/task-rollback").trim()
        assertTrue(remainingBranches.isEmpty(), "Expected branch hub/task-rollback to be rolled back, found: $remainingBranches")
    }

    @Test
    fun `gitSummary reports untracked files in new subdirectories and preserves rename oldPath`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("summary-app"))
        val wt = manager.createWorktree(
            repoRoot = repo,
            taskId = "task-summary",
            bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
        )

        // Commit a rename so diff --name-status -M captures oldPath -> path
        runGit(wt.worktreePath, "mv", "index.php", "public_index.php")
        runGit(wt.worktreePath, "commit", "-m", "rename index")

        // Create an untracked file inside a brand-new nested directory (-uall must report the file, not just dir/)
        val nestedDir = wt.worktreePath.resolve("src/Feature/NewSubdir")
        Files.createDirectories(nestedDir)
        Files.writeString(nestedDir.resolve("Handler.php"), "<?php // new\n")

        val summary = manager.gitSummary(wt.worktreePath, wt.baseCommit)
        assertTrue("src/Feature/NewSubdir/Handler.php" in summary.changedFiles)
        assertTrue("public_index.php" in summary.changedFiles)
        assertTrue(summary.hasUncommittedChanges)

        val untrackedEntry = summary.detailedFiles.firstOrNull { it.path == "src/Feature/NewSubdir/Handler.php" }
        assertTrue(untrackedEntry != null && untrackedEntry.isUntracked)

        val renamedEntry = summary.detailedFiles.firstOrNull { it.path == "public_index.php" }
        assertEquals("index.php", renamedEntry?.oldPath)

        manager.removeWorktree(repo, wt.worktreePath, wt.branchName)
    }

    @Test
    fun `removeWorktree and deleteRecursivelyNoFollow never delete symlink targets outside worktree`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("symlink-app"))
        val externalTarget = tmp.resolve("external-precious")
        Files.createDirectories(externalTarget)
        val secretFile = externalTarget.resolve("keep.txt")
        Files.writeString(secretFile, "DO_NOT_DELETE")

        val wt = manager.createWorktree(
            repoRoot = repo,
            taskId = "task-symlink",
            bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
        )

        // Place a symlink inside the worktree pointing to the external directory
        Files.createSymbolicLink(wt.worktreePath.resolve("outside-link"), externalTarget)

        // Also verify deleteRecursivelyNoFollow directly on a standalone temp dir containing a symlink
        val scratchDir = tmp.resolve("scratch-dir")
        Files.createDirectories(scratchDir)
        Files.createSymbolicLink(scratchDir.resolve("link-to-external"), externalTarget)
        manager.deleteRecursivelyNoFollow(scratchDir)
        assertFalse(Files.exists(scratchDir, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isRegularFile(secretFile))
        assertEquals("DO_NOT_DELETE", Files.readString(secretFile))

        // Removing the worktree must remove the symlink without touching the external target
        manager.removeWorktree(repo, wt.worktreePath, wt.branchName)
        assertFalse(Files.exists(wt.worktreePath, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isDirectory(externalTarget))
        assertEquals("DO_NOT_DELETE", Files.readString(secretFile))

        // Calling removeWorktree on a symlinked worktree path must refuse to delete the target
        val symlinkWt = repo.resolve(HubWorktreeManager.WORKTREES_DIR_NAME).resolve("symlink-wt")
        Files.createSymbolicLink(symlinkWt, externalTarget)
        manager.removeWorktree(repo, symlinkWt, "hub/symlink-wt")
        assertTrue(Files.isDirectory(externalTarget))
        assertEquals("DO_NOT_DELETE", Files.readString(secretFile))
    }

    @Test
    fun `findOrphanedWorktrees ignores forged marker contents and derives branch from directory name`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("forged-marker-app"))
        val wt = manager.createWorktree(
            repoRoot = repo,
            taskId = "task-forged",
            bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
        )

        // Forge .hub-worktree.json attempting to trick cleanup into targeting 'main'
        Files.writeString(
            wt.worktreePath.resolve(HubWorktreeManager.MARKER_FILE_NAME),
            """{"taskId":"main","branchName":"main","createdAtMs":1}""",
        )

        val orphans = manager.findOrphanedWorktrees(repo, activeTaskIds = emptySet())
        assertEquals(1, orphans.size)
        assertEquals("task-forged", orphans[0].taskId)
        assertEquals("hub/task-forged", orphans[0].branchName)

        manager.removeWorktree(repo, wt.worktreePath, wt.branchName)
    }

    @Test
    fun `hasUnmergedCommits detects unmerged commits and mergeBranch merges hub branches safely`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("merge-app"))
        val wt = manager.createWorktree(
            repoRoot = repo,
            taskId = "task-merge",
            bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
        )

        // Before any commit on the worktree branch, there are no unmerged commits
        assertFalse(manager.hasUnmergedCommits(repo, wt.branchName))

        // Make a commit inside the worktree
        Files.writeString(wt.worktreePath.resolve("feature.php"), "<?php echo 'merged';\n")
        runGit(wt.worktreePath, "add", "feature.php")
        runGit(wt.worktreePath, "commit", "-m", "add feature")

        assertTrue(manager.hasUnmergedCommits(repo, wt.branchName))

        // Non-hub branch must be rejected
        val (rejectedOk, _) = manager.mergeBranch(repo, "main")
        assertFalse(rejectedOk)

        // Null or short (non-full) pinned commit must fail closed
        val (nullPinOk, _) = manager.mergeBranch(repo, wt.branchName, expectedCommitPrefix = null)
        assertFalse(nullPinOk, "Expected mergeBranch without pinned full commit SHA to fail closed")
        val (shortPinOk, _) = manager.mergeBranch(repo, wt.branchName, expectedCommitPrefix = "deadbee")
        assertFalse(shortPinOk, "Expected mergeBranch with short 7-char SHA to fail closed")

        // Mismatched full pinned commit must be rejected
        val (staleOk, staleMsg) = manager.mergeBranch(repo, wt.branchName, expectedCommitPrefix = "deadbeef".repeat(5))
        assertFalse(staleOk)
        assertTrue(staleMsg.contains("changed since review"))

        // Merge hub branch into main with matching full 40-char pinned commit
        val expectedSha = manager.gitSummary(wt.worktreePath, wt.baseCommit).headCommit
        assertTrue(expectedSha != null && expectedSha.length >= 40, "Expected full commit SHA, got: $expectedSha")
        val (mergedOk, mergeMsg) = manager.mergeBranch(repo, wt.branchName, expectedCommitPrefix = expectedSha)
        assertTrue(mergedOk, "Expected merge to succeed: $mergeMsg")
        assertTrue(Files.isRegularFile(repo.resolve("feature.php")))
        assertFalse(manager.hasUnmergedCommits(repo, wt.branchName))

        manager.removeWorktree(repo, wt.worktreePath, wt.branchName, deleteBranch = true, forceDeleteBranch = false)
        assertFalse(Files.exists(wt.worktreePath, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `createWorktree refuses tracked symlink marker and leaves external target untouched`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("symlink-marker-app"))
        val outsideTarget = tmp.resolve("outside-host-file.txt")
        Files.writeString(outsideTarget, "ORIGINAL_CONTENT")

        Files.createSymbolicLink(repo.resolve(HubWorktreeManager.MARKER_FILE_NAME), outsideTarget)
        runGit(repo, "add", HubWorktreeManager.MARKER_FILE_NAME)
        runGit(repo, "commit", "-m", "commit symlink marker")

        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
            manager.createWorktree(
                repoRoot = repo,
                taskId = "task-evil-marker",
                bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
            )
        }
        assertTrue(ex.message.orEmpty().contains(HubWorktreeManager.MARKER_FILE_NAME))
        assertEquals("ORIGINAL_CONTENT", Files.readString(outsideTarget))
        assertFalse(
            Files.exists(
                repo.resolve(HubWorktreeManager.WORKTREES_DIR_NAME).resolve("task-evil-marker"),
                LinkOption.NOFOLLOW_LINKS,
            ),
        )
    }

    @Test
    fun `gitSummary does not split untracked filename containing arrow and dotdot`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("arrow-app"))
        val wt = manager.createWorktree(
            repoRoot = repo,
            taskId = "task-arrow",
            bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
        )

        val trickyDir = wt.worktreePath.resolve("foo -> ..")
        Files.createDirectories(trickyDir)
        Files.writeString(trickyDir.resolve("escape"), "payload\n")

        val summary = manager.gitSummary(wt.worktreePath, wt.baseCommit)
        assertTrue("foo -> ../escape" in summary.changedFiles, "Actual changedFiles: ${summary.changedFiles}")
        assertFalse("../escape" in summary.changedFiles, "Must not split untracked path on ' -> ': ${summary.changedFiles}")
        val entry = summary.detailedFiles.firstOrNull { it.path == "foo -> ../escape" }
        assertTrue(entry != null && entry.oldPath == null && entry.isUntracked)

        manager.removeWorktree(repo, wt.worktreePath, wt.branchName)
    }

    @Test
    fun `bootstrap preserves internal vendor bin symlinks while stripping escaping, absolute, chained, and dangling symlinks`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("composer-symlink-app"))
        val outsideDir = Files.createDirectories(tmp.resolve("outside-secret-dir"))
        val outsideSecret = outsideDir.resolve("secret.txt")
        Files.writeString(outsideSecret, "DO_NOT_TOUCH")

        // Create realistic Composer vendor layout with internal vendor/bin/phpunit symlink
        val phpunitTarget = repo.resolve("vendor/phpunit/phpunit/phpunit")
        Files.createDirectories(phpunitTarget.parent)
        Files.writeString(phpunitTarget, "#!/usr/bin/env php\n<?php echo 'phpunit';\n")
        val vendorBin = Files.createDirectories(repo.resolve("vendor/bin"))
        Files.createSymbolicLink(vendorBin.resolve("phpunit"), Path.of("../phpunit/phpunit/phpunit"))

        // Add unsafe symlinks inside vendor/
        Files.createSymbolicLink(vendorBin.resolve("rel-escape"), Path.of("../../../outside-secret-dir/secret.txt"))
        Files.createSymbolicLink(vendorBin.resolve("abs-escape"), outsideSecret)
        Files.createSymbolicLink(vendorBin.resolve("main-repo-escape"), phpunitTarget.toRealPath())
        Files.createSymbolicLink(repo.resolve("vendor/evil-dir"), outsideDir)
        Files.createSymbolicLink(vendorBin.resolve("chain-escape"), Path.of("../evil-dir/secret.txt"))
        Files.createSymbolicLink(vendorBin.resolve("dangling"), Path.of("../missing/target"))

        val wt = manager.createWorktree(
            repoRoot = repo,
            taskId = "task-vendor-links",
            bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = listOf("vendor")),
        )

        val clonedVendor = wt.worktreePath.resolve("vendor").toRealPath()
        val clonedPhpunitLink = wt.worktreePath.resolve("vendor/bin/phpunit")
        assertTrue(Files.isSymbolicLink(clonedPhpunitLink), "Expected internal vendor/bin/phpunit symlink to be preserved")
        val resolvedPhpunit = clonedPhpunitLink.toRealPath()
        assertTrue(resolvedPhpunit.startsWith(clonedVendor), "Expected vendor/bin/phpunit to resolve inside cloned vendor, got: $resolvedPhpunit")

        // Mutating the cloned vendor target must never mutate main checkout's vendor file
        Files.writeString(resolvedPhpunit, "#!/usr/bin/env php\n<?php echo 'mutated';\n")
        assertTrue(Files.readString(phpunitTarget).contains("phpunit"))

        // Unsafe symlinks must all be stripped without harming external files
        for (unsafe in listOf(
            "vendor/bin/rel-escape",
            "vendor/bin/abs-escape",
            "vendor/bin/main-repo-escape",
            "vendor/evil-dir",
            "vendor/bin/chain-escape",
            "vendor/bin/dangling",
        )) {
            assertFalse(
                Files.exists(wt.worktreePath.resolve(unsafe), LinkOption.NOFOLLOW_LINKS),
                "Expected unsafe symlink '$unsafe' to be stripped",
            )
        }
        assertEquals("DO_NOT_TOUCH", Files.readString(outsideSecret))

        // Verify fallback directory copier applies the same internal-preserve / external-strip rules
        val fallbackDst = tmp.resolve("fallback-vendor")
        manager.copyDirectoryFallback(repo.resolve("vendor"), fallbackDst)
        val fallbackVendor = fallbackDst.toRealPath()
        val fallbackPhpunit = fallbackDst.resolve("bin/phpunit")
        assertTrue(Files.isSymbolicLink(fallbackPhpunit), "Expected fallback copy to preserve internal vendor/bin/phpunit symlink")
        assertTrue(fallbackPhpunit.toRealPath().startsWith(fallbackVendor))
        for (unsafe in listOf(
            "bin/rel-escape",
            "bin/abs-escape",
            "bin/main-repo-escape",
            "evil-dir",
            "bin/chain-escape",
            "bin/dangling",
        )) {
            assertFalse(
                Files.exists(fallbackDst.resolve(unsafe), LinkOption.NOFOLLOW_LINKS),
                "Expected fallback copy to omit unsafe symlink '$unsafe'",
            )
        }

        manager.removeWorktree(repo, wt.worktreePath, wt.branchName)
    }

    @Test
    fun `execProcess caps oversized stdout and stderr streams without deadlocking`(@TempDir tmp: Path) {
        val capBytes = HubWorktreeManager.MAX_PROCESS_OUTPUT_BYTES
        val res = manager.execProcess(
            command = listOf(
                "/bin/sh",
                "-c",
                "dd if=/dev/zero bs=65536 count=48 2>/dev/null | tr '\\0' 'A'; " +
                    "dd if=/dev/zero bs=65536 count=48 2>/dev/null | tr '\\0' 'B' >&2",
            ),
            cwd = tmp,
            timeoutSeconds = 15,
        )
        assertEquals(0, res.exitCode)
        assertTrue(res.stdoutTruncated, "Expected stdoutTruncated to be true")
        assertTrue(res.stderrTruncated, "Expected stderrTruncated to be true")
        assertTrue(res.stdout.length <= capBytes, "Expected stdout to be capped at $capBytes chars, got ${res.stdout.length}")
        assertTrue(res.stderr.length <= capBytes, "Expected stderr to be capped at $capBytes chars, got ${res.stderr.length}")
        assertTrue(res.stdout.length >= capBytes - 64, "Expected stdout prefix to be retained up to cap, got ${res.stdout.length}")
        assertTrue(res.stderr.length >= capBytes - 64, "Expected stderr prefix to be retained up to cap, got ${res.stderr.length}")
    }

    private fun initGitRepo(repo: Path): Path {
        Files.createDirectories(repo)
        runGit(repo, "init", "-b", "main")
        runGit(repo, "config", "user.email", "test@example.com")
        runGit(repo, "config", "user.name", "Test")
        Files.writeString(repo.resolve(".gitignore"), "vendor/\n.env\n")
        Files.writeString(repo.resolve("index.php"), "<?php echo 'hello';\n")
        runGit(repo, "add", ".gitignore", "index.php")
        runGit(repo, "commit", "-m", "init")
        return repo
    }

    @Test
    fun `caps gitSummary changed files at MAX_CHANGED_FILES while keeping tracked edits ahead of untracked noise`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("many-untracked-repo"))
        Files.writeString(repo.resolve("index.php"), "<?php echo 'tracked edit';\n")
        val noiseDir = repo.resolve("unignored-cache")
        Files.createDirectories(noiseDir)
        repeat(HubWorktreeManager.MAX_CHANGED_FILES + 75) { i ->
            Files.writeString(noiseDir.resolve("f-$i.txt"), "noise")
        }

        val wm = HubWorktreeManager(notifyVfs = false)
        val summary = wm.gitSummary(repo, "HEAD")

        assertTrue(summary.hasUncommittedChanges)
        assertEquals(HubWorktreeManager.MAX_CHANGED_FILES, summary.changedFiles.size)
        assertEquals(HubWorktreeManager.MAX_CHANGED_FILES, summary.detailedFiles.size)
        assertTrue("index.php" in summary.changedFiles, "Expected tracked edit index.php to be prioritized over untracked noise")
    }

    @Test
    fun `createWorktree skips repo post-checkout hook while mergeBranch keeps repo post-merge hook`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("hooks-repo"))
        val hooksDir = repo.resolve(".git/hooks")
        Files.createDirectories(hooksDir)

        val checkoutMarker = tmp.resolve("post-checkout-ran")
        val postCheckout = hooksDir.resolve("post-checkout")
        Files.writeString(
            postCheckout,
            """
            #!/bin/sh
            touch "$checkoutMarker"
            exit 1
            """.trimIndent() + "\n",
        )
        postCheckout.toFile().setExecutable(true)

        val mergeMarker = tmp.resolve("post-merge-ran")
        val postMerge = hooksDir.resolve("post-merge")
        Files.writeString(
            postMerge,
            """
            #!/bin/sh
            touch "$mergeMarker"
            """.trimIndent() + "\n",
        )
        postMerge.toFile().setExecutable(true)

        val wt = manager.createWorktree(
            repoRoot = repo,
            taskId = "task-hooks",
            bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = emptyList()),
        )
        assertFalse(Files.exists(checkoutMarker), "createWorktree must not execute repo post-checkout hook")

        Files.writeString(wt.worktreePath.resolve("feature.php"), "<?php // feature\n")
        runGit(wt.worktreePath, "add", "feature.php")
        runGit(wt.worktreePath, "commit", "-m", "add feature")
        val tipSha = manager.gitSummary(wt.worktreePath, wt.baseCommit).headCommit

        val (merged, msg) = manager.mergeBranch(repo, wt.branchName, expectedCommitPrefix = tipSha)
        assertTrue(merged, "Expected mergeBranch to succeed, got: $msg")
        assertTrue(Files.exists(mergeMarker), "mergeBranch should keep running repo post-merge hook")
    }

    @Test
    fun `gitSummary throws when git status fails instead of reporting a clean worktree`(@TempDir tmp: Path) {
        val brokenDir = tmp.resolve("broken-git")
        Files.createDirectories(brokenDir)
        Files.writeString(brokenDir.resolve(".git"), "gitdir: /nonexistent/corrupt/gitdir\n")

        assertThrows(IllegalStateException::class.java) {
            manager.gitSummary(brokenDir, "HEAD")
        }
    }

    private fun runGit(cwd: Path, vararg args: String) {
        runGitOutput(cwd, *args)
    }

    private fun runGitOutput(cwd: Path, vararg args: String): String {
        val proc = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        check(proc.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
        return out
    }
}
