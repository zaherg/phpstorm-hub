package dev.zaher.hub.git

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.impl.DirectoryIndexExcludePolicy
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VfsUtilCore
import java.nio.file.Path

class HubDirectoryExcludePolicy(
    private val project: Project,
) : DirectoryIndexExcludePolicy {
    override fun getExcludeUrlsForProject(): Array<String> {
        val basePath = project.basePath?.takeIf { it.isNotBlank() } ?: return emptyArray()
        val worktreesPath = Path.of(basePath, HubWorktreeManager.WORKTREES_DIR_NAME).toString()
        return arrayOf(VfsUtilCore.pathToUrl(FileUtil.toSystemIndependentName(worktreesPath)))
    }
}
