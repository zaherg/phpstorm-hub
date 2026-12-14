package dev.zaher.hub.acp

import dev.zaher.hub.domain.AgentLaunchSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class AcpStdioClientTest {
    @Test
    fun `handles initialize, session new configOptions, setConfigOption, streaming prompt, and permission callbacks`(@TempDir tmp: Path) {
        val script = tmp.resolve("mock-acp.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{"mcpCapabilities":{"stdio":true}}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"sess-42","configOptions":[{"id":"model","name":"Model","category":"model","currentValue":"m1","options":[{"value":"m1","name":"Model 1"},{"value":"m2","name":"Model 2"}]},{"id":"thought_level","name":"Thought","category":"thought_level","currentValue":"low","options":[{"value":"low","name":"Low"},{"value":"high","name":"High"}]}]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/set_config_option"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"configOptions":[{"id":"model","name":"Model","category":"model","currentValue":"m2","options":[{"value":"m1","name":"Model 1"},{"value":"m2","name":"Model 2"}]},{"id":"thought_level","name":"Thought","category":"thought_level","currentValue":"high","options":[{"value":"high","name":"High"}]}]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  printf '{"jsonrpc":"2.0","id":999,"method":"session/request_permission","params":{"toolCall":{"title":"Edit app.php","kind":"edit"},"options":[{"optionId":"allow-1","name":"Allow once","kind":"allow_once"}]}}\n'
                  IFS= read -r perm_reply
                  printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess-42","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Done editing."}}}}\n'
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))

        val chunks = mutableListOf<String>()
        val requestedPermissions = mutableListOf<String>()

        AcpStdioClient.spawn(
            launchSpec = AgentLaunchSpec.Binary(script),
            cwd = tmp,
            onTextChunk = { chunks.add(it) },
            onPermissionRequest = { req ->
                requestedPermissions.add(req.title)
                req.options.firstOrNull()?.optionId
            },
        ).use { client ->
            val init = client.initialize()
            assertEquals(1, init.protocolVersion)
            assertTrue(init.supportsMcpServers)

            val session = client.newSession(tmp)
            assertEquals("sess-42", session.sessionId)
            assertEquals(2, session.configOptions.size)

            val updated = client.setConfigOption(session.sessionId, "model", "m2")
            assertEquals("m2", updated.first { it.id == "model" }.currentValue)
            assertEquals(listOf("high"), updated.first { it.id == "thought_level" }.choices.map { it.value })

            val result = client.prompt(session.sessionId, "Fix bug")
            assertEquals("end_turn", result.stopReason)
            assertEquals("Done editing.", result.assistantText)
            assertEquals(listOf("Edit app.php"), requestedPermissions)
            assertEquals(listOf("Done editing."), chunks)
        }
    }

    @Test
    fun `continues receiving session updates while a permission callback is waiting for user approval`(@TempDir tmp: Path) {
        val script = tmp.resolve("mock-async-perm.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"sess-perm","configOptions":[]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  printf '{"jsonrpc":"2.0","id":777,"method":"session/request_permission","params":{"toolCall":{"title":"Run phpunit","kind":"execute"},"options":[{"optionId":"yes","name":"Allow","kind":"allow_once"}]}}\n'
                  printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess-perm","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Waiting for user..."}}}}\n'
                  IFS= read -r perm_reply
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))

        val sawChunkWhileWaiting = java.util.concurrent.CountDownLatch(1)
        AcpStdioClient.spawn(
            launchSpec = AgentLaunchSpec.Binary(script),
            cwd = tmp,
            onTextChunk = { if (it.contains("Waiting")) sawChunkWhileWaiting.countDown() },
            onPermissionRequest = { req ->
                // Proves readLoop is NOT blocked by this callback
                assertTrue(sawChunkWhileWaiting.await(5, java.util.concurrent.TimeUnit.SECONDS))
                req.options.first().optionId
            },
        ).use { client ->
            client.initialize()
            val session = client.newSession(tmp)
            val res = client.prompt(session.sessionId, "Run tests")
            assertEquals("end_turn", res.stopReason)
            assertEquals("Waiting for user...", res.assistantText)
        }
    }

    @Test
    fun `treats id null messages as notifications and extracts array and string content chunks`(@TempDir tmp: Path) {
        val script = tmp.resolve("mock-null-id-and-array.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{"mcpCapabilities":{"stdio":false}}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"sess-arr","configOptions":[]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  printf '{"jsonrpc":"2.0","id":null,"method":"session/update","params":{"sessionId":"sess-arr","update":{"sessionUpdate":"agent_message_chunk","content":[{"type":"text","text":"Hello "},{"type":"text","text":"array"}]}}}\n'
                  printf '{"jsonrpc":"2.0","id":null,"method":"session/update","params":{"sessionId":"other-session","update":{"sessionUpdate":"agent_message_chunk","content":"IGNORED"}}}\n'
                  printf '{"jsonrpc":"2.0","id":null,"method":"session/update","params":{"sessionId":"sess-arr","update":{"sessionUpdate":"agent_message_chunk","content":"!"}}}\n'
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))

        val chunks = mutableListOf<String>()
        AcpStdioClient.spawn(
            launchSpec = AgentLaunchSpec.Binary(script),
            cwd = tmp,
            onTextChunk = { chunks.add(it) },
        ).use { client ->
            val init = client.initialize()
            assertFalse(init.supportsMcpServers)
            val session = client.newSession(tmp)
            val res = client.prompt(session.sessionId, "Hi")
            assertEquals("end_turn", res.stopReason)
            assertEquals("Hello array!", res.assistantText)
            assertEquals(listOf("Hello array", "!"), chunks)
        }
    }

    @Test
    fun `fails pending requests promptly when agent process exits before responding`(@TempDir tmp: Path) {
        val script = tmp.resolve("mock-crash.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            IFS= read -r line
            echo "fatal boom" >&2
            exit 1
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))

        val startMs = System.currentTimeMillis()
        AcpStdioClient.spawn(
            launchSpec = AgentLaunchSpec.Binary(script),
            cwd = tmp,
        ).use { client ->
            val err = assertThrows(RuntimeException::class.java) {
                client.initialize(timeoutSeconds = 15)
            }
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue(elapsedMs < 5000, "Expected fast failure on EOF, took $elapsedMs ms")
            assertTrue(err.message.orEmpty().contains("ACP request 'initialize' failed"))
        }
    }

    @Test
    fun `handles concurrent permission prompts and unsupported agent RPCs without stalling on one thread`(@TempDir tmp: Path) {
        val script = tmp.resolve("mock-concurrent-rpc.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"sess-conc","configOptions":[]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  printf '{"jsonrpc":"2.0","id":701,"method":"session/request_permission","params":{"toolCall":{"title":"First blocking approval","kind":"execute"},"options":[{"optionId":"allow-1","name":"Allow 1","kind":"allow_once"}]}}\n'
                  printf '{"jsonrpc":"2.0","id":702,"method":"session/request_permission","params":{"toolCall":{"title":"Second concurrent approval","kind":"execute"},"options":[{"optionId":"allow-2","name":"Allow 2","kind":"allow_once"}]}}\n'
                  printf '{"jsonrpc":"2.0","id":703,"method":"fs/read_text_file","params":{"path":"App.php"}}\n'
                  got_err=0
                  got_p1=0
                  got_p2=0
                  while [ "${'$'}got_err" -eq 0 ] || [ "${'$'}got_p1" -eq 0 ] || [ "${'$'}got_p2" -eq 0 ]; do
                    IFS= read -r reply || exit 1
                    case "${'$'}reply" in
                      *'"id":703'*'-32601'*)
                        got_err=1
                        printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess-conc","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"703-rejected"}}}}\n'
                        ;;
                      *'"id":701'*'allow-1'*)
                        got_p1=1
                        ;;
                      *'"id":702'*'allow-2'*)
                        got_p2=1
                        ;;
                    esac
                  done
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))

        val bothPermissionsEntered = java.util.concurrent.CountDownLatch(2)
        val saw703Rejected = java.util.concurrent.CountDownLatch(1)
        val concurrentSuccess = java.util.concurrent.atomic.AtomicBoolean(true)

        AcpStdioClient.spawn(
            launchSpec = AgentLaunchSpec.Binary(script),
            cwd = tmp,
            onTextChunk = { if (it.contains("703-rejected")) saw703Rejected.countDown() },
            onPermissionRequest = { req ->
                bothPermissionsEntered.countDown()
                val enteredTogether = bothPermissionsEntered.await(2, java.util.concurrent.TimeUnit.SECONDS)
                val rpcUnblocked = saw703Rejected.await(2, java.util.concurrent.TimeUnit.SECONDS)
                if (!enteredTogether || !rpcUnblocked) {
                    concurrentSuccess.set(false)
                    null
                } else {
                    req.options.firstOrNull()?.optionId
                }
            },
        ).use { client ->
            client.initialize()
            val session = client.newSession(tmp)
            val result = client.prompt(session.sessionId, "Run concurrent checks", timeoutSeconds = 5)
            assertTrue(concurrentSuccess.get(), "Expected concurrent permission callbacks and RPC rejection to run in parallel")
            assertEquals("end_turn", result.stopReason)
            assertEquals("703-rejected", result.assistantText)
        }
    }

    @Test
    fun `caps huge newline-free stderr bursts and retains recent error tail`(@TempDir tmp: Path) {
        val script = tmp.resolve("mock-huge-stderr.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  dd if=/dev/zero bs=65536 count=4 2>/dev/null | tr '\0' 'E' >&2
                  printf 'TAIL_MARKER\n' >&2
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))

        AcpStdioClient.spawn(
            launchSpec = AgentLaunchSpec.Binary(script),
            cwd = tmp,
        ).use { client ->
            val init = client.initialize(timeoutSeconds = 10)
            assertEquals(1, init.protocolVersion)
            val deadline = System.currentTimeMillis() + 3_000
            while (!client.stderrSnapshot().contains("TAIL_MARKER") && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            val stderr = client.stderrSnapshot()
            assertTrue(stderr.contains("TAIL_MARKER"), "Expected recent stderr tail marker to be preserved")
            assertTrue(
                stderr.length <= 16_000,
                "Expected stderrSnapshot to stay capped at 16000 chars, got ${stderr.length}",
            )
        }
    }

    @Test
    fun `assigns distinct plugin-owned requestIds when agent reuses the same JSON-RPC id`(@TempDir tmp: Path) {
        val script = tmp.resolve("mock-dup-id.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"sess-dup","configOptions":[]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/prompt"'*)
                  printf '{"jsonrpc":"2.0","id":999,"method":"session/request_permission","params":{"toolCall":{"title":"Prompt 1","kind":"execute"},"options":[{"optionId":"ok-1","name":"Allow","kind":"allow_once"}]}}\n'
                  printf '{"jsonrpc":"2.0","id":999,"method":"session/request_permission","params":{"toolCall":{"title":"Prompt 2","kind":"execute"},"options":[{"optionId":"ok-2","name":"Allow","kind":"allow_once"}]}}\n'
                  IFS= read -r r1
                  IFS= read -r r2
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\n' "${'$'}id"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))

        val seenIds = java.util.Collections.synchronizedList(mutableListOf<String>())
        AcpStdioClient.spawn(
            launchSpec = AgentLaunchSpec.Binary(script),
            cwd = tmp,
            onPermissionRequest = { req ->
                seenIds.add(req.requestId)
                req.options.firstOrNull()?.optionId
            },
        ).use { client ->
            client.initialize()
            val session = client.newSession(tmp)
            val res = client.prompt(session.sessionId, "Trigger duplicate RPC ids", timeoutSeconds = 5)
            assertEquals("end_turn", res.stopReason)
            assertEquals(2, seenIds.size)
            assertTrue(seenIds[0] != seenIds[1], "Expected unique plugin-owned requestIds, got: $seenIds")
        }
    }

    @Test
    fun `BoundedLineReader handles chunk boundaries, split CRLF, oversized skips, and trailing EOF`() {
        val oversized = "Z".repeat(45)
        val input = "123456789012345\r\n" +
            "second line across chunks\n" +
            "$oversized\n" +
            "after-oversized\r\n" +
            "final-no-newline"
        val reader = AcpStdioClient.BoundedLineReader(
            reader = java.io.StringReader(input),
            maxChars = 30,
            bufSize = 16,
        )

        assertEquals("123456789012345", reader.readLine())
        assertEquals("second line across chunks", reader.readLine())
        assertEquals(null, reader.readLine())
        assertEquals("after-oversized", reader.readLine())
        assertEquals("final-no-newline", reader.readLine())
        assertTrue(reader.readLine() === AcpStdioClient.EOF_SENTINEL)
    }
}
