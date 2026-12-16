package io.github.taurus770423.agentbrowser.browser

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Owns the project's Agent Browser (a JCEF browser shown in the "Agent Browser" tool window)
 * and implements the actions exposed to agents.
 */
@Service(Service.Level.PROJECT)
class AgentBrowserService(private val project: Project) : Disposable {

    val events = BrowserEvents()

    private var browser: JBCefBrowser? = null
    private var session: CdpSession? = null

    /** Emulated viewport set by [resize]; null means the page fills the tool window. */
    @Volatile
    private var viewport: Viewport? = null
    private val sessionMutex = Mutex()
    private val statusListeners = CopyOnWriteArrayList<(String) -> Unit>()

    // ---------------------------------------------------------------- browser & session

    /** Returns the browser, creating it on first use. Must be called on the EDT. */
    fun browser(): JBCefBrowser {
        browser?.let { if (!it.isDisposed) return it }
        check(JBCefApp.isSupported()) { "JCEF is not supported in this IDE runtime" }
        val created = JBCefBrowser.createBuilder()
            .setUrl("about:blank")
            .setCreateImmediately(true)
            .setEnableOpenDevToolsMenuItem(true)
            .build()
        Disposer.register(this, created)
        browser = created
        return created
    }

    fun addStatusListener(parent: Disposable, listener: (String) -> Unit) {
        statusListeners += listener
        Disposer.register(parent) { statusListeners -= listener }
    }

    private fun status(text: String) = statusListeners.forEach { it(text) }

    /** Makes the tool window visible and returns a ready CDP session. */
    private suspend fun session(): CdpSession = sessionMutex.withLock {
        val b = withContext(Dispatchers.EDT) {
            ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.show()
            browser()
        }
        session?.let { if (!it.isClosed) return it }

        var lastError: Throwable? = null
        repeat(30) {
            val candidate = runCatching { CdpSession(b.cefBrowser, events::onEvent) }.getOrElse {
                lastError = it; null
            }
            if (candidate != null) {
                try {
                    candidate.call("Runtime.evaluate", buildJsonObject { put("expression", "1") }, timeoutMs = 2_000)
                    for (domain in listOf("Page", "Runtime", "Network", "Log")) {
                        candidate.call("$domain.enable")
                    }
                    viewport?.let { applyViewport(candidate, it) }
                    session = candidate
                    return candidate
                }
                catch (e: Throwable) {
                    lastError = e
                    candidate.close()
                }
            }
            delay(500)
        }
        thisLogger().warn("Could not attach to the browser", lastError)
        throw CdpException("Could not attach to the Agent Browser: ${lastError?.message}", lastError)
    }

    // ---------------------------------------------------------------- actions

    suspend fun navigate(rawUrl: String): String {
        val url = normalizeUrl(rawUrl)
        status("navigate $url")
        val s = session()
        events.clearNetwork()
        val result = s.call("Page.navigate", buildJsonObject { put("url", url) }, timeoutMs = 12_000)
        result.str("errorText")?.takeIf { it.isNotEmpty() }?.let { throw CdpException("Navigation to $url failed: $it") }
        waitForLoad()
        val document = events.networkEntries().lastOrNull { it.resourceType == "Document" }
        val httpStatus = document?.status?.let { "\nHTTP status: $it" + if (it >= 400) " (error page)" else "" } ?: ""
        return pageSummary() + httpStatus
    }

    suspend fun goBack(): String {
        status("back")
        session()
        currentBrowser().cefBrowser.goBack()
        delay(300)
        waitForLoad()
        return pageSummary()
    }

    /**
     * Emulates a viewport of the given size (CSS pixels), or clears the emulation when [preset] is "reset".
     * The setting stays in effect across navigations until changed or reset.
     */
    suspend fun resize(width: Int?, height: Int?, preset: String?, mobile: Boolean?): String {
        val s = session()
        val presetKey = preset?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (presetKey == "reset" || presetKey == "fit") {
            status("resize: fit tool window")
            viewport = null
            s.call("Emulation.clearDeviceMetricsOverride")
            s.call("Emulation.setTouchEmulationEnabled", buildJsonObject { put("enabled", false) })
            delay(200)
            return "Viewport reset to fit the tool window.\n" + measuredViewport()
        }

        val base = when (presetKey) {
            null -> null
            else -> PRESETS[presetKey]
                ?: throw CdpException("Unknown preset \"$preset\". Use one of: ${PRESETS.keys.joinToString()}, reset.")
        }
        if (base == null && width == null) {
            throw CdpException("Give a width (and optionally height), or a preset: ${PRESETS.keys.joinToString()}, reset.")
        }
        val currentHeight = viewport?.height
            ?: evaluateValue("window.innerHeight")?.jsonPrimitive?.doubleOrNull?.toInt()
            ?: 800
        val target = Viewport(
            width = (width ?: base?.width ?: 0).coerceIn(MIN_SIZE, MAX_WIDTH),
            height = (height ?: base?.height ?: currentHeight).coerceIn(MIN_SIZE, MAX_HEIGHT),
            mobile = mobile ?: base?.mobile ?: false,
        )
        status("resize ${target.describe()}")
        applyViewport(s, target)
        viewport = target
        delay(200)
        return "Viewport set to ${target.describe()}.\n" + measuredViewport(target)
    }

    private suspend fun applyViewport(s: CdpSession, vp: Viewport) {
        s.call("Emulation.setDeviceMetricsOverride", buildJsonObject {
            put("width", vp.width)
            put("height", vp.height)
            put("deviceScaleFactor", 0)
            put("mobile", vp.mobile)
        })
        s.call("Emulation.setTouchEmulationEnabled", buildJsonObject {
            put("enabled", vp.mobile)
            if (vp.mobile) put("maxTouchPoints", 5)
        })
    }

    private suspend fun measuredViewport(target: Viewport? = null): String {
        val m = evaluateValue(
            "({w: window.innerWidth, h: window.innerHeight, dpr: window.devicePixelRatio, " +
                "sw: document.documentElement.scrollWidth, " +
                "meta: !!document.querySelector('meta[name=viewport]')})"
        ) as? JsonObject ?: return ""
        val w = m["w"]?.jsonPrimitive?.doubleOrNull?.toInt()
        val scrollWidth = m["sw"]?.jsonPrimitive?.doubleOrNull?.toInt()
        val hasViewportMeta = m["meta"]?.jsonPrimitive?.contentOrNull == "true"
        val notes = buildString {
            if (target != null && target.mobile && w != null && w > target.width + 1) {
                append("\nWarning: the page lays out ${w}px wide instead of ${target.width}px")
                if (!hasViewportMeta) {
                    append(" because it has no <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">;")
                    append(" mobile browsers render such pages zoomed out, so responsive CSS breakpoints do not apply.")
                }
                else {
                    append(", so content is probably wider than the screen; check the viewport meta tag and fixed widths.")
                }
            }
            if (w != null && scrollWidth != null && scrollWidth > w) {
                append("\nWarning: the page content is ${scrollWidth}px wide, wider than the ${w}px viewport (horizontal overflow).")
            }
        }
        return "Page reports innerWidth=$w, innerHeight=${m["h"]?.jsonPrimitive?.doubleOrNull?.toInt()}, " +
            "devicePixelRatio=${m["dpr"]?.jsonPrimitive?.contentOrNull}." + notes
    }

    suspend fun reload(): String {
        status("reload")
        session()
        currentBrowser().cefBrowser.reload()
        delay(300)
        waitForLoad()
        return pageSummary()
    }

    suspend fun snapshot(maxLines: Int): String {
        status("snapshot")
        val tree = evaluateValue(PageScripts.snapshot(maxLines), briefErrors = true).asText()
        return pageSummary() + "\n\n" + tree
    }

    suspend fun click(ref: String, doubleClick: Boolean): String {
        status("click $ref")
        val point = evaluateValue(PageScripts.point(ref), briefErrors = true) as? JsonObject ?: throw CdpException("Could not locate $ref")
        val x = point["x"]!!.jsonPrimitive.doubleOrNull ?: 0.0
        val y = point["y"]!!.jsonPrimitive.doubleOrNull ?: 0.0
        mouseClick(x, y, if (doubleClick) 2 else 1)
        delay(250)
        waitForLoad(timeoutMs = 5_000, failOnTimeout = false)
        return buildString {
            append("Clicked ").append(point.str("target")).append(" [ref=").append(ref).append(']')
            point.str("covered")?.let { append("\nWarning: the element was covered by ").append(it).append(" at the click point.") }
        }
    }

    suspend fun type(ref: String, text: String, submit: Boolean, clear: Boolean): String {
        status("type into $ref")
        val point = evaluateValue(PageScripts.point(ref), briefErrors = true) as? JsonObject ?: throw CdpException("Could not locate $ref")
        mouseClick(point["x"]!!.jsonPrimitive.doubleOrNull ?: 0.0, point["y"]!!.jsonPrimitive.doubleOrNull ?: 0.0, 1)
        val s = session()
        if (clear) {
            evaluateValue(PageScripts.selectAll(ref), briefErrors = true)
            if (text.isEmpty()) pressKeyInternal("Backspace")
        }
        if (text.isNotEmpty()) s.call("Input.insertText", buildJsonObject { put("text", text) })
        if (submit) {
            pressKeyInternal("Enter")
            delay(250)
            waitForLoad(timeoutMs = 5_000, failOnTimeout = false)
        }
        return "Typed ${text.length} characters into ${point.str("target")} [ref=$ref]" + if (submit) " and pressed Enter" else ""
    }

    suspend fun selectOption(ref: String, values: List<String>): String {
        status("select in $ref")
        val selected = evaluateValue(PageScripts.selectOption(ref, values), briefErrors = true)
        return "Selected $selected in [ref=$ref]"
    }

    suspend fun pressKey(key: String): String {
        status("press $key")
        pressKeyInternal(key)
        delay(150)
        return "Pressed $key"
    }

    suspend fun evaluate(expression: String): String {
        status("evaluate")
        val value = evaluateValue(expression)
        return when (value) {
            null -> "undefined"
            is JsonPrimitive -> if (value.isString) value.content else value.toString()
            else -> value.toString()
        }
    }

    suspend fun screenshot(fullPage: Boolean): String {
        status("screenshot")
        val s = session()
        val params = buildJsonObject {
            put("format", "png")
            if (fullPage) {
                val metrics = s.call("Page.getLayoutMetrics")
                val size = (metrics["cssContentSize"] ?: metrics["contentSize"]) as? JsonObject
                val width = size?.get("width")?.jsonPrimitive?.doubleOrNull
                val height = size?.get("height")?.jsonPrimitive?.doubleOrNull
                if (width != null && height != null) {
                    put("captureBeyondViewport", true)
                    put("clip", buildJsonObject {
                        put("x", 0); put("y", 0)
                        put("width", width); put("height", minOf(height, 16_000.0))
                        put("scale", 1)
                    })
                }
            }
        }
        val data = s.call("Page.captureScreenshot", params, timeoutMs = 25_000).str("data")
            ?: throw CdpException("Screenshot returned no data")
        val bytes = Base64.getDecoder().decode(data)
        val dir = Path.of(System.getProperty("java.io.tmpdir"), "agent-browser", "screenshots")
        Files.createDirectories(dir)
        pruneScreenshots(dir)
        val file = dir.resolve("screenshot-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".png")
        Files.write(file, bytes)
        return "Saved screenshot of ${currentUrl()} to:\n$file\n\nOpen this PNG file with your file-reading tool to view it."
    }

    suspend fun waitFor(text: String?, textGone: String?, seconds: Double?): String {
        status("wait")
        if (text == null && textGone == null) {
            delay(((seconds ?: 1.0) * 1000).toLong())
            return "Waited ${seconds ?: 1.0}s"
        }
        val timeoutMs = ((seconds ?: 10.0) * 1000).toLong()
        val check = buildString {
            append("(() => { const t = document.body ? document.body.innerText : ''; return ")
            val parts = mutableListOf<String>()
            text?.let { parts += "t.includes(${PageScripts.js(it)})" }
            textGone?.let { parts += "!t.includes(${PageScripts.js(it)})" }
            append(parts.joinToString(" && ")).append("; })()")
        }
        try {
            withTimeout(timeoutMs) {
                while (evaluateValue(check)?.jsonPrimitive?.contentOrNull != "true") delay(200)
            }
        }
        catch (_: TimeoutCancellationException) {
            throw CdpException("Timed out after ${timeoutMs / 1000.0}s waiting for " +
                listOfNotNull(text?.let { "\"$it\" to appear" }, textGone?.let { "\"$it\" to disappear" }).joinToString(" and "))
        }
        return "Condition met"
    }

    fun consoleMessages(level: String?, clear: Boolean): String {
        val order = listOf("debug", "log", "info", "warning", "error")
        val min = level?.lowercase()?.let { order.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        val entries = events.consoleEntries().filter { order.indexOf(it.level).coerceAtLeast(1) >= min }
        if (clear) events.clearConsole()
        if (entries.isEmpty()) return "No console messages."
        return entries.joinToString("\n") { e ->
            "[${e.level}] ${e.text}" + (e.location?.let { " ($it)" } ?: "")
        }
    }

    fun networkRequests(urlFilter: String?, onlyFailed: Boolean): String {
        val entries = events.networkEntries()
            .filter { urlFilter.isNullOrEmpty() || it.url.contains(urlFilter, ignoreCase = true) }
            .filter { !onlyFailed || it.failure != null || (it.status ?: 0) >= 400 }
        if (entries.isEmpty()) return "No matching network requests since the last navigation."
        return entries.joinToString("\n") { e ->
            val outcome = e.failure?.let { "FAILED ($it)" } ?: e.status?.toString() ?: "pending"
            "${e.method} ${e.url} => $outcome" + (e.resourceType?.let { " [$it]" } ?: "")
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun currentBrowser(): JBCefBrowser = browser ?: throw CdpException("The Agent Browser is not open")

    /**
     * Evaluates [expression] in the page. With [briefErrors], only the first line of a JavaScript error is
     * reported (used for the injected helpers, whose stack traces are noise to the agent).
     */
    private suspend fun evaluateValue(
        expression: String,
        timeoutMs: Long = 15_000,
        briefErrors: Boolean = false,
    ): JsonElement? {
        val result = session().call("Runtime.evaluate", timeoutMs = timeoutMs, params = buildJsonObject {
            put("expression", expression)
            put("returnByValue", true)
            put("awaitPromise", true)
            put("userGesture", true)
        })
        (result["exceptionDetails"] as? JsonObject)?.let { details ->
            val description = (details["exception"] as? JsonObject)?.str("description") ?: details.str("text")
                ?: "JavaScript error"
            throw CdpException(if (briefErrors) description.lineSequence().first().removePrefix("Error: ") else description)
        }
        val remote = result["result"] as? JsonObject ?: return null
        return when {
            remote.containsKey("value") -> remote["value"].takeUnless { it is JsonNull } ?: JsonNull
            remote.str("type") == "undefined" -> null
            else -> JsonPrimitive(remote.str("description") ?: remote.str("type"))
        }
    }

    private fun JsonElement?.asText(): String = when (this) {
        null -> ""
        is JsonPrimitive -> contentOrNull ?: ""
        else -> toString()
    }

    private suspend fun currentUrl(): String = evaluateValue("location.href").asText()

    private suspend fun pageSummary(): String {
        val info = evaluateValue("({url: location.href, title: document.title})") as? JsonObject
        val vp = viewport?.let { "\nViewport: ${it.describe()}" } ?: ""
        return "URL: ${info?.str("url")}\nTitle: ${info?.str("title")}$vp"
    }

    private suspend fun waitForLoad(timeoutMs: Long = 12_000, failOnTimeout: Boolean = true) {
        try {
            withTimeout(timeoutMs) {
                while (runCatching { evaluateValue("document.readyState", timeoutMs = 2_000).asText() }.getOrNull() != "complete") {
                    delay(100)
                }
            }
        }
        catch (e: TimeoutCancellationException) {
            if (failOnTimeout) throw CdpException("Page did not finish loading within ${timeoutMs / 1000}s")
        }
    }

    private suspend fun mouseClick(x: Double, y: Double, clickCount: Int) {
        val s = session()
        s.call("Input.dispatchMouseEvent", mouse("mouseMoved", x, y, 0, 0))
        for (i in 1..clickCount) {
            s.call("Input.dispatchMouseEvent", mouse("mousePressed", x, y, i, 1))
            s.call("Input.dispatchMouseEvent", mouse("mouseReleased", x, y, i, 0))
        }
    }

    private fun mouse(type: String, x: Double, y: Double, clickCount: Int, buttons: Int) = buildJsonObject {
        put("type", type)
        put("x", x)
        put("y", y)
        put("button", if (type == "mouseMoved") "none" else "left")
        put("buttons", buttons)
        put("clickCount", clickCount)
    }

    private suspend fun pressKeyInternal(key: String) {
        val s = session()
        val def = KEYS.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
        val (keyName, code, keyCode, text) = when {
            def != null -> def
            key.length == 1 -> KeyDef(key, "Key" + key.uppercase(), key.uppercase()[0].code, key)
            else -> throw CdpException("Unsupported key \"$key\". Use a single character or one of: ${KEYS.keys.joinToString()}")
        }
        val base = { type: String ->
            buildJsonObject {
                put("type", type)
                put("key", keyName)
                put("code", code)
                put("windowsVirtualKeyCode", keyCode)
                put("nativeVirtualKeyCode", keyCode)
                if (type == "keyDown" && text != null) {
                    put("text", text)
                    put("unmodifiedText", text)
                }
            }
        }
        s.call("Input.dispatchKeyEvent", base(if (text != null) "keyDown" else "rawKeyDown"))
        s.call("Input.dispatchKeyEvent", base("keyUp"))
    }

    private fun pruneScreenshots(dir: Path) {
        runCatching {
            Files.list(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).skip(50).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private fun normalizeUrl(url: String): String {
        val trimmed = url.trim()
        return when {
            Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(trimmed) -> trimmed
            Regex("^(about|data|javascript|blob):", RegexOption.IGNORE_CASE).containsMatchIn(trimmed) -> trimmed
            Regex("^(localhost|127\\.|\\[::1]|0\\.0\\.0\\.0|[^/]+\\.(localhost|test))(:|/|$)").containsMatchIn(trimmed) -> "http://$trimmed"
            else -> "https://$trimmed"
        }
    }

    override fun dispose() {
        session?.close()
        session = null
        browser = null
    }

    private data class Viewport(val width: Int, val height: Int, val mobile: Boolean) {
        fun describe() = "${width}x$height" + if (mobile) " (mobile, touch)" else ""
    }

    private data class KeyDef(val key: String, val code: String, val keyCode: Int, val text: String?)

    companion object {
        const val TOOL_WINDOW_ID = "Agent Browser"

        fun getInstance(project: Project): AgentBrowserService = project.service()

        private const val MIN_SIZE = 200
        private const val MAX_WIDTH = 3840
        private const val MAX_HEIGHT = 4320

        private val PRESETS = linkedMapOf(
            "mobile" to Viewport(375, 812, mobile = true),
            "tablet" to Viewport(768, 1024, mobile = true),
            "laptop" to Viewport(1366, 768, mobile = false),
            "desktop" to Viewport(1920, 1080, mobile = false),
        )

        private val KEYS = mapOf(
            "Enter" to KeyDef("Enter", "Enter", 13, "\r"),
            "Tab" to KeyDef("Tab", "Tab", 9, null),
            "Escape" to KeyDef("Escape", "Escape", 27, null),
            "Backspace" to KeyDef("Backspace", "Backspace", 8, null),
            "Delete" to KeyDef("Delete", "Delete", 46, null),
            "Space" to KeyDef(" ", "Space", 32, " "),
            "ArrowUp" to KeyDef("ArrowUp", "ArrowUp", 38, null),
            "ArrowDown" to KeyDef("ArrowDown", "ArrowDown", 40, null),
            "ArrowLeft" to KeyDef("ArrowLeft", "ArrowLeft", 37, null),
            "ArrowRight" to KeyDef("ArrowRight", "ArrowRight", 39, null),
            "Home" to KeyDef("Home", "Home", 36, null),
            "End" to KeyDef("End", "End", 35, null),
            "PageUp" to KeyDef("PageUp", "PageUp", 33, null),
            "PageDown" to KeyDef("PageDown", "PageDown", 34, null),
        ) + (1..12).associate { "F$it" to KeyDef("F$it", "F$it", 111 + it, null) }
    }
}
