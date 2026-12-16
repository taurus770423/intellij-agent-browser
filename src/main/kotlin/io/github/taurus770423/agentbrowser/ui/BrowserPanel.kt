package io.github.taurus770423.agentbrowser.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.taurus770423.agentbrowser.browser.AgentBrowserService
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefDisplayHandlerAdapter
import java.awt.BorderLayout
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.JPanel

/** Address bar + navigation toolbar + the browser + a status line showing the agent's last action. */
class BrowserPanel(
    project: Project,
    service: AgentBrowserService,
    parentDisposable: Disposable,
) : JPanel(BorderLayout()) {

    private val browser = service.browser()
    private val urlField = JBTextField()
    private val statusLabel = JBLabel("Waiting for an agent. Tools: browser_navigate, browser_snapshot, …").apply {
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.empty(2, 6)
    }

    init {
        urlField.addActionListener {
            val text = urlField.text.trim()
            if (text.isNotEmpty()) {
                browser.loadURL(if (text.contains("://") || text.startsWith("about:")) text else "http://$text")
            }
        }

        val group = DefaultActionGroup(
            action("Back", AllIcons.Actions.Back) { browser.cefBrowser.goBack() },
            action("Forward", AllIcons.Actions.Forward) { browser.cefBrowser.goForward() },
            action("Reload", AllIcons.Actions.Refresh) { browser.cefBrowser.reload() },
            action("Open DevTools", AllIcons.Toolwindows.ToolWindowDebugger) { browser.openDevtools() },
        )
        val toolbar = ActionManager.getInstance().createActionToolbar("AgentBrowser", group, true)
        toolbar.targetComponent = this

        val top = JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.WEST)
            add(urlField, BorderLayout.CENTER)
            border = JBUI.Borders.empty(2)
        }

        add(top, BorderLayout.NORTH)
        add(browser.component, BorderLayout.CENTER)
        add(statusLabel, BorderLayout.SOUTH)

        browser.jbCefClient.addDisplayHandler(object : CefDisplayHandlerAdapter() {
            override fun onAddressChange(cefBrowser: CefBrowser, frame: CefFrame, url: String) {
                if (frame.isMain) ApplicationManager.getApplication().invokeLater { urlField.text = url }
            }
        }, browser.cefBrowser)

        val time = DateTimeFormatter.ofPattern("HH:mm:ss")
        service.addStatusListener(parentDisposable) { text ->
            ApplicationManager.getApplication().invokeLater {
                statusLabel.text = "Agent [${LocalTime.now().format(time)}]: $text"
            }
        }
    }

    private fun action(text: String, icon: javax.swing.Icon, run: () -> Unit) = object : AnAction(text, null, icon) {
        override fun actionPerformed(e: AnActionEvent) = run()
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
    }
}
