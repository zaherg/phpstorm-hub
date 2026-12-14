package dev.zaher.hub.ui

import dev.zaher.hub.domain.ChangedFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class HubDiffOpenerTest {
    @Test
    fun `loads before text from oldPath and after text from new path on rename`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("rename-repo"))
        Files.writeString(repo.resolve("old.php"), "<?php echo 'before';\n")
        runGit(repo, "add", "old.php")
        runGit(repo, "commit", "-m", "add old.php")

        runGit(repo, "mv", "old.php", "renamed.php")
        Files.writeString(repo.resolve("renamed.php"), "<?php echo 'after';\n")
        runGit(repo, "add", "renamed.php")
        runGit(repo, "commit", "-m", "rename old.php to renamed.php")

        val pair = HubDiffOpener.loadDiffFilePair(
            worktreePath = repo,
            baseRef = "HEAD~1",
            file = ChangedFile(path = "renamed.php", oldPath = "old.php"),
        )

        assertEquals("renamed.php", pair.relPath)
        assertEquals("old.php", pair.oldPath)
        assertEquals("<?php echo 'before';\n", pair.beforeText)
        assertEquals("<?php echo 'after';\n", pair.afterText)
    }

    @Test
    fun `rejects traversal, absolute, root, and escaping symlink paths`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("contain-repo"))
        val secretFile = tmp.resolve("outside-secret.txt")
        Files.writeString(secretFile, "TOP_SECRET_VALUE")

        val outsideDir = tmp.resolve("outside-dir")
        Files.createDirectories(outsideDir)
        Files.writeString(outsideDir.resolve("nested.txt"), "NESTED_SECRET")

        Files.createSymbolicLink(repo.resolve("escape-file.txt"), secretFile)
        Files.createSymbolicLink(repo.resolve("escape-dir"), outsideDir)

        val traversal = HubDiffOpener.loadDiffFilePair(repo, "HEAD", ChangedFile("../outside-secret.txt"))
        assertEquals("", traversal.beforeText)
        assertEquals("", traversal.afterText)

        val absolute = HubDiffOpener.loadDiffFilePair(repo, "HEAD", ChangedFile(secretFile.toAbsolutePath().toString()))
        assertEquals("", absolute.beforeText)
        assertEquals("", absolute.afterText)

        val rootPath = HubDiffOpener.loadDiffFilePair(repo, "HEAD", ChangedFile("/"))
        assertEquals("", rootPath.beforeText)
        assertEquals("", rootPath.afterText)
        assertTrue(HubDiffOpener.safeFileName("/").isNotBlank())

        val symlinkFile = HubDiffOpener.loadDiffFilePair(repo, "HEAD", ChangedFile("escape-file.txt"))
        assertEquals("", symlinkFile.afterText)
        assertFalse(symlinkFile.beforeText.contains("TOP_SECRET_VALUE"))

        val symlinkDir = HubDiffOpener.loadDiffFilePair(repo, "HEAD", ChangedFile("escape-dir/nested.txt"))
        assertEquals("", symlinkDir.afterText)
        assertFalse(symlinkDir.beforeText.contains("NESTED_SECRET"))
    }

    @Test
    fun `returns placeholder for binary files containing null bytes`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("binary-repo"))
        val beforeBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x01, 0x02)
        val afterBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x03, 0x04, 0x05)

        val binFile = repo.resolve("logo.bin")
        Files.write(binFile, beforeBytes)
        runGit(repo, "add", "logo.bin")
        runGit(repo, "commit", "-m", "add binary")

        Files.write(binFile, afterBytes)

        val pair = HubDiffOpener.loadDiffFilePair(repo, "HEAD", ChangedFile("logo.bin"))
        assertTrue(pair.beforeText.startsWith("[Binary file,"), "Actual beforeText: ${pair.beforeText}")
        assertTrue(pair.afterText.startsWith("[Binary file,"), "Actual afterText: ${pair.afterText}")
    }

    @Test
    fun `caps local diff reads at 5 MB with a clear placeholder`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("large-repo"))
        val oversizedBytes = ByteArray(HubDiffOpener.MAX_DIFF_BYTES + 1024) { 'A'.code.toByte() }
        Files.write(repo.resolve("huge.txt"), oversizedBytes)

        val pair = HubDiffOpener.loadDiffFilePair(repo, "HEAD", ChangedFile("huge.txt", isUntracked = true))
        assertEquals("", pair.beforeText)
        assertTrue(pair.afterText.contains("too large", ignoreCase = true), "Actual afterText: ${pair.afterText}")
        assertTrue(pair.afterText.length < 256)
    }

    @Test
    fun `loads 10 concurrent files without thread-pool starvation deadlock`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("concurrent-repo"))
        val count = 10
        for (i in 0 until count) {
            Files.writeString(repo.resolve("file-$i.php"), "<?php // before $i\n")
        }
        runGit(repo, "add", ".")
        runGit(repo, "commit", "-m", "add 10 files")

        for (i in 0 until count) {
            Files.writeString(repo.resolve("file-$i.php"), "<?php // after $i\n")
        }

        val files = (0 until count).map { ChangedFile("file-$it.php") }
        val pairs = assertTimeoutPreemptively(
            Duration.ofSeconds(15),
            org.junit.jupiter.api.function.ThrowingSupplier {
                HubDiffOpener.loadDiffFilePairs(repo, "HEAD", files)
            },
        )

        assertEquals(count, pairs.size)
        for (i in 0 until count) {
            assertEquals("file-$i.php", pairs[i].relPath)
            assertEquals("<?php // before $i\n", pairs[i].beforeText)
            assertEquals("<?php // after $i\n", pairs[i].afterText)
        }
    }

    @Test
    fun `batched loadDiffFilePairs handles 50 tracked files, renames, deletes, untracked, binary, oversized, and traversal safely`(@TempDir tmp: Path) {
        val repo = initGitRepo(tmp.resolve("batch-50-repo"))
        val count = 50
        for (i in 0 until count) {
            Files.writeString(repo.resolve("mod-$i.php"), "<?php // base $i\n")
        }
        Files.writeString(repo.resolve("before-rename.php"), "<?php // rename before\n")
        Files.writeString(repo.resolve("deleted.php"), "<?php // will be deleted\n")
        Files.write(repo.resolve("asset.bin"), byteArrayOf(0x01, 0x00, 0x02, 0x03))
        Files.write(repo.resolve("big-base.txt"), ByteArray(HubDiffOpener.MAX_DIFF_BYTES + 256) { 'B'.code.toByte() })
        runGit(repo, "add", ".")
        runGit(repo, "commit", "-m", "base commit")

        for (i in 0 until count) {
            Files.writeString(repo.resolve("mod-$i.php"), "<?php // updated $i\n")
        }
        runGit(repo, "mv", "before-rename.php", "after-rename.php")
        Files.writeString(repo.resolve("after-rename.php"), "<?php // rename after\n")
        Files.delete(repo.resolve("deleted.php"))
        Files.write(repo.resolve("asset.bin"), byteArrayOf(0x01, 0x00, 0x09))
        Files.writeString(repo.resolve("big-base.txt"), "small now\n")
        Files.writeString(repo.resolve("brand-new.php"), "<?php // untracked\n")

        val files = buildList {
            for (i in 0 until count) add(ChangedFile("mod-$i.php"))
            add(ChangedFile(path = "after-rename.php", oldPath = "before-rename.php"))
            add(ChangedFile("deleted.php"))
            add(ChangedFile("asset.bin"))
            add(ChangedFile("big-base.txt"))
            add(ChangedFile("brand-new.php", isUntracked = true))
            add(ChangedFile("../escape.txt"))
        }

        val pairs = HubDiffOpener.loadDiffFilePairs(repo, "HEAD", files)
        assertEquals(files.size, pairs.size)
        for (i in 0 until count) {
            assertEquals("<?php // base $i\n", pairs[i].beforeText)
            assertEquals("<?php // updated $i\n", pairs[i].afterText)
        }

        val renamed = pairs[count]
        assertEquals("<?php // rename before\n", renamed.beforeText)
        assertEquals("<?php // rename after\n", renamed.afterText)

        val deleted = pairs[count + 1]
        assertEquals("<?php // will be deleted\n", deleted.beforeText)
        assertEquals("", deleted.afterText)

        val binary = pairs[count + 2]
        assertTrue(binary.beforeText.startsWith("[Binary file,"), "Actual beforeText: ${binary.beforeText}")
        assertTrue(binary.afterText.startsWith("[Binary file,"), "Actual afterText: ${binary.afterText}")

        val oversized = pairs[count + 3]
        assertTrue(oversized.beforeText.contains("too large", ignoreCase = true), "Actual beforeText: ${oversized.beforeText}")
        assertEquals("small now\n", oversized.afterText)

        val untracked = pairs[count + 4]
        assertEquals("", untracked.beforeText)
        assertEquals("<?php // untracked\n", untracked.afterText)

        val traversal = pairs[count + 5]
        assertEquals("", traversal.beforeText)
        assertEquals("", traversal.afterText)
    }

    private fun initGitRepo(repo: Path): Path {
        Files.createDirectories(repo)
        runGit(repo, "init", "-b", "main")
        runGit(repo, "config", "user.email", "test@example.com")
        runGit(repo, "config", "user.name", "Test")
        Files.writeString(repo.resolve("README.md"), "# Test\n")
        runGit(repo, "add", "README.md")
        runGit(repo, "commit", "-m", "init")
        return repo
    }

    private fun runGit(cwd: Path, vararg args: String) {
        val proc = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        check(proc.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
    }
}
