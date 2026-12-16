@file:Suppress("FunctionName", "unused")

package io.github.taurus770423.agentbrowser.mcp

import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.mcpFail
import com.intellij.mcpserver.project
import io.github.taurus770423.agentbrowser.browser.AgentBrowserService
import io.github.taurus770423.agentbrowser.browser.CdpException
import kotlinx.coroutines.currentCoroutineContext

/**
 * Exposes the Agent Browser tool window to agents through the IDE's built-in MCP server.
 */
class BrowserToolset : McpToolset {

    override fun displayName(): String = "Agent Browser"

    /** List the browser tools directly, even when the MCP server hides tools behind its `execute_tool` router. */
    override fun alwaysIncluded(): Boolean = true

    override fun displayDescription(toolName: String): String =
        "Drive the embedded Chromium browser in the Agent Browser tool window to verify front-end work"

    private suspend fun <T> withBrowser(block: suspend (AgentBrowserService) -> T): T {
        val service = AgentBrowserService.getInstance(currentCoroutineContext().project)
        return try {
            block(service)
        }
        catch (e: CdpException) {
            mcpFail(e.message ?: "Browser error")
        }
        catch (e: IllegalStateException) {
            mcpFail(e.message ?: "Browser error")
        }
    }

    @McpTool(name = "browser_navigate")
    @McpDescription("""
        |Opens a URL in the IDE's Agent Browser tool window (embedded Chromium) and waits for the page to load.
        |Use it to check the front end you are developing, e.g. http://localhost:5173.
        |Returns the final URL and page title. Follow with browser_snapshot to read the page.
    """)
    suspend fun browser_navigate(
        @McpDescription("The URL to open. A bare host such as localhost:3000 is treated as http://.")
        url: String,
    ): String = withBrowser { it.navigate(url) }

    @McpTool(name = "browser_navigate_back")
    @McpDescription("Goes back to the previous page in the Agent Browser history.")
    suspend fun browser_navigate_back(): String = withBrowser { it.goBack() }

    @McpTool(name = "browser_reload")
    @McpDescription("Reloads the current page in the Agent Browser, e.g. after changing code without hot reload.")
    suspend fun browser_reload(): String = withBrowser { it.reload() }

    @McpTool(name = "browser_resize")
    @McpDescription("""
        |Sets the page viewport size to check responsive layouts at different widths, like DevTools device mode.
        |Give a preset (mobile 375x812, tablet 768x1024, laptop 1366x768, desktop 1920x1080) or an exact width
        |(and optionally height) in CSS pixels; "reset" makes the page fit the tool window again.
        |The size stays in effect across navigations until changed. Returns the size the page now reports and
        |warns about horizontal overflow. Follow with browser_snapshot or browser_take_screenshot.
    """)
    suspend fun browser_resize(
        @McpDescription("Viewport width in CSS pixels, e.g. 375, 768, 1280.")
        width: Int? = null,
        @McpDescription("Viewport height in CSS pixels. Defaults to the preset's or the current height.")
        height: Int? = null,
        @McpDescription("mobile, tablet, laptop, desktop, or reset.")
        preset: String? = null,
        @McpDescription("Emulate a mobile device (mobile viewport rules and touch). Defaults to the preset's value, else false.")
        mobile: Boolean? = null,
    ): String = withBrowser { it.resize(width, height, preset, mobile) }

    @McpTool(name = "browser_snapshot")
    @McpDescription("""
        |Returns a compact text outline of the visible page: landmarks, headings, text, and interactive elements
        |with their state. Interactive elements carry a [ref=eN] that browser_click, browser_type and
        |browser_select_option accept. Prefer this to screenshots for reading content; refs are valid until the
        |page changes, so take a new snapshot after navigation or large updates.
    """)
    suspend fun browser_snapshot(
        @McpDescription("Maximum number of lines to return (default 400).")
        maxLines: Int = 400,
    ): String = withBrowser { it.snapshot(maxLines.coerceIn(20, 5000)) }

    @McpTool(name = "browser_click")
    @McpDescription("Clicks an element, by ref from browser_snapshot, with a real mouse event at its center.")
    suspend fun browser_click(
        @McpDescription("Element ref from browser_snapshot, e.g. e12.")
        ref: String,
        @McpDescription("Double-click instead of single click.")
        doubleClick: Boolean = false,
    ): String = withBrowser { it.click(ref, doubleClick) }

    @McpTool(name = "browser_type")
    @McpDescription("""
        |Focuses an editable element (input, textarea, contenteditable) by ref and types text into it,
        |replacing the current content unless clear is false. Works with framework-controlled inputs (React, Vue).
    """)
    suspend fun browser_type(
        @McpDescription("Element ref from browser_snapshot.")
        ref: String,
        @McpDescription("Text to type.")
        text: String,
        @McpDescription("Press Enter after typing.")
        submit: Boolean = false,
        @McpDescription("Replace existing content (default true).")
        clear: Boolean = true,
    ): String = withBrowser { it.type(ref, text, submit, clear) }

    @McpTool(name = "browser_select_option")
    @McpDescription("Selects one or more options in a <select> element, by option value or visible label.")
    suspend fun browser_select_option(
        @McpDescription("Ref of the <select> element.")
        ref: String,
        @McpDescription("Values or labels of the options to select.")
        values: List<String>,
    ): String = withBrowser { it.selectOption(ref, values) }

    @McpTool(name = "browser_press_key")
    @McpDescription("Presses a key in the focused element: a single character, or Enter, Tab, Escape, Backspace, Delete, Space, ArrowUp/Down/Left/Right, Home, End, PageUp, PageDown, F1-F12.")
    suspend fun browser_press_key(
        @McpDescription("Key name or a single character.")
        key: String,
    ): String = withBrowser { it.pressKey(key) }

    @McpTool(name = "browser_evaluate")
    @McpDescription("""
        |Evaluates a JavaScript expression in the page and returns its JSON-serialized value (promises are awaited).
        |Use it to inspect state the snapshot does not show, e.g. `getComputedStyle(document.querySelector('h1')).color`.
    """)
    suspend fun browser_evaluate(
        @McpDescription("JavaScript expression. Wrap statements in an IIFE: (() => { ...; return value; })()")
        expression: String,
    ): String = withBrowser { it.evaluate(expression) }

    @McpTool(name = "browser_take_screenshot")
    @McpDescription("""
        |Captures a PNG screenshot of the Agent Browser page and saves it to a temporary file, returning its path.
        |Read that image file to see the page. Use it to check layout and visual styling; use browser_snapshot
        |for text and structure.
    """)
    suspend fun browser_take_screenshot(
        @McpDescription("Capture the whole scrollable page instead of the visible viewport.")
        fullPage: Boolean = false,
    ): String = withBrowser { it.screenshot(fullPage) }

    @McpTool(name = "browser_wait_for")
    @McpDescription("Waits until text appears and/or disappears on the page, or for a number of seconds if no text is given.")
    suspend fun browser_wait_for(
        @McpDescription("Text to wait for.")
        text: String? = null,
        @McpDescription("Text to wait to disappear.")
        textGone: String? = null,
        @McpDescription("Timeout in seconds when waiting for text (default 10), or the time to wait if no text is given.")
        seconds: Double? = null,
    ): String = withBrowser { it.waitFor(text, textGone, seconds) }

    @McpTool(name = "browser_console_messages")
    @McpDescription("Returns console messages, uncaught exceptions and browser log entries (such as failed resource loads) from the Agent Browser.")
    suspend fun browser_console_messages(
        @McpDescription("Minimum level: debug, log, info, warning or error (default: all).")
        level: String? = null,
        @McpDescription("Clear the buffer after reading.")
        clear: Boolean = false,
    ): String = withBrowser { it.consoleMessages(level, clear) }

    @McpTool(name = "browser_network_requests")
    @McpDescription("Lists network requests made since the last browser_navigate, with method, URL, status and resource type.")
    suspend fun browser_network_requests(
        @McpDescription("Only requests whose URL contains this text.")
        urlFilter: String? = null,
        @McpDescription("Only failed requests (network errors or HTTP status >= 400).")
        onlyFailed: Boolean = false,
    ): String = withBrowser { it.networkRequests(urlFilter, onlyFailed) }
}
