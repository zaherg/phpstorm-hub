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
}
