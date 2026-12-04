package dev.zaher.hub.acp

import dev.zaher.hub.domain.ApprovalPolicy
import dev.zaher.hub.domain.PendingPermission
import dev.zaher.hub.domain.PermissionOption
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class AcpExecutorRunnerTest {
    private val runner = AcpExecutorRunner()

    private val standardOptions = listOf(
        PermissionOption(optionId = "allow-once-id", name = "Allow once", kind = "allow_once"),
        PermissionOption(optionId = "allow-always-id", name = "Allow always", kind = "allow_always"),
        PermissionOption(optionId = "reject-id", name = "Reject", kind = "reject_once"),
    )

    @Test
    fun `auto approves inside-worktree edit including non-existent new files with allow_once`(@TempDir tmp: Path) {
        val worktree = Files.createDirectories(tmp.resolve("worktree"))
        val existing = worktree.resolve("src/App.php")
        Files.createDirectories(existing.parent)
        Files.writeString(existing, "<?php\n")

        var prompted = false
        val existingPrompt = makePrompt(
            kind = "edit",
            rawParams = buildJsonObject {
                put("toolCall", buildJsonObject {
                    put("locations", buildJsonArray {
                        add(buildJsonObject { put("path", "src/App.php") })
                    })
                })
            },
        )
        val decision1 = runner.resolvePermission(
            taskId = "task-1",
            prompt = existingPrompt,
            policy = ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
            worktreePath = worktree,
            isIsolatedWorktree = true,
        ) {
            prompted = true
            "user-choice"
        }
        assertEquals("allow-once-id", decision1)
        assertTrue(!prompted)

        val newFilePrompt = makePrompt(
            kind = "write",
            rawParams = buildJsonObject {
                put("toolCall", buildJsonObject {
                    put("rawInput", buildJsonObject {
                        put("filePath", "src/NewSubdir/NewFile.php")
                    })
                })
            },
        )
        val decision2 = runner.resolvePermission(
            taskId = "task-1",
            prompt = newFilePrompt,
            policy = ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
            worktreePath = worktree,
            isIsolatedWorktree = true,
        ) {
            prompted = true
            "user-choice"
        }
        assertEquals("allow-once-id", decision2)
        assertTrue(!prompted)
    }

    @Test
    fun `prompts user for outside-worktree paths including tilde, dotdot, and symlinks`(@TempDir tmp: Path) {
        val worktree = Files.createDirectories(tmp.resolve("worktree"))
        val outsideFile = Files.writeString(tmp.resolve("secret.txt"), "top-secret")
        Files.createSymbolicLink(worktree.resolve("escape-link.txt"), outsideFile)

        val outsideCases = listOf(
            "~/.ssh/authorized_keys",
            "../secret.txt",
            outsideFile.toAbsolutePath().toString(),
            "escape-link.txt",
        )

        for (badPath in outsideCases) {
            var prompted: PendingPermission? = null
            val prompt = makePrompt(
                kind = "edit",
                rawParams = buildJsonObject {
                    put("toolCall", buildJsonObject {
                        put("rawInput", buildJsonObject {
                            put("path", badPath)
                        })
                    })
                },
            )
            val decision = runner.resolvePermission(
                taskId = "task-1",
                prompt = prompt,
                policy = ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                worktreePath = worktree,
                isIsolatedWorktree = true,
            ) {
                prompted = it
                "manual-review"
            }
            assertEquals("manual-review", decision, "Expected user prompt for outside path: $badPath")
            assertTrue(prompted != null, "Expected onPermissionRequired callback for: $badPath")
        }
    }

    @Test
    fun `fails closed and prompts user when target path is missing for file mutation kinds`(@TempDir tmp: Path) {
        val worktree = Files.createDirectories(tmp.resolve("worktree"))
        for (kind in listOf("read", "edit", "write", "delete", "move")) {
            var prompted = false
            val prompt = makePrompt(kind = kind, rawParams = buildJsonObject {})
            val decision = runner.resolvePermission(
                taskId = "task-1",
                prompt = prompt,
                policy = ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                worktreePath = worktree,
                isIsolatedWorktree = true,
            ) {
                prompted = true
                "prompted"
            }
            assertEquals("prompted", decision, "Expected fail-closed prompt for kind '$kind' without target paths")
            assertTrue(prompted)
        }
    }

    @Test
    fun `prompts user for fetch kind even inside isolated worktree`(@TempDir tmp: Path) {
        val worktree = Files.createDirectories(tmp.resolve("worktree"))
        var prompted = false
        val prompt = makePrompt(
            kind = "fetch",
            rawParams = buildJsonObject {
                put("toolCall", buildJsonObject {
                    put("rawInput", buildJsonObject {
                        put("url", "https://example.com")
                    })
                })
            },
        )
        val decision = runner.resolvePermission(
            taskId = "task-1",
            prompt = prompt,
            policy = ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
            worktreePath = worktree,
            isIsolatedWorktree = true,
        ) {
            prompted = true
            "prompted"
        }
        assertEquals("prompted", decision)
        assertTrue(prompted)
    }

    @Test
    fun `never auto approves when not in an isolated worktree`(@TempDir tmp: Path) {
        val worktree = Files.createDirectories(tmp.resolve("worktree"))
        Files.writeString(worktree.resolve("index.php"), "<?php\n")

        var prompted = false
        val prompt = makePrompt(
            kind = "edit",
            rawParams = buildJsonObject {
                put("toolCall", buildJsonObject {
                    put("locations", buildJsonArray {
                        add(buildJsonObject { put("path", "index.php") })
                    })
                })
            },
        )
        val decision = runner.resolvePermission(
            taskId = "task-1",
            prompt = prompt,
            policy = ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
            worktreePath = worktree,
            isIsolatedWorktree = false,
        ) {
            prompted = true
            "prompted"
        }
        assertEquals("prompted", decision)
        assertTrue(prompted)
    }

    @Test
    fun `prompts user when edit targets git metadata or hub worktree metadata`(@TempDir tmp: Path) {
        val worktree = Files.createDirectories(tmp.resolve("worktree"))
        for (protectedPath in listOf(".git/hooks/pre-commit", ".git/config", ".hub-worktree.json")) {
            var prompted = false
            val prompt = makePrompt(
                kind = "write",
                rawParams = buildJsonObject {
                    put("toolCall", buildJsonObject {
                        put("rawInput", buildJsonObject {
                            put("path", protectedPath)
                        })
                    })
                },
            )
            val decision = runner.resolvePermission(
                taskId = "task-1",
                prompt = prompt,
                policy = ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
                worktreePath = worktree,
                isIsolatedWorktree = true,
            ) {
                prompted = true
                "prompted"
            }
            assertEquals("prompted", decision, "Expected prompt for protected path: $protectedPath")
            assertTrue(prompted)
        }
    }

    @Test
    fun `never selects Disallow or allow_always when allow_once is absent`(@TempDir tmp: Path) {
        val worktree = Files.createDirectories(tmp.resolve("worktree"))
        Files.writeString(worktree.resolve("ok.php"), "<?php\n")

        var prompted = false
        val prompt = AcpPermissionPrompt(
            requestId = "req-1",
            title = "Edit ok.php",
            kind = "edit",
            rawParams = buildJsonObject {
                put("toolCall", buildJsonObject {
                    put("locations", buildJsonArray {
                        add(buildJsonObject { put("path", "ok.php") })
                    })
                })
            },
            options = listOf(
                PermissionOption(optionId = "disallow-id", name = "Disallow", kind = "reject_once"),
                PermissionOption(optionId = "allow-always-id", name = "Allow always", kind = "allow_always"),
            ),
        )

        val decision = runner.resolvePermission(
            taskId = "task-1",
            prompt = prompt,
            policy = ApprovalPolicy.AUTO_APPROVE_WORKTREE_EDITS,
            worktreePath = worktree,
            isIsolatedWorktree = true,
        ) {
            prompted = true
            "user-decided"
        }
        assertEquals("user-decided", decision)
        assertTrue(prompted)
    }

    private fun makePrompt(
        kind: String?,
        rawParams: JsonObject,
        options: List<PermissionOption> = standardOptions,
    ): AcpPermissionPrompt = AcpPermissionPrompt(
        requestId = "req-1",
        title = "Tool call",
        kind = kind,
        rawParams = rawParams,
        options = options,
    )
}
