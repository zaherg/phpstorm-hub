package dev.zaher.hub.ui

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory

class HubToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = HubExecutorsPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "Executors", false)
        Disposer.register(content, panel)
        toolWindow.contentManager.addContent(content)
    }
}
