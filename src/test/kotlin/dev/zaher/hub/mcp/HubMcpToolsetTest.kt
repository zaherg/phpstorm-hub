package dev.zaher.hub.mcp

import com.intellij.mcpserver.McpExpectedError
import com.intellij.openapi.project.Project
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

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
}
