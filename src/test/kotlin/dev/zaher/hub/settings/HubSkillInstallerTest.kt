package dev.zaher.hub.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class HubSkillInstallerTest {

    @Test
    fun `installToProject writes phpstorm-hub skill under project agents directory`(@TempDir tempDir: Path) {
        val projectRoot = tempDir.resolve("my-php-app")
        val userHome = tempDir.resolve("home")
        Files.createDirectories(projectRoot)
        Files.createDirectories(userHome)

        val result = HubSkillInstaller.installToProject(projectRoot = projectRoot, userHome = userHome)

        val expectedPath = projectRoot.resolve(".agents/skills/phpstorm-hub/SKILL.md")
        assertEquals(listOf(expectedPath), result.installedPaths)
        assertEquals(expectedPath, result.primaryPath)
        assertNull(result.warning)
        assertTrue(Files.isRegularFile(expectedPath))

        val content = Files.readString(expectedPath, StandardCharsets.UTF_8)
        assertTrue(content.contains("name: phpstorm-hub"))
        assertTrue(content.contains("\$phub"))
        assertTrue(content.contains("hub_status"))
        assertTrue(content.contains("hub_dispatch_task"))
        assertTrue(content.contains("hub_await_reports"))
        assertTrue(content.contains("hasUncommittedChanges"))
    }

    @Test
    fun `installGlobal writes agents skill and conditionally writes gemini config skill`(@TempDir tempDir: Path) {
        val homeWithoutGemini = tempDir.resolve("home-no-gemini")
        Files.createDirectories(homeWithoutGemini)

        val res1 = HubSkillInstaller.installGlobal(userHome = homeWithoutGemini)
        val expectedAgents1 = homeWithoutGemini.resolve(".agents/skills/phpstorm-hub/SKILL.md")
        val expectedGemini1 = homeWithoutGemini.resolve(".gemini/config/skills/phpstorm-hub/SKILL.md")
        assertEquals(listOf(expectedAgents1), res1.installedPaths)
        assertTrue(Files.isRegularFile(expectedAgents1))
        assertFalse(Files.exists(expectedGemini1))
        assertNull(res1.warning)

        val homeWithGemini = tempDir.resolve("home-with-gemini")
        Files.createDirectories(homeWithGemini.resolve(".gemini/config"))

        val res2 = HubSkillInstaller.installGlobal(userHome = homeWithGemini)
        val expectedAgents2 = homeWithGemini.resolve(".agents/skills/phpstorm-hub/SKILL.md")
        val expectedGemini2 = homeWithGemini.resolve(".gemini/config/skills/phpstorm-hub/SKILL.md")
        assertEquals(listOf(expectedAgents2, expectedGemini2), res2.installedPaths)
        assertTrue(Files.isRegularFile(expectedAgents2))
        assertTrue(Files.isRegularFile(expectedGemini2))
        assertEquals(
            Files.readString(expectedAgents2, StandardCharsets.UTF_8),
            Files.readString(expectedGemini2, StandardCharsets.UTF_8),
        )
        assertNull(res2.warning)
    }

    @Test
    fun `detects Zed Hub orch skill collision without overwriting Zed skill`(@TempDir tempDir: Path) {
        val userHome = tempDir.resolve("home")
        val projectRoot = tempDir.resolve("project")
        val zedOrchSkill = userHome.resolve(".agents/skills/orch/SKILL.md")
        Files.createDirectories(zedOrchSkill.parent)
        Files.createDirectories(projectRoot)

        val zedOriginalContent = """
            ---
            name: orch
            ---
            Call `become_orchestrator` to coordinate Zed Hub executors.
        """.trimIndent()
        Files.writeString(zedOrchSkill, zedOriginalContent, StandardCharsets.UTF_8)

        val globalResult = HubSkillInstaller.installGlobal(userHome = userHome)
        assertNotNull(globalResult.warning)
        assertTrue(globalResult.warning!!.contains("\$phub"))
        assertTrue(globalResult.warning!!.contains("Zed Hub"))
        assertEquals(zedOriginalContent, Files.readString(zedOrchSkill, StandardCharsets.UTF_8))
        assertTrue(Files.isRegularFile(userHome.resolve(".agents/skills/phpstorm-hub/SKILL.md")))

        val projectResult = HubSkillInstaller.installToProject(projectRoot = projectRoot, userHome = userHome)
        assertNotNull(projectResult.warning)
        assertEquals(zedOriginalContent, Files.readString(zedOrchSkill, StandardCharsets.UTF_8))
        assertTrue(Files.isRegularFile(projectRoot.resolve(".agents/skills/phpstorm-hub/SKILL.md")))
    }

    @Test
    fun `does not warn when orch skill exists without Zed Hub marker`(@TempDir tempDir: Path) {
        val userHome = tempDir.resolve("home")
        val otherOrchSkill = userHome.resolve(".agents/skills/orch/SKILL.md")
        Files.createDirectories(otherOrchSkill.parent)
        val otherContent = "---\nname: orch\n---\nCustom unrelated workflow.\n"
        Files.writeString(otherOrchSkill, otherContent, StandardCharsets.UTF_8)

        val result = HubSkillInstaller.installGlobal(userHome = userHome)
        assertNull(result.warning)
        assertEquals(otherContent, Files.readString(otherOrchSkill, StandardCharsets.UTF_8))
    }

    @Test
    fun `installToProject refuses symlinks along target path and leaves external files untouched`(@TempDir tempDir: Path) {
        val userHome = tempDir.resolve("home")
        val outsideDir = tempDir.resolve("outside-dir")
        val outsideFile = tempDir.resolve("outside-file.txt")
        Files.createDirectories(userHome)
        Files.createDirectories(outsideDir)
        Files.writeString(outsideFile, "KEEP_ME", StandardCharsets.UTF_8)

        // Case 1: .agents directory is a symlink pointing outside the project
        val projectWithDirLink = tempDir.resolve("proj-dir-link")
        Files.createDirectories(projectWithDirLink)
        Files.createSymbolicLink(projectWithDirLink.resolve(".agents"), outsideDir)
        assertThrows(SecurityException::class.java) {
            HubSkillInstaller.installToProject(projectRoot = projectWithDirLink, userHome = userHome)
        }
        assertFalse(Files.exists(outsideDir.resolve("skills/phpstorm-hub/SKILL.md")))

        // Case 2: SKILL.md itself is a symlink pointing to an external file
        val projectWithFileLink = tempDir.resolve("proj-file-link")
        val skillDir = projectWithFileLink.resolve(".agents/skills/phpstorm-hub")
        Files.createDirectories(skillDir)
        Files.createSymbolicLink(skillDir.resolve("SKILL.md"), outsideFile)
        assertThrows(SecurityException::class.java) {
            HubSkillInstaller.installToProject(projectRoot = projectWithFileLink, userHome = userHome)
        }
        assertEquals("KEEP_ME", Files.readString(outsideFile, StandardCharsets.UTF_8))
    }

    @Test
    fun `detectZedOrchCollision ignores symlinked orch skill pointing outside project`(@TempDir tempDir: Path) {
        val userHome = tempDir.resolve("home")
        val projectRoot = tempDir.resolve("project")
        val outsideSecret = tempDir.resolve("outside-orch.md")
        Files.createDirectories(userHome)
        Files.createDirectories(projectRoot.resolve(".agents/skills/orch"))
        Files.writeString(outsideSecret, "contains become_orchestrator marker", StandardCharsets.UTF_8)
        Files.createSymbolicLink(projectRoot.resolve(".agents/skills/orch/SKILL.md"), outsideSecret)

        assertNull(HubSkillInstaller.detectZedOrchCollision(userHome = userHome, projectRoot = projectRoot))
    }
}
