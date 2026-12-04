package dev.zaher.hub.settings

import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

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
    private const val MAX_COLLISION_READ_BYTES = 64 * 1024

    fun installToProject(
        projectRoot: Path,
        userHome: Path = defaultUserHome(),
    ): SkillInstallResult {
        val content = loadBundledSkillContent()
        val segments = listOf(".agents", "skills", SKILL_DIR_NAME, "SKILL.md")
        val target = writeSkillFileSafely(projectRoot, segments, content)
        val warning = detectZedOrchCollision(userHome = userHome, projectRoot = projectRoot)
        return SkillInstallResult(installedPaths = listOf(target), warning = warning)
    }

    fun installGlobal(userHome: Path = defaultUserHome()): SkillInstallResult {
        val content = loadBundledSkillContent()
        val installed = mutableListOf<Path>()

        val agentsTarget = writeSkillFileSafely(
            userHome,
            listOf(".agents", "skills", SKILL_DIR_NAME, "SKILL.md"),
            content,
        )
        installed.add(agentsTarget)

        val geminiDir = userHome.resolve(".gemini")
        val geminiConfigDir = geminiDir.resolve("config")
        if (!Files.isSymbolicLink(geminiDir) &&
            !Files.isSymbolicLink(geminiConfigDir) &&
            Files.isDirectory(geminiConfigDir, LinkOption.NOFOLLOW_LINKS)
        ) {
            val geminiTarget = writeSkillFileSafely(
                userHome,
                listOf(".gemini", "config", "skills", SKILL_DIR_NAME, "SKILL.md"),
                content,
            )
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
            add(userHome to listOf(".agents", "skills", "orch", "SKILL.md"))
            if (projectRoot != null) {
                add(projectRoot to listOf(".agents", "skills", "orch", "SKILL.md"))
            }
        }
        for ((root, segments) in candidates) {
            val candidate = resolveSafeRegularFile(root, segments) ?: continue
            val text = readCappedText(candidate) ?: continue
            if (text.contains(ZED_HUB_MARKER)) {
                val displayPath = segments.fold(root) { acc, seg -> acc.resolve(seg) }
                return "Detected Zed Hub's \$orch skill at $displayPath (left untouched). Use \$phub in PhpStorm AI Chat to avoid colliding with Zed Hub's \$orch."
            }
        }
        return null
    }

    internal fun loadBundledSkillContent(): String {
        val stream = HubSkillInstaller::class.java.getResourceAsStream(SKILL_RESOURCE_PATH)
            ?: throw IllegalStateException("Bundled skill resource not found at $SKILL_RESOURCE_PATH")
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun writeSkillFileSafely(root: Path, segments: List<String>, content: String): Path {
        require(segments.size >= 2) { "Expected at least one parent directory and file name" }
        val realRoot = root.toRealPath()

        var dir = realRoot
        for (segment in segments.dropLast(1)) {
            dir = dir.resolve(segment)
            if (Files.isSymbolicLink(dir)) {
                throw SecurityException("Refusing to write skill through symbolic link: $dir")
            }
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    throw IllegalStateException("Expected directory but found non-directory: $dir")
                }
            } else {
                Files.createDirectory(dir)
            }
        }

        val realParent = dir.toRealPath()
        if (!realParent.startsWith(realRoot)) {
            throw SecurityException("Skill destination escapes root directory: $realParent")
        }

        val fileName = segments.last()
        val realTarget = realParent.resolve(fileName)
        if (Files.isSymbolicLink(realTarget)) {
            throw SecurityException("Refusing to overwrite symbolic link: $realTarget")
        }
        if (Files.exists(realTarget, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(realTarget, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IllegalStateException("Refusing to overwrite non-regular file: $realTarget")
        }

        val tmp = Files.createTempFile(realParent, "SKILL.", ".tmp")
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8)
            if (Files.isSymbolicLink(realTarget)) {
                throw SecurityException("Refusing to overwrite symbolic link: $realTarget")
            }
            try {
                Files.move(tmp, realTarget, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, realTarget, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw t
        }

        return segments.fold(root) { acc, seg -> acc.resolve(seg) }
    }

    private fun resolveSafeRegularFile(root: Path, segments: List<String>): Path? {
        val realRoot = runCatching { root.toRealPath() }.getOrNull() ?: return null
        var current = realRoot
        for (i in segments.indices) {
            current = current.resolve(segments[i])
            if (Files.isSymbolicLink(current)) return null
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) return null
            val isLast = i == segments.lastIndex
            if (isLast) {
                if (!Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)) return null
            } else {
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) return null
            }
        }
        val realTarget = runCatching { current.toRealPath() }.getOrNull() ?: return null
        return if (realTarget.startsWith(realRoot)) realTarget else null
    }

    private fun readCappedText(file: Path): String? = runCatching {
        Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { input ->
            String(input.readNBytes(MAX_COLLISION_READ_BYTES), StandardCharsets.UTF_8)
        }
    }.getOrNull()

    private fun defaultUserHome(): Path = Path.of(System.getProperty("user.home"))
}
