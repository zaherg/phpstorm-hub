package dev.zaher.hub.mcp

import com.intellij.mcpserver.McpExpectedError
import com.intellij.openapi.project.Project
import dev.zaher.hub.domain.TaskRecord
import dev.zaher.hub.domain.TaskState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.nio.file.Path

class HubMcpToolsetTest {
    @Test
    fun `runTool converts SecurityException into McpExpectedError`() {
        val toolset = HubMcpToolset()
        val err = assertThrows(McpExpectedError::class.java) {
            runBlocking {
                toolset.runTool {
                    throw SecurityException("Project is not trusted.")
                }
            }
        }
        assertEquals("Project is not trusted.", err.message)
    }

    @Test
    fun `requireTrustedProject blocks untrusted projects with McpExpectedError via runTool`() {
        val dummyProject = Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "toString" -> "DummyProject"
                "hashCode" -> 1
                "equals" -> false
                else -> null
            }
        } as Project

        val untrustedToolset = HubMcpToolset { false }
        val err = assertThrows(McpExpectedError::class.java) {
            runBlocking {
                untrustedToolset.runTool {
                    untrustedToolset.requireTrustedProject(dummyProject)
                    "unreachable"
                }
            }
        }
        assertTrue(err.message.orEmpty().contains("not trusted", ignoreCase = true))

        val trustedToolset = HubMcpToolset { true }
        val ok = runBlocking {
            trustedToolset.runTool {
                trustedToolset.requireTrustedProject(dummyProject)
                "allowed"
            }
        }
        assertEquals("allowed", ok)
    }

    @Test
    fun `toJson caps filesChanged, summary, and error payloads with truncation metadata`() {
        val hugeTask = TaskRecord(
            taskId = "t-huge1234",
            title = "Large diff",
            instructions = "Inspect files",
            state = TaskState.FAILED,
            revision = 1,
            branchName = "hub/t-huge1234",
            worktreePath = Path.of("/tmp/wt"),
            agentId = "acp.registry.mock",
            modelId = null,
            filesChanged = (1..320).map { "src/File$it.php" },
            summary = "A".repeat(15_000),
            errorMessage = "E".repeat(6_000),
        )

        val json = hugeTask.toJson()
        val filesArr = json["filesChanged"]!!.jsonArray
        assertEquals(MAX_MCP_FILES_CHANGED, filesArr.size)
        assertEquals(true, json["filesChangedTruncated"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(320, json["totalFilesChanged"]?.jsonPrimitive?.intOrNull)

        val summary = json["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertTrue(summary.length <= MAX_MCP_SUMMARY_CHARS)
        assertTrue(summary.endsWith("... [truncated]"))

        val error = json["error"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertTrue(error.length <= MAX_MCP_ERROR_CHARS)
        assertTrue(error.endsWith("... [truncated]"))

        val smallTask = hugeTask.copy(
            filesChanged = listOf("App.php"),
            summary = "All tests passed.",
            errorMessage = null,
        )
        val smallJson = smallTask.toJson()
        assertEquals(1, smallJson["filesChanged"]!!.jsonArray.size)
        assertNull(smallJson["filesChangedTruncated"])
        assertNull(smallJson["totalFilesChanged"])
        assertEquals("All tests passed.", smallJson["summary"]?.jsonPrimitive?.contentOrNull)
    }
}
