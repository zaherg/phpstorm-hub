package dev.zaher.hub.settings

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

data class SkillInstallResult(
    val installedPaths: List<Path>,
    val warning: String? = null,
) {
    val primaryPath: Path
        get() = installedPaths.first()
}

object HubSkillInstaller {
    const val SKILL_RESOURCE_PATH = "/skills/orch/SKILL.md"
    const val SKILL_DIR_NAME = "phpstorm-hub"
    const val ZED_HUB_MARKER = "become_orchestrator"

    fun installToProject(
        projectRoot: Path,
        userHome: Path = defaultUserHome(),
    ): SkillInstallResult {
        val content = loadBundledSkillContent()
        val target = projectRoot.resolve(".agents").resolve("skills").resolve(SKILL_DIR_NAME).resolve("SKILL.md")
        writeSkillFile(target, content)
        val warning = detectZedOrchCollision(userHome = userHome, projectRoot = projectRoot)
        return SkillInstallResult(installedPaths = listOf(target), warning = warning)
    }

    fun installGlobal(userHome: Path = defaultUserHome()): SkillInstallResult {
        val content = loadBundledSkillContent()
        val installed = mutableListOf<Path>()

        val agentsTarget = userHome.resolve(".agents").resolve("skills").resolve(SKILL_DIR_NAME).resolve("SKILL.md")
        writeSkillFile(agentsTarget, content)
        installed.add(agentsTarget)

        val geminiConfigDir = userHome.resolve(".gemini").resolve("config")
        if (Files.isDirectory(geminiConfigDir)) {
            val geminiTarget = geminiConfigDir.resolve("skills").resolve(SKILL_DIR_NAME).resolve("SKILL.md")
            writeSkillFile(geminiTarget, content)
            installed.add(geminiTarget)
        }

        val warning = detectZedOrchCollision(userHome = userHome)
        return SkillInstallResult(installedPaths = installed, warning = warning)
    }

    fun detectZedOrchCollision(
        userHome: Path = defaultUserHome(),
        projectRoot: Path? = null,
    ): String? {
        val candidates = buildList {
            add(userHome.resolve(".agents").resolve("skills").resolve("orch").resolve("SKILL.md"))
            if (projectRoot != null) {
                add(projectRoot.resolve(".agents").resolve("skills").resolve("orch").resolve("SKILL.md"))
            }
        }
        for (candidate in candidates) {
            if (!Files.isRegularFile(candidate)) continue
            val text = runCatching { Files.readString(candidate, StandardCharsets.UTF_8) }.getOrNull() ?: continue
            if (text.contains(ZED_HUB_MARKER)) {
                return "Detected Zed Hub's \$orch skill at $candidate (left untouched). Use \$phub in PhpStorm AI Chat to avoid colliding with Zed Hub's \$orch."
            }
        }
        return null
    }

    internal fun loadBundledSkillContent(): String {
        val stream = HubSkillInstaller::class.java.getResourceAsStream(SKILL_RESOURCE_PATH)
            ?: throw IllegalStateException("Bundled skill resource not found at $SKILL_RESOURCE_PATH")
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun writeSkillFile(target: Path, content: String) {
        Files.createDirectories(target.parent)
        Files.writeString(target, content, StandardCharsets.UTF_8)
    }

    private fun defaultUserHome(): Path = Path.of(System.getProperty("user.home"))
}
