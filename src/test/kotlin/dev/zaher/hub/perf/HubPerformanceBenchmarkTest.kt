package dev.zaher.hub.perf

import dev.zaher.hub.discovery.AcpDiscoveryService
import dev.zaher.hub.domain.ChangedFile
import dev.zaher.hub.domain.WorktreeBootstrapConfig
import dev.zaher.hub.git.HubWorktreeManager
import dev.zaher.hub.ui.HubDiffOpener
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import javax.swing.JTextArea

class HubPerformanceBenchmarkTest {

    @Test
    fun `benchmark discovery, worktree bootstrap, gitSummary, and log streaming`(@TempDir tmp: Path) {
        // 1. Discovery benchmark (7 runs of 100 calls each after warmup)
        val jbConfig = tmp.resolve("AppSupport/JetBrains")
        val configDir = jbConfig.resolve("PhpStorm2026.3")
        val systemDir = tmp.resolve("Caches/JetBrains/PhpStorm2026.3")
        val homeDir = tmp.resolve("home")
        Files.createDirectories(configDir.resolve("options"))
        Files.createDirectories(jbConfig.resolve("acp-agents"))
        Files.createDirectories(jbConfig.resolve("Air"))
        Files.createDirectories(homeDir)

        val agyDir = systemDir.resolve("acp-agents/antigravity-acp/1.5.2")
        Files.createDirectories(agyDir)
        Files.writeString(agyDir.resolve(".installed"), "")
        makeExecutable(agyDir.resolve("agy_acp_server.par"))

        val piDir = systemDir.resolve("acp-agents/pi-acp/0.0.35")
        Files.createDirectories(piDir.resolve("node_modules/.bin"))
        Files.writeString(piDir.resolve(".installed"), "")
        makeExecutable(piDir.resolve("node_modules/.bin/pi-acp"))
        makeExecutable(systemDir.resolve("acp-agents/.runtimes/node/24.22.1/bin/node"))

        Files.writeString(
            jbConfig.resolve("acp-agents/installed.json"),
            """
            {
              "agents": {
                "acp.registry.antigravity-acp": {
                  "agent": { "id": "antigravity-acp", "name": "Google Antigravity", "version": "1.5.2",
                    "distribution": { "binary": { "darwin-aarch64": { "cmd": "./agy_acp_server.par", "args": [], "env": {} } } } }
                },
                "acp.registry.pi-acp": {
                  "agent": { "id": "pi-acp", "name": "pi ACP", "version": "0.0.35",
                    "distribution": { "npx": { "package": "pi-acp@0.0.35", "args": [], "env": {} } } }
                }
              },
              "disabledAgents": ["acp.registry.codex-acp", "acp.registry.claude-acp"]
            }
            """.trimIndent(),
        )
        Files.writeString(jbConfig.resolve("Air/acp.json"), """{"agent_servers":{"":{"command":"","args":[],"env":{}}}}""")
        Files.writeString(
            configDir.resolve("options/acpAgents.xml"),
            """
            <application><component name="AcpAgentSettings">
              <option name="agent_auth"><map>
                <entry key="acp.registry.antigravity-acp" value="MANAGED_EXTERNALLY" />
                <entry key="acp.registry.pi-acp" value="MANAGED_EXTERNALLY" />
              </map></option>
              <option name="agent_config_options"><map>
                <entry key="acp.registry.antigravity-acp"><value><AgentConfigOptionsState><option name="values"><map>
                  <entry key="model" value="gemini-4-neon" /><entry key="mode" value="yolo" />
                </map></option></AgentConfigOptionsState></value></entry>
                <entry key="acp.registry.pi-acp"><value><AgentConfigOptionsState><option name="values"><map>
                  <entry key="model" value="openai-codex/gpt-6.1-terra" />
                </map></option></AgentConfigOptionsState></value></entry>
              </map></option>
            </component></application>
            """.trimIndent(),
        )

        val discovery = AcpDiscoveryService()
        // Warmup
        repeat(10) {
            assertEquals(2, discovery.discoverFromPaths(configDir, systemDir, homeDir, platformKey = "darwin-aarch64").size)
        }
        val discoveryRunsMs = (1..7).map {
            val t0 = System.nanoTime()
            var count = 0
            repeat(100) {
                count += discovery.discoverFromPaths(configDir, systemDir, homeDir, platformKey = "darwin-aarch64").size
            }
            val elapsed = (System.nanoTime() - t0) / 1_000_000.0
            assertEquals(200, count)
            elapsed
        }.sorted()

        // 2. Worktree create + gitSummary benchmark (5 runs on realistic PHP repo with 200 vendor files + .env + .env.testing)
        val repo = tmp.resolve("php-bench-repo")
        Files.createDirectories(repo)
        runGit(repo, "init", "-b", "main")
        runGit(repo, "config", "user.email", "bench@example.com")
        runGit(repo, "config", "user.name", "Bench")
        Files.writeString(repo.resolve(".gitignore"), "vendor/\n.env\n.env.testing\n")
        Files.writeString(repo.resolve("App.php"), "<?php // base\n")
        runGit(repo, "add", ".gitignore", "App.php")
        runGit(repo, "commit", "-m", "init")

        val vendorDir = repo.resolve("vendor/pkg")
        val vendorBinDir = repo.resolve("vendor/bin")
        Files.createDirectories(vendorDir)
        Files.createDirectories(vendorBinDir)
        repeat(200) { idx ->
            Files.writeString(vendorDir.resolve("File$idx.php"), "<?php class File$idx {}\n")
        }
        Files.createSymbolicLink(vendorBinDir.resolve("phpunit"), Path.of("../pkg/File0.php"))
        Files.writeString(repo.resolve(".env"), "APP_ENV=local\n")
        Files.writeString(repo.resolve(".env.testing"), "APP_ENV=testing\n")

        val wm = HubWorktreeManager(notifyVfs = false)
        val bootstrap = WorktreeBootstrapConfig(enabled = true, pathsToClone = listOf("vendor", ".env", ".env.testing"))
        val wtCreateRunsMs = mutableListOf<Double>()
        val gitSummaryRunsMs = mutableListOf<Double>()

        repeat(5) { idx ->
            val t0 = System.nanoTime()
            val wt = wm.createWorktree(repo, "bench-$idx", bootstrap)
            val tCreate = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue(Files.isRegularFile(wt.worktreePath.resolve("vendor/pkg/File199.php")))
            assertTrue(Files.isSymbolicLink(wt.worktreePath.resolve("vendor/bin/phpunit")))
            assertTrue(Files.isRegularFile(wt.worktreePath.resolve(".env.testing")))
            wtCreateRunsMs.add(tCreate)

            Files.writeString(wt.worktreePath.resolve("App.php"), "<?php // edit $idx\n")
            val t1 = System.nanoTime()
            val summary = wm.gitSummary(wt.worktreePath, wt.baseBranch)
            val tSum = (System.nanoTime() - t1) / 1_000_000.0
            assertTrue("App.php" in summary.changedFiles)
            gitSummaryRunsMs.add(tSum)

            wm.removeWorktree(repo, wt.worktreePath, wt.branchName)
        }
        wtCreateRunsMs.sort()
        gitSummaryRunsMs.sort()

        // 3. Log streaming benchmark: wrapped JTextArea over ~246KB (3,000 chunks) with head-trimming matching HubExecutorsPanel
        val chunk = "Executor output line with file path src/Service/AuthController.php and status ok.\n"
        val fullReplaceRunsMs = mutableListOf<Double>()
        val incrementalRunsMs = mutableListOf<Double>()

        repeat(5) {
            val sbA = StringBuilder()
            val areaA = JTextArea().apply {
                lineWrap = true
                wrapStyleWord = true
                setSize(600, 400)
            }
            val tA = System.nanoTime()
            repeat(3_000) {
                sbA.append(chunk)
                if (sbA.length > 200_000) sbA.delete(0, sbA.length - 120_000)
                if (it % 25 == 0) {
                    areaA.text = sbA.toString()
                    areaA.caretPosition = areaA.document.length
                }
            }
            areaA.text = sbA.toString()
            fullReplaceRunsMs.add((System.nanoTime() - tA) / 1_000_000.0)

            val areaB = JTextArea().apply {
                lineWrap = true
                wrapStyleWord = true
                setSize(600, 400)
            }
            val pending = StringBuilder()
            val tB = System.nanoTime()
            repeat(3_000) {
                pending.append(chunk)
                if (it % 25 == 0) {
                    areaB.append(pending.toString())
                    pending.setLength(0)
                    val doc = areaB.document
                    if (doc.length > 200_000) doc.remove(0, doc.length - 120_000)
                }
            }
            if (pending.isNotEmpty()) {
                areaB.append(pending.toString())
                val doc = areaB.document
                if (doc.length > 200_000) doc.remove(0, doc.length - 120_000)
            }
            incrementalRunsMs.add((System.nanoTime() - tB) / 1_000_000.0)

            assertTrue(areaB.document.length in 120_000..200_000)
            assertTrue(areaA.document.length in 120_000..200_000)
        }
        fullReplaceRunsMs.sort()
        incrementalRunsMs.sort()

        // 4. Batched diff benchmark: 50 modified tracked files via single git cat-file --batch
        val diffRepo = tmp.resolve("diff-50-bench")
        Files.createDirectories(diffRepo)
        runGit(diffRepo, "init", "-b", "main")
        runGit(diffRepo, "config", "user.email", "bench@example.com")
        runGit(diffRepo, "config", "user.name", "Bench")
        val diffFiles = (0 until 50).map { i ->
            val rel = "src/Class$i.php"
            val p = diffRepo.resolve(rel)
            Files.createDirectories(p.parent)
            Files.writeString(p, "<?php\nclass Class$i { public function v(): int { return $i; } }\n")
            ChangedFile(rel)
        }
        runGit(diffRepo, "add", ".")
        runGit(diffRepo, "commit", "-m", "base 50 files")
        for ((i, f) in diffFiles.withIndex()) {
            Files.writeString(diffRepo.resolve(f.path), "<?php\nclass Class$i { public function v(): int { return ${i + 1}; } }\n")
        }
        val diffRunsMs = (1..5).map {
            val t0 = System.nanoTime()
            val pairs = HubDiffOpener.loadDiffFilePairs(diffRepo, "HEAD", diffFiles)
            val elapsed = (System.nanoTime() - t0) / 1_000_000.0
            assertEquals(50, pairs.size)
            elapsed
        }.sorted()

        println("BENCH_DISCOVERY_100x_MS: median=%.2f range=[%.2f, %.2f]".format(discoveryRunsMs[3], discoveryRunsMs.first(), discoveryRunsMs.last()))
        println("BENCH_WORKTREE_CREATE_MS: median=%.2f range=[%.2f, %.2f]".format(wtCreateRunsMs[2], wtCreateRunsMs.first(), wtCreateRunsMs.last()))
        println("BENCH_GIT_SUMMARY_MS: median=%.2f range=[%.2f, %.2f]".format(gitSummaryRunsMs[2], gitSummaryRunsMs.first(), gitSummaryRunsMs.last()))
        println("BENCH_LOG_WRAPPED_REPLACE_MS: median=%.2f range=[%.2f, %.2f]".format(fullReplaceRunsMs[2], fullReplaceRunsMs.first(), fullReplaceRunsMs.last()))
        println("BENCH_LOG_WRAPPED_INCREMENTAL_MS: median=%.2f range=[%.2f, %.2f]".format(incrementalRunsMs[2], incrementalRunsMs.first(), incrementalRunsMs.last()))
        println("BENCH_DIFF_50_FILES_MS: median=%.2f range=[%.2f, %.2f]".format(diffRunsMs[2], diffRunsMs.first(), diffRunsMs.last()))
    }

    private fun makeExecutable(path: Path): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }

    private fun runGit(cwd: Path, vararg args: String) {
        val proc = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        check(proc.waitFor() == 0) { "git failed: $out" }
    }
}
