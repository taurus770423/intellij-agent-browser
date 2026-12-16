package io.github.taurus770423.agentbrowser.ui

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.jcef.JBCefApp
import io.github.taurus770423.agentbrowser.browser.AgentBrowserService
import javax.swing.SwingConstants

class AgentBrowserToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val component = if (JBCefApp.isSupported()) {
            BrowserPanel(project, AgentBrowserService.getInstance(project), toolWindow.disposable)
        }
        else {
            JBLabel("JCEF is not available in this IDE runtime.", SwingConstants.CENTER)
        }
        val content = ContentFactory.getInstance().createContent(component, null, false)
        toolWindow.contentManager.addContent(content)
    }
}
