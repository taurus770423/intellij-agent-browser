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
import com.intellij.ui.components.JBScrollPane
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.Scrollable
import javax.swing.SwingConstants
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
        add(browserHost(service, parentDisposable), BorderLayout.CENTER)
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

    /**
     * Holds the browser at the size an agent asked for with browser_resize, with scroll bars when it is larger
     * than the tool window, or fills the tool window when no size is set.
     */
    private fun browserHost(service: AgentBrowserService, parentDisposable: Disposable): JComponent {
        val host = object : JPanel(BorderLayout()), Scrollable {
            var fixedSize: Dimension? = null
            // The scroll pane gives the view a border that keeps it clear of the scroll bars; add it back.
            override fun getPreferredSize(): Dimension = fixedSize?.let {
                val i = insets
                Dimension(it.width + i.left + i.right, it.height + i.top + i.bottom)
            } ?: super.getPreferredSize()
            override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
            override fun getScrollableUnitIncrement(r: Rectangle, o: Int, d: Int) = JBUI.scale(16)
            override fun getScrollableBlockIncrement(r: Rectangle, o: Int, d: Int) =
                if (o == SwingConstants.VERTICAL) r.height else r.width
            override fun getScrollableTracksViewportWidth() = fixedSize == null
            override fun getScrollableTracksViewportHeight() = fixedSize == null
        }
        host.add(browser.component, BorderLayout.CENTER)
        val scroll = JBScrollPane(host).apply { border = JBUI.Borders.empty() }
        service.addRenderSizeListener(parentDisposable) { size ->
            host.fixedSize = size?.let { Dimension(it) }
            host.revalidate()
            scroll.revalidate()
            scroll.repaint()
        }
        return scroll
    }

    private fun action(text: String, icon: javax.swing.Icon, run: () -> Unit) = object : AnAction(text, null, icon) {
        override fun actionPerformed(e: AnActionEvent) = run()
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
    }
}
