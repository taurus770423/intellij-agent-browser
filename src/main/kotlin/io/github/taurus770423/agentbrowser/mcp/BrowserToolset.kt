@file:Suppress("FunctionName", "unused")

package io.github.taurus770423.agentbrowser.mcp

import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.annotations.McpToolHintValue
import com.intellij.mcpserver.annotations.McpToolHints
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
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.TRUE)
    @McpDescription("""
        |Opens a URL in the IDE's Agent Browser tool window (embedded Chromium) and waits for the page to load.
        |Use it to check the front end you are developing, e.g. http://localhost:5173, after changing UI code,
        |instead of asking the user to look. Returns the final URL, page title and HTTP status (4xx/5xx: wrong
        |route or server not running).
        |Verification loop: browser_snapshot to read the page and get refs; act with browser_click, browser_type and
        |the others; take a new snapshot after the page changes; browser_wait_for instead of fixed delays; check
        |browser_console_messages (level warning) and browser_network_requests (onlyFailed); screenshots for visual
        |changes; browser_resize and browser_emulate_media (dark) for responsive and theme changes; fix, reload, repeat.
        |Always pass projectPath (the project root) so the IDE uses that project's browser. Each call must finish
        |within about 30 seconds.
    """)
    suspend fun browser_navigate(
        @McpDescription("The URL to open. A bare host such as localhost:3000 is treated as http://.")
        url: String,
    ): String = withBrowser { it.navigate(url) }

    @McpTool(name = "browser_navigate_back")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Goes back to the previous page in the Agent Browser history.")
    suspend fun browser_navigate_back(): String = withBrowser { it.goBack() }

    @McpTool(name = "browser_reload")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Reloads the current page in the Agent Browser, e.g. after changing code without hot reload.
        |Pass ignoreCache to fetch every resource again (like Ctrl+F5) when the page still shows old HTML, CSS or JS.
    """)
    suspend fun browser_reload(
        @McpDescription("Bypass the browser cache and fetch the page and its resources again (hard reload).")
        ignoreCache: Boolean = false,
    ): String = withBrowser { it.reload(ignoreCache) }

    @McpTool(name = "browser_status")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Reports the Agent Browser plugin version, whether browser_evaluate is allowed, the active viewport and
        |media emulation, the current page, where screenshots are saved, and recent JavaScript dialogs.
        |Does not open the browser. Use it to check which features the installed plugin supports.
    """)
    suspend fun browser_status(): String = withBrowser { it.statusReport() }

    @McpTool(name = "browser_hover")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Moves the mouse over an element, by ref from browser_snapshot, with a real mouse event, so :hover styles,
        |tooltips and hover menus appear. The pointer stays there until the next click or hover. Follow with
        |browser_snapshot or browser_take_screenshot to check the hover state.
    """)
    suspend fun browser_hover(
        @McpDescription("Element ref from browser_snapshot, e.g. e12.")
        ref: String,
    ): String = withBrowser { it.hover(ref) }

    @McpTool(name = "browser_emulate_media")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Emulates CSS media features to check dark mode, reduced motion and print styles:
        |prefers-color-scheme (light, dark), prefers-reduced-motion (reduce, no-preference) and the media type
        |(screen, print). Arguments left out keep their current value; reset clears all emulation. The setting stays
        |in effect across navigations. Returns what the page's matchMedia now reports.
        |Without emulation pages see the default color scheme from Settings | Tools | Agent Browser (light unless
        |the user changed it), not the IDE or OS theme; browser_status shows the scheme in effect.
    """)
    suspend fun browser_emulate_media(
        @McpDescription("light or dark.")
        colorScheme: String? = null,
        @McpDescription("reduce or no-preference.")
        reducedMotion: String? = null,
        @McpDescription("screen or print.")
        media: String? = null,
        @McpDescription("Clear all media emulation.")
        reset: Boolean = false,
    ): String = withBrowser { it.emulateMedia(colorScheme, reducedMotion, media, reset) }

    @McpTool(name = "browser_handle_dialog")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Sets how the NEXT alert, confirm or prompt in the current page is answered; call it before the action
        |that opens the dialog (it is forgotten when the page navigates). Dialogs never block the browser: by default
        |alert is closed with OK and confirm and prompt are cancelled; beforeunload prompts are skipped and the page
        |is left. Every dialog is logged to browser_console_messages as a warning starting with [dialog], and
        |browser_status lists recent ones.
    """)
    suspend fun browser_handle_dialog(
        @McpDescription("true to accept (OK), false to dismiss (Cancel).")
        accept: Boolean,
        @McpDescription("Text to enter in a prompt() dialog when accepting.")
        promptText: String? = null,
    ): String = withBrowser { it.handleNextDialog(accept, promptText) }

    @McpTool(name = "browser_resize")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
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
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Returns a compact text outline of the visible page: landmarks, headings, text, and interactive elements
        |with their state. Interactive elements carry a [ref=eN] that browser_click, browser_type and
        |browser_select_option accept. Prefer this to screenshots for reading content; refs are valid until the
        |page changes, so take a new snapshot after navigation or large updates. Native title tooltips, which
        |never show in screenshots, appear as [title="..."]. The contents of iframes are shown under their
        |`iframe` line, with refs such as f1e3 that the other tools accept like any other ref. Form fields show
        |[required] and, once they show an error, [invalid: "message"] (and [error: "..."] from aria-errormessage or
        |aria-describedby); password values are hidden.
    """)
    suspend fun browser_snapshot(
        @McpDescription("Maximum number of lines to return (default 400).")
        maxLines: Int = 400,
    ): String = withBrowser { it.snapshot(maxLines.coerceIn(1, 5000)) }

    @McpTool(name = "browser_click")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Clicks an element, by ref from browser_snapshot, with a real mouse event at its center. When the click
        |submits a form that its validation stops, the result lists the invalid fields and their messages.
    """)
    suspend fun browser_click(
        @McpDescription("Element ref from browser_snapshot, e.g. e12.")
        ref: String,
        @McpDescription("Double-click instead of single click.")
        doubleClick: Boolean = false,
    ): String = withBrowser { it.click(ref, doubleClick) }

    @McpTool(name = "browser_drag")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Drags one element onto another, by refs from browser_snapshot, with the real mouse: presses on the start
        |element, moves to the target in steps and releases. Works for HTML5 drag and drop (elements marked
        |[draggable] and [drop target] in the snapshot) and for drags built on mouse or pointer events, such as
        |sortable lists and sliders. Both elements must fit in the viewport together. Follow with browser_snapshot.
    """)
    suspend fun browser_drag(
        @McpDescription("Ref of the element to drag, e.g. e3.")
        startRef: String,
        @McpDescription("Ref of the element to drop it on.")
        endRef: String,
    ): String = withBrowser { it.drag(startRef, endRef) }

    @McpTool(name = "browser_scroll")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Scrolls the page, or a scroll box (marked [scrollable] in browser_snapshot), with the real mouse wheel, so
        |scroll handlers, lazy loading and infinite feeds react as they do for a user. Reports the new position and
        |how much is left, and whether the page started loading more; then use browser_wait_for networkIdle and
        |scroll again to load the next part. To bring one element into view, browser_hover or browser_click it.
    """)
    suspend fun browser_scroll(
        @McpDescription("up, down, left, right, top or bottom (default down).")
        direction: String = "down",
        @McpDescription("Ref of a scroll box, or of an element inside one, to scroll it instead of the page.")
        ref: String? = null,
        @McpDescription("Pixels to scroll; default is most of the visible height or width.")
        amount: Int? = null,
    ): String = withBrowser { it.scroll(ref?.takeIf { r -> r.isNotBlank() }, direction, amount) }

    @McpTool(name = "browser_type")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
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
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Selects one or more options in a <select> element, by option value or visible label.")
    suspend fun browser_select_option(
        @McpDescription("Ref of the <select> element.")
        ref: String,
        @McpDescription("Values or labels of the options to select.")
        values: List<String>,
    ): String = withBrowser { it.selectOption(ref, values) }

    @McpTool(name = "browser_press_key")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Presses a key or key combination in the focused element: a single character, a key name (Enter, Tab, Escape,
        |Backspace, Delete, Space, ArrowUp/Down/Left/Right, Home, End, PageUp, PageDown, Insert, F1-F12), or
        |modifiers joined with + such as Shift+Tab, Control+A, Control+Shift+K or Alt+ArrowLeft.
        |Modifiers: Shift, Control (Ctrl), Alt, Meta (Cmd, Win). Select all, undo and redo work in text fields;
        |clipboard shortcuts (copy, cut, paste) are refused, so use browser_type to enter text. Shortcuts the browser
        |itself handles, such as Control+T or Control+W, have no effect in the embedded browser.
    """)
    suspend fun browser_press_key(
        @McpDescription("Key, character or combination, e.g. Enter, a, Shift+Tab, Control+A.")
        key: String,
    ): String = withBrowser { it.pressKey(key) }

    @McpTool(name = "browser_evaluate")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.TRUE)
    @McpDescription("""
        |Evaluates a JavaScript expression in the page and returns its JSON-serialized value (promises are awaited).
        |Use it to inspect state the snapshot does not show, e.g. `getComputedStyle(document.querySelector('h1')).color`.
        |It runs in the top page, not inside iframes; use browser_snapshot to read and act on a frame's contents.
        |The user can turn this tool off in Settings | Tools | Agent Browser; then it returns an error.
    """)
    suspend fun browser_evaluate(
        @McpDescription("JavaScript expression. Wrap statements in an IIFE: (() => { ...; return value; })()")
        expression: String,
    ): String = withBrowser { it.evaluate(expression) }

    @McpTool(name = "browser_take_screenshot")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Captures a PNG screenshot of the Agent Browser page, or of one element by ref, and returns its file path.
        |Read that image file to see it. Use it to check layout and visual styling; use browser_snapshot for text
        |and structure. Files go to the system temp folder (agent-browser/screenshots), never into the project;
        |only the newest 50 are kept. A full-page capture briefly makes the viewport as tall as the page, so pages
        |with lazy loading or infinite scrolling may load more while it runs; the result says when that happened.
    """)
    suspend fun browser_take_screenshot(
        @McpDescription("Capture the whole scrollable page instead of the visible viewport.")
        fullPage: Boolean = false,
        @McpDescription("Capture only this element (ref from browser_snapshot), e.g. a single component.")
        ref: String? = null,
    ): String = withBrowser { it.screenshot(fullPage, ref?.takeIf { r -> r.isNotBlank() }) }

    @McpTool(name = "browser_wait_for")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("""
        |Waits until text appears and/or disappears on the page (iframes included), until the network is idle (no requests for 500ms,
        |e.g. after an SPA loads its data), or for a number of seconds if nothing else is given.
        |Prefer waiting for text or networkIdle to guessing a delay, e.g. before a screenshot of a page that loads data.
    """)
    suspend fun browser_wait_for(
        @McpDescription("Text to wait for.")
        text: String? = null,
        @McpDescription("Text to wait to disappear.")
        textGone: String? = null,
        @McpDescription("Wait for network idle first (no requests in flight for 500ms).")
        networkIdle: Boolean = false,
        @McpDescription("Timeout in seconds for the whole wait, network idle and text together (default 10), or the time to wait if nothing else is given.")
        seconds: Double? = null,
    ): String = withBrowser { it.waitFor(text, textGone, seconds, networkIdle) }

    @McpTool(name = "browser_console_messages")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Returns console messages, uncaught exceptions and browser log entries (such as failed resource loads) from the Agent Browser.\nUncaught exceptions and unhandled promise rejections start with \"Uncaught\" / \"Uncaught (in promise)\", as in DevTools.")
    suspend fun browser_console_messages(
        @McpDescription("Minimum level: debug, log, info, warning or error (default: all).")
        level: String? = null,
        @McpDescription("Remove the returned messages from the buffer; messages below level are kept.")
        clear: Boolean = false,
    ): String = withBrowser { it.consoleMessages(level, clear) }

    @McpTool(name = "browser_network_requests")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Lists network requests made since the last browser_navigate or browser_reload, with method, URL, status and resource type.")
    suspend fun browser_network_requests(
        @McpDescription("Only requests whose URL contains this text.")
        urlFilter: String? = null,
        @McpDescription("Only failed requests (network errors or HTTP status >= 400).")
        onlyFailed: Boolean = false,
    ): String = withBrowser { it.networkRequests(urlFilter, onlyFailed) }
}
