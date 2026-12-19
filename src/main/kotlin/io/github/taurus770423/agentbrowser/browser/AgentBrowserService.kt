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
import com.intellij.ui.jcef.JBCefBrowserBuilder
import java.awt.Color
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import io.github.taurus770423.agentbrowser.settings.AgentBrowserSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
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

    /**
     * Size of the browser component, in CSS pixels; null makes it fill the tool window. The embedded browser only
     * renders an area the size of its component (anything beyond comes out blank or tiled in screenshots, and
     * Emulation.setDeviceMetricsOverride cannot enlarge it), so viewports are emulated by resizing the component.
     */
    @Volatile
    private var renderSize: Dimension? = null
    private val renderSizeListeners = CopyOnWriteArrayList<(Dimension?) -> Unit>()

    /** Whether a mobile Emulation.setDeviceMetricsOverride is active (clearing one that is not set never answers). */
    @Volatile
    private var metricsOverride = false

    /** CSS media the agent set with [emulateMedia]; null means none (the settings' default scheme still applies). */
    @Volatile
    private var media: MediaEmulation? = null

    /** The settings' default color scheme last applied to the session, to notice when the user changes it. */
    @Volatile
    private var appliedDefaultScheme: String? = null

    /** The colour Chrome would paint behind the current page (see [syncCanvas]). */
    @Volatile
    private var canvasColor: Color = Color.WHITE
    private val sessionMutex = Mutex()

    /** Ref prefixes of iframes (f1, f2, ...) by CDP frame id and back; kept for the session so refs stay stable. */
    private val framePrefixes = HashMap<String, String>()
    private val prefixFrames = HashMap<String, String>()
    private val statusListeners = CopyOnWriteArrayList<(String) -> Unit>()

    // ---------------------------------------------------------------- browser & session

    /** Returns the browser, creating it on first use. Must be called on the EDT. */
    fun browser(): JBCefBrowser {
        browser?.let { if (!it.isDisposed) return it }
        check(JBCefApp.isSupported()) { "JCEF is not supported in this IDE runtime" }
        val builder = JBCefBrowser.createBuilder()
            .setUrl("about:blank")
            .setCreateImmediately(true)
            .setEnableOpenDevToolsMenuItem(true)
        val created = CanvasBackgroundBrowser(builder)
        paintBackground(created, canvasColor)
        Disposer.register(this, created)
        browser = created
        return created
    }

    fun addStatusListener(parent: Disposable, listener: (String) -> Unit) {
        statusListeners += listener
        Disposer.register(parent) { statusListeners -= listener }
    }

    private fun status(text: String) = statusListeners.forEach { it(text) }

    /** Called on the EDT with the size the browser component should have (null: fill the tool window). */
    fun addRenderSizeListener(parent: Disposable, listener: (Dimension?) -> Unit) {
        renderSizeListeners += listener
        Disposer.register(parent) { renderSizeListeners -= listener }
        listener(renderSize)
    }

    /**
     * Resizes the browser component and waits until the page renders at that size. Returns the size the page
     * reports when it does not match (e.g. the tool window is hidden), or null.
     */
    private suspend fun setRenderSize(size: Dimension?): Dimension? {
        // Already filling the tool window: nothing will change, so there is nothing to wait for.
        if (size == null && renderSize == null) return null
        val before = outerSize()
        withContext(Dispatchers.EDT) {
            renderSize = size
            renderSizeListeners.forEach { it(size) }
        }
        // The component resizes the browser after a short debounce, so the old size can persist for a while.
        val deadline = System.currentTimeMillis() + 5_000
        var last: Dimension? = null
        var stable = 0
        while (System.currentTimeMillis() < deadline) {
            delay(100)
            val now = outerSize() ?: continue
            if (size != null && now == size) return null
            stable = if (now == last) stable + 1 else 0
            last = now
            // Filling the tool window: wait until the size has changed and settled.
            if (size == null && now != before && stable >= 3) return null
        }
        return if (size != null) last else null
    }

    /** The size the browser actually renders at; outerWidth/outerHeight are not changed by the mobile emulation. */
    private suspend fun outerSize(): Dimension? {
        val v = runCatching { evaluateValue("[outerWidth, outerHeight]", timeoutMs = 2_000, briefErrors = true) }.getOrNull()
            as? kotlinx.serialization.json.JsonArray ?: return null
        val w = v.getOrNull(0)?.jsonPrimitive?.doubleOrNull?.toInt() ?: return null
        val h = v.getOrNull(1)?.jsonPrimitive?.doubleOrNull?.toInt() ?: return null
        return Dimension(w, h)
    }

    /** Makes the tool window visible and returns a ready CDP session. */
    private suspend fun session(): CdpSession = sessionMutex.withLock {
        val b = withContext(Dispatchers.EDT) {
            ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.show()
            browser()
        }
        session?.let {
            if (!it.isClosed) {
                if (appliedDefaultScheme != settingsScheme()) applyMedia(it)
                return it
            }
        }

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
                    // Answer alert/confirm/prompt in the page itself: JCEF's dialog handler is not called when
                    // the browser runs out of process, and the dialogs must never block the agent.
                    for (script in listOf(PageScripts.DIALOGS, PageScripts.DRAG_HOOK)) {
                        candidate.call("Page.addScriptToEvaluateOnNewDocument", buildJsonObject { put("source", script) })
                        candidate.call("Runtime.evaluate", buildJsonObject { put("expression", script) })
                    }
                    metricsOverride = false
                    viewport?.let { applyViewportEmulation(candidate, it) }
                    applyMedia(candidate)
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
            applyViewportEmulation(s, null)
            setRenderSize(null)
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
        applyViewportEmulation(s, target)
        viewport = target
        val mismatch = setRenderSize(Dimension(target.width, target.height))
        delay(100)
        return "Viewport set to ${target.describe()}.\n" + measuredViewport(target) +
            (mismatch?.let { "\nWarning: the browser renders at ${it.width}x${it.height} instead; make sure the Agent Browser tool window is open." } ?: "")
    }

    /** Mobile viewport rules and touch; the size itself comes from [setRenderSize] (0 keeps the real size). */
    private suspend fun applyViewportEmulation(s: CdpSession, vp: Viewport?) {
        val mobile = vp?.mobile == true
        // An Emulation command that changes nothing (setting the override again, clearing one that is not set)
        // is never answered by the embedded browser, so only send real changes, and do not fail on a silent one.
        if (mobile != metricsOverride) {
            if (mobile) {
                emulationCall(s, "Emulation.setDeviceMetricsOverride", buildJsonObject {
                    put("width", 0)
                    put("height", 0)
                    put("deviceScaleFactor", 0)
                    put("mobile", true)
                })
            }
            else {
                emulationCall(s, "Emulation.clearDeviceMetricsOverride")
            }
            metricsOverride = mobile
        }
        emulationCall(s, "Emulation.setTouchEmulationEnabled", buildJsonObject {
            put("enabled", mobile)
            if (mobile) put("maxTouchPoints", 5)
        })
    }

    private suspend fun emulationCall(s: CdpSession, method: String, params: JsonObject = buildJsonObject { }) {
        try {
            s.call(method, params, timeoutMs = 3_000)
        }
        catch (e: CdpException) {
            if (e.cause !is TimeoutCancellationException) throw e
            thisLogger().info("$method was not answered; assuming it took effect")
        }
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

    suspend fun hover(ref: String): String {
        status("hover $ref")
        val point = locate(ref, PageScripts.point(ref))
        val x = point["x"]!!.jsonPrimitive.doubleOrNull ?: 0.0
        val y = point["y"]!!.jsonPrimitive.doubleOrNull ?: 0.0
        session().call("Input.dispatchMouseEvent", mouse("mouseMoved", x, y, 0, 0))
        delay(300) // let CSS transitions and hover handlers (menus, tooltips) run
        return buildString {
            append("Hovering over ").append(point.str("target")).append(" [ref=").append(ref).append(']')
            append("\nThe pointer stays there until another click or hover. Take a snapshot or screenshot to check the hover state.")
            point.str("covered")?.let { append("\nWarning: the element was covered by ").append(it).append(" at its center.") }
        }
    }

    /** Sets how the next alert, confirm or prompt in the current page is answered. */
    suspend fun handleNextDialog(accept: Boolean, promptText: String?): String {
        val response = buildJsonObject {
            put("accept", accept)
            promptText?.let { put("text", it) }
        }
        evaluateValue("window.__agentBrowserNextDialog = $response, true", briefErrors = true)
        return "The next dialog in this page will be ${if (accept) "accepted" else "dismissed (an alert can only be closed with OK)"}" +
            (promptText?.let { " with prompt text \"$it\"" } ?: "") + ". Now trigger it (e.g. with browser_click).\n" +
            recentDialogsText()
    }

    /**
     * Emulates CSS media features. Each argument left null keeps its current value; [reset] clears everything.
     */
    suspend fun emulateMedia(colorScheme: String?, reducedMotion: String?, mediaType: String?, reset: Boolean): String {
        val s = session()
        if (reset) {
            status("media: reset")
            media = null
            applyMedia(s)
            syncCanvas()
            return "Media emulation cleared; color scheme: ${colorSchemeText()}.\n" + measuredMedia()
        }
        fun pick(name: String, value: String?, allowed: Set<String>): String? {
            val v = value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            if (v !in allowed) throw CdpException("Invalid $name \"$value\". Use one of: ${allowed.joinToString()}.")
            return v
        }
        val current = media ?: MediaEmulation(null, null, null)
        val target = MediaEmulation(
            colorScheme = pick("colorScheme", colorScheme, setOf("light", "dark")) ?: current.colorScheme,
            reducedMotion = pick("reducedMotion", reducedMotion, setOf("reduce", "no-preference")) ?: current.reducedMotion,
            mediaType = pick("media", mediaType, setOf("screen", "print")) ?: current.mediaType,
        )
        if (target == MediaEmulation(null, null, null)) {
            throw CdpException("Give colorScheme (light, dark), reducedMotion (reduce, no-preference), media (screen, print), or reset.")
        }
        status("media ${target.describe()}")
        media = target
        applyMedia(s)
        syncCanvas()
        delay(150)
        return "Emulating ${target.describe()}.\n" + measuredMedia()
    }

    /** The settings' default scheme, or null to follow the system. */
    private fun settingsScheme(): String? =
        AgentBrowserSettings.getInstance().defaultColorScheme.takeIf { it != AgentBrowserSettings.SYSTEM }

    /** Applies the agent's media emulation on top of the settings' default color scheme. */
    private suspend fun applyMedia(s: CdpSession) {
        val m = media
        val default = settingsScheme()
        val scheme = m?.colorScheme ?: default
        s.call("Emulation.setEmulatedMedia", buildJsonObject {
            put("media", m?.mediaType ?: "")
            put("features", kotlinx.serialization.json.buildJsonArray {
                scheme?.let { add(buildJsonObject { put("name", "prefers-color-scheme"); put("value", it) }) }
                m?.reducedMotion?.let { add(buildJsonObject { put("name", "prefers-reduced-motion"); put("value", it) }) }
            })
        })
        appliedDefaultScheme = default
    }

    private fun colorSchemeText(): String = media?.colorScheme?.let { "$it (set by browser_emulate_media)" }
        ?: settingsScheme()?.let { "$it (Settings default)" }
        ?: "follows the system (Settings)"

    private suspend fun measuredMedia(): String {
        val m = evaluateValue(
            "({dark: matchMedia('(prefers-color-scheme: dark)').matches, " +
                "reduce: matchMedia('(prefers-reduced-motion: reduce)').matches, " +
                "print: matchMedia('print').matches})"
        ) as? JsonObject ?: return ""
        fun b(k: String) = m[k]?.jsonPrimitive?.contentOrNull
        return "Page reports matchMedia: prefers-color-scheme: dark=${b("dark")}, " +
            "prefers-reduced-motion: reduce=${b("reduce")}, print=${b("print")}."
    }

    /** Plugin version, settings and the browser's current state, without opening the browser. */
    suspend fun statusReport(): String = buildString {
        val version = com.intellij.ide.plugins.PluginManager.getPluginByClass(AgentBrowserService::class.java)?.version
        appendLine("Agent Browser plugin version: ${version ?: "unknown"}")
        appendLine("IDE: ${com.intellij.openapi.application.ApplicationInfo.getInstance().fullApplicationName}")
        appendLine("browser_evaluate allowed: ${AgentBrowserSettings.getInstance().allowEvaluate}")
        appendLine("Viewport: ${viewport?.describe() ?: "fits the tool window"}")
        appendLine("Color scheme: ${colorSchemeText()}")
        appendLine("Media emulation: ${media?.describe()?.takeIf { it.isNotEmpty() } ?: "none"}")
        appendLine("Screenshots folder: ${screenshotDir()} (newest $MAX_SCREENSHOTS kept)")
        val open = session?.takeIf { !it.isClosed } != null
        if (open) {
            val info = runCatching { evaluateValue("({url: location.href, title: document.title})", timeoutMs = 3_000) as? JsonObject }.getOrNull()
            appendLine("Page: ${info?.str("url")} (${info?.str("title")})")
            appendLine("Requests in flight: ${events.pendingRequests().size}")
            val next = runCatching { evaluateValue("window.__agentBrowserNextDialog || null", timeoutMs = 3_000) as? JsonObject }.getOrNull()
            appendLine("Next dialog: " + when (next) {
                null -> "default (alert: OK, confirm and prompt: Cancel)"
                else -> if (next["accept"]?.jsonPrimitive?.contentOrNull == "true") "accept" else "dismiss"
            })
        }
        else {
            appendLine("Page: browser not opened yet (browser_navigate opens it)")
        }
        append(recentDialogsText())
    }.trimEnd()

    private fun recentDialogsText(): String {
        val dialogs = events.consoleEntries().map { it.text }.filter { it.startsWith(DIALOG_PREFIX) }.takeLast(10)
        return if (dialogs.isEmpty()) "No dialogs so far." else "Recent dialogs:\n" + dialogs.joinToString("\n") { "- " + it.removePrefix(DIALOG_PREFIX).trim() }
    }

    suspend fun reload(ignoreCache: Boolean = false): String {
        status(if (ignoreCache) "reload (ignore cache)" else "reload")
        session()
        events.clearNetwork()
        val cef = currentBrowser().cefBrowser
        if (ignoreCache) cef.reloadIgnoreCache() else cef.reload()
        delay(300)
        waitForLoad()
        return pageSummary()
    }

    suspend fun snapshot(maxLines: Int): String {
        status("snapshot")
        val out = mutableListOf<String>()
        var hidden = 0
        var truncated = false

        // Walks one frame's document, then each iframe in it: the page's own script runs in every frame, so
        // cross-origin frames can be read too, as long as they run in the same browser process.
        suspend fun walk(contextId: Int?, prefix: String, indent: String, depth: Int) {
            val budget = (maxLines - out.size).coerceAtLeast(0)
            val result = evaluateValue(PageScripts.snapshot(budget, prefix), contextId = contextId, briefErrors = true) as? JsonObject
                ?: return
            hidden += result["hidden"]?.jsonPrimitive?.intOrNull ?: 0
            if (result["truncated"]?.jsonPrimitive?.contentOrNull == "true") truncated = true
            for (element in (result["lines"] as? JsonArray).orEmpty()) {
                val line = element.jsonPrimitive.content
                val slot = FRAME_SLOT.find(line)
                if (slot == null) {
                    out += indent + line
                    continue
                }
                val head = indent + line.removeRange(slot.range)
                val frameId = runCatching { frameIdOfSlot(contextId, slot.groupValues[1].toInt()) }.getOrNull()
                val frameContext = frameId?.let { events.contextOf(it) }
                when {
                    frameId == null || frameContext == null -> out += "$head (its contents cannot be read: the frame " +
                        "runs in another process, as cross-site frames may, or has not loaded)"
                    depth >= MAX_FRAME_DEPTH -> out += "$head (frames nested too deep to show)"
                    else -> {
                        out += head
                        val lead = line.takeWhile { it == ' ' }
                        walk(frameContext, prefixFor(frameId), "$indent$lead  ", depth + 1)
                    }
                }
            }
        }

        walk(null, "", "", 0)
        // Each frame's lines were counted against what was left when it started, so the total can run over.
        if (out.size > maxLines) {
            hidden += out.drop(maxLines).count { it.contains("[ref=") }
            while (out.size > maxLines) out.removeAt(out.lastIndex)
            truncated = true
        }
        if (truncated) {
            out += "… (truncated at $maxLines lines" +
                (if (hidden > 0) "; $hidden more interactive elements not shown: raise maxLines to see them" else "") + ")"
        }
        return pageSummary() + "\n\n" + out.joinToString("\n")
    }

    /**
     * Runs [action] (a click or Enter in the frame with [contextId], null for the top page) and reports the fields a form submission it started found
     * invalid, as the browser does with its message bubble, which the agent cannot read. Empty when none were.
     */
    private suspend fun watchingInvalid(contextId: Int?, action: suspend () -> Unit): String {
        runCatching { evaluateValue(PageScripts.watchInvalid(), contextId = contextId, briefErrors = true) }
        action()
        // A submission that went through may have replaced the page, and the list with it: then nothing was invalid.
        val found = runCatching {
            evaluateValue(PageScripts.takeInvalid(), contextId = contextId, timeoutMs = 2_000, briefErrors = true) as? JsonArray
        }.getOrNull().orEmpty().mapNotNull { it as? JsonObject }
        if (found.isEmpty()) return ""
        val listed = found.take(5).joinToString("; ") { f ->
            f.str("target").orEmpty() + (f.str("message")?.takeIf { it.isNotEmpty() }?.let { ": \"$it\"" } ?: "")
        }
        val more = if (found.size > 5) "; and ${found.size - 5} more" else ""
        val count = if (found.size == 1) "1 field is" else "${found.size} fields are"
        return "\nThe form was not submitted: $count invalid: $listed$more. Take a snapshot to see each field's [invalid] state."
    }

    /** The CDP frame id of the iframe behind a `[frame-slot=N]` marker in the frame with [contextId]. */
    private suspend fun frameIdOfSlot(contextId: Int?, slot: Int): String? {
        val s = session()
        val result = s.call("Runtime.evaluate", buildJsonObject {
            put("expression", PageScripts.frameSlot(slot))
            contextId?.let { put("contextId", it) }
        })
        val objectId = (result["result"] as? JsonObject)?.str("objectId") ?: return null
        try {
            val node = s.call("DOM.describeNode", buildJsonObject { put("objectId", objectId) })["node"] as? JsonObject
            return node?.str("frameId")
        }
        finally {
            s.send("Runtime.releaseObject", buildJsonObject { put("objectId", objectId) })
        }
    }

    /**
     * The ref prefix of a frame. Frames that are gone give up their prefix, so numbering starts again at f1 on a
     * new page; a stale ref then names a different frame, where it is not found, as refs on the top page are.
     */
    private fun prefixFor(frameId: String): String = synchronized(framePrefixes) {
        framePrefixes[frameId]?.let { return it }
        framePrefixes.entries.removeIf { (id, prefix) -> (events.contextOf(id) == null).also { gone -> if (gone) prefixFrames.remove(prefix) } }
        val prefix = generateSequence(1) { it + 1 }.map { "f$it" }.first { it !in prefixFrames }
        framePrefixes[frameId] = prefix
        prefixFrames[prefix] = frameId
        prefix
    }

    /** Where a ref lives: the JavaScript context of its frame (null for the top page) and the frame's id. */
    private data class RefFrame(val contextId: Int?, val frameId: String?)

    private fun frameOf(ref: String): RefFrame {
        val prefix = FRAME_REF.find(ref.trim())?.groupValues?.get(1) ?: return RefFrame(null, null)
        val frameId = synchronized(framePrefixes) { prefixFrames[prefix] }
            ?: throw CdpException("Element ref \"$ref\" not found. Take a new browser_snapshot.")
        val contextId = events.contextOf(frameId)
            ?: throw CdpException("The frame of ref \"$ref\" is gone or has reloaded. Take a new browser_snapshot.")
        return RefFrame(contextId, frameId)
    }

    /**
     * The top-left corner of a frame's content box in the top page's viewport, to turn points the frame's own
     * scripts measure into points for the mouse. Zero for the top page.
     */
    private suspend fun frameOffset(frame: RefFrame): Pair<Double, Double> {
        val frameId = frame.frameId ?: return 0.0 to 0.0
        val s = session()
        val owner = s.call("DOM.getFrameOwner", buildJsonObject { put("frameId", frameId) })
        val backendNodeId = owner["backendNodeId"]?.jsonPrimitive?.intOrNull
            ?: throw CdpException("Could not find the iframe element of frame $frameId")
        val model = s.call("DOM.getBoxModel", buildJsonObject { put("backendNodeId", backendNodeId) })["model"] as? JsonObject
            ?: throw CdpException("The iframe has no layout box (it may be hidden)")
        val content = model["content"] as? JsonArray ?: throw CdpException("The iframe has no layout box")
        return content[0].jsonPrimitive.doubleOrNull!! to content[1].jsonPrimitive.doubleOrNull!!
    }

    /**
     * Runs a page helper for [ref] in the ref's own frame and moves the points it returns (x, y, and the same
     * inside from and to) from the frame's viewport to the top page's.
     */
    private suspend fun locate(ref: String, script: String): JsonObject {
        val frame = frameOf(ref)
        val result = evaluateValue(script, contextId = frame.contextId, briefErrors = true) as? JsonObject
            ?: throw CdpException("Could not locate $ref")
        if (frame.frameId == null) return result
        val (ox, oy) = frameOffset(frame)
        fun shift(o: JsonObject): JsonObject = JsonObject(o.mapValues { (k, v) ->
            when {
                k == "x" -> JsonPrimitive((v.jsonPrimitive.doubleOrNull ?: 0.0) + ox)
                k == "y" -> JsonPrimitive((v.jsonPrimitive.doubleOrNull ?: 0.0) + oy)
                v is JsonObject && (k == "from" || k == "to") -> shift(v)
                else -> v
            }
        })
        return shift(result)
    }

    suspend fun click(ref: String, doubleClick: Boolean): String {
        status("click $ref")
        val point = locate(ref, PageScripts.point(ref))
        val x = point["x"]!!.jsonPrimitive.doubleOrNull ?: 0.0
        val y = point["y"]!!.jsonPrimitive.doubleOrNull ?: 0.0
        val invalid = watchingInvalid(frameOf(ref).contextId) {
            mouseClick(x, y, if (doubleClick) 2 else 1)
            delay(250)
        }
        waitForLoad(timeoutMs = 5_000, failOnTimeout = false)
        return buildString {
            append("Clicked ").append(point.str("target")).append(" [ref=").append(ref).append(']')
            point.str("covered")?.let { append("\nWarning: the element was covered by ").append(it).append(" at the click point.") }
            append(invalid)
        }
    }

    /**
     * Drags one element onto another with the real mouse: press on the source, move to the target in steps,
     * release. A drag the page starts with HTML5 drag and drop (draggable elements) is caught and finished with
     * drag events at the target, since the embedded browser cannot run a native drag itself.
     */
    suspend fun drag(fromRef: String, toRef: String): String {
        status("drag $fromRef to $toRef")
        val s = session()
        if (frameOf(fromRef) != frameOf(toRef)) {
            throw CdpException("$fromRef and $toRef are in different frames; a drag must start and end in the same frame.")
        }
        val points = locate(fromRef, PageScripts.dragPoints(fromRef, toRef))
        val from = points["from"] as JsonObject
        val to = points["to"] as JsonObject
        val x0 = from["x"]!!.jsonPrimitive.doubleOrNull ?: 0.0
        val y0 = from["y"]!!.jsonPrimitive.doubleOrNull ?: 0.0
        val x1 = to["x"]!!.jsonPrimitive.doubleOrNull ?: 0.0
        val y1 = to["y"]!!.jsonPrimitive.doubleOrNull ?: 0.0

        events.interceptedDrag = null
        // Catch HTML5 drags for the length of this drag only, so the user's own drags in the panel still work.
        s.send("Input.setInterceptDrags", buildJsonObject { put("enabled", true) })
        var html5 = false
        try {
            s.call("Input.dispatchMouseEvent", mouse("mouseMoved", x0, y0, 0, 0))
            s.call("Input.dispatchMouseEvent", mouse("mousePressed", x0, y0, 1, 1))
            delay(50)
            // Move in steps, as a hand would: libraries wait for a few pixels of movement before a drag starts,
            // and an HTML5 drag starts on the first moves.
            val steps = 12
            for (i in 1..steps) {
                val f = i.toDouble() / steps
                s.call("Input.dispatchMouseEvent", mouse("mouseMoved", x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0, 1))
                delay(16)
                val data = events.interceptedDrag
                if (data != null) {
                    html5 = true
                    val drag = { type: String -> buildJsonObject {
                        put("type", type)
                        put("x", x1)
                        put("y", y1)
                        put("data", data)
                    } }
                    s.call("Input.dispatchDragEvent", drag("dragEnter"))
                    delay(16)
                    s.call("Input.dispatchDragEvent", drag("dragOver"))
                    delay(16)
                    s.call("Input.dispatchDragEvent", drag("drop"))
                    break
                }
            }
        }
        finally {
            runCatching { s.call("Input.dispatchMouseEvent", mouse("mouseReleased", x1, y1, 1, 0)) }
            s.send("Input.setInterceptDrags", buildJsonObject { put("enabled", false) })
            events.interceptedDrag = null
        }
        delay(250)
        waitForLoad(timeoutMs = 5_000, failOnTimeout = false)
        return buildString {
            append("Dragged ").append(from.str("target")).append(" [ref=").append(fromRef).append("] onto ")
            append(to.str("target")).append(" [ref=").append(toRef).append(']')
            append(if (html5) " (an HTML5 drag and drop)." else " (mouse and pointer events).")
            from.str("covered")?.let { append("\nWarning: the start was covered by ").append(it).append('.') }
            to.str("covered")?.let { append("\nWarning: the target was covered by ").append(it).append(" at the drop point.") }
            append("\nTake a snapshot to check the result.")
        }
    }

    /**
     * Scrolls the page, or the scroll box [ref] is in, with the real mouse wheel, so wheel and scroll handlers,
     * lazy loading and infinite feeds react as they would for a user. [direction] is up, down, left, right, top
     * or bottom; [amount] is in CSS pixels and defaults to most of the visible height or width.
     */
    suspend fun scroll(ref: String?, direction: String, amount: Int?): String {
        val dir = direction.trim().lowercase()
        if (dir !in setOf("up", "down", "left", "right", "top", "bottom")) {
            throw CdpException("Unknown direction \"$direction\". Use up, down, left, right, top or bottom.")
        }
        if (amount != null && amount <= 0) throw CdpException("amount must be a positive number of pixels.")
        status("scroll ${ref ?: "page"} $dir")
        val s = session()
        val frame = ref?.let { frameOf(it) } ?: RefFrame(null, null)
        val point = if (ref != null) locate(ref, PageScripts.scrollPoint(ref))
            else evaluateValue(PageScripts.scrollPoint(null), briefErrors = true) as? JsonObject
                ?: throw CdpException("Could not find what to scroll")
        fun JsonObject.num(key: String) = this[key]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val top0 = point.num("top"); val left0 = point.num("left")
        val maxTop = point.num("maxTop"); val maxLeft = point.num("maxLeft")
        val step = { size: Double -> (amount?.toDouble() ?: (size * 0.85)).coerceAtLeast(1.0) }
        val (dx, dy) = when (dir) {
            "down" -> 0.0 to step(point.num("height"))
            "up" -> 0.0 to -step(point.num("height"))
            "right" -> step(point.num("width")) to 0.0
            "left" -> -step(point.num("width")) to 0.0
            "top" -> 0.0 to -(top0 + 1000)
            else -> 0.0 to (maxTop - top0 + 1000)
        }
        val requestsBefore = events.requestCount()
        s.call("Input.dispatchMouseEvent", buildJsonObject {
            put("type", "mouseWheel")
            put("x", point.num("x"))
            put("y", point.num("y"))
            put("deltaX", dx)
            put("deltaY", dy)
            put("button", "none")
        })
        // Wheel scrolling may animate: wait until the position settles.
        var state = point
        var last: Pair<Double, Double>? = null
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            delay(100)
            state = evaluateValue(PageScripts.scrollState(ref), contextId = frame.contextId, briefErrors = true) as? JsonObject ?: break
            val now = state.num("top") to state.num("left")
            if (now == last) break
            last = now
        }
        delay(200)
        val top = state.num("top"); val left = state.num("left")
        val newMaxTop = state.num("maxTop"); val newMaxLeft = state.num("maxLeft")
        val vertical = dx == 0.0
        val moved = if (vertical) top - top0 else left - left0
        val pos = if (vertical) top else left
        val max = if (vertical) newMaxTop else newMaxLeft
        val inFrame = frame.frameId != null
        val target = point.str("target").let { if (inFrame && it == "the page") "the iframe's page" else it }
        return buildString {
            if (ref != null && point.str("target") == "the page") {
                append("$ref is not inside a scroll box, so ${if (inFrame) "the iframe's own page" else "the page"} was scrolled.\n")
            }
            val axis = if (vertical) "" else " horizontally"
            if (moved != 0.0) {
                val way = if (moved > 0) (if (vertical) "down" else "right") else (if (vertical) "up" else "left")
                append("Scrolled $target $way ${kotlin.math.abs(moved).toInt()}px")
            }
            else append("$target did not scroll$axis")
            append(": now at ${pos.toInt()} of ${max.toInt()}px")
            val rest = max - pos
            append(if (rest > 1) " (${rest.toInt()}px more ${if (vertical) "below" else "to the right"})." else " (at the end).")
            val room = when (dir) {
                "down", "bottom" -> maxTop - top0 > 1
                "up", "top" -> top0 > 0
                "right" -> maxLeft - left0 > 1
                else -> left0 > 0
            }
            if (moved == 0.0 && room) {
                append("\nThe wheel moved nothing; the page may handle the wheel itself or block scrolling here.")
            }
            if (vertical && newMaxTop > maxTop + 1) append("\nThe content grew by ${(newMaxTop - maxTop).toInt()}px while scrolling.")
            val started = events.requestCount() - requestsBefore
            if (started > 0) {
                append("\nThe page started $started network request${if (started > 1) "s" else ""} after the scroll " +
                    "(it may be loading more content): use browser_wait_for with networkIdle: true, then scroll again.")
            }
            else if (rest <= 1 && dir in setOf("down", "bottom")) {
                append("\nIf the page loads more as you scroll, wait for it with browser_wait_for and scroll again.")
            }
        }
    }

    suspend fun type(ref: String, text: String, submit: Boolean, clear: Boolean): String {
        status("type into $ref")
        val point = locate(ref, PageScripts.point(ref))
        mouseClick(point["x"]!!.jsonPrimitive.doubleOrNull ?: 0.0, point["y"]!!.jsonPrimitive.doubleOrNull ?: 0.0, 1)
        val s = session()
        if (clear) {
            evaluateValue(PageScripts.selectAll(ref), contextId = frameOf(ref).contextId, briefErrors = true)
            if (text.isEmpty()) pressKeyInternal("Backspace")
        }
        if (text.isNotEmpty()) s.call("Input.insertText", buildJsonObject { put("text", text) })
        var invalid = ""
        if (submit) {
            invalid = watchingInvalid(frameOf(ref).contextId) {
                pressKeyInternal("Enter")
                delay(250)
            }
            waitForLoad(timeoutMs = 5_000, failOnTimeout = false)
        }
        return "Typed ${text.length} characters into ${point.str("target")} [ref=$ref]" +
            (if (submit) " and pressed Enter" else "") + invalid
    }

    suspend fun selectOption(ref: String, values: List<String>): String {
        status("select in $ref")
        val selected = evaluateValue(PageScripts.selectOption(ref, values), contextId = frameOf(ref).contextId, briefErrors = true)
        return "Selected $selected in [ref=$ref]"
    }

    suspend fun pressKey(key: String): String {
        status("press $key")
        // Enter may submit a form in the focused frame: report it when the form's fields stop it.
        if (key.trim().substringAfterLast('+').equals("Enter", ignoreCase = true)) {
            val invalid = watchingInvalid(focusedContext()) {
                pressKeyInternal(key)
                delay(150)
            }
            return "Pressed $key$invalid"
        }
        pressKeyInternal(key)
        delay(150)
        return "Pressed $key"
    }

    suspend fun evaluate(expression: String): String {
        if (!AgentBrowserSettings.getInstance().allowEvaluate) {
            throw CdpException("browser_evaluate is turned off in Settings | Tools | Agent Browser. " +
                "Use browser_snapshot, browser_take_screenshot and the other tools instead.")
        }
        status("evaluate")
        val value = evaluateValue(expression)
        return when (value) {
            null -> "undefined"
            is JsonPrimitive -> if (value.isString) value.content else value.toString()
            else -> value.toString()
        }
    }

    suspend fun screenshot(fullPage: Boolean, ref: String?): String {
        status(if (ref != null) "screenshot $ref" else "screenshot")
        val s = session()
        if (ref != null && fullPage) throw CdpException("Give either ref or fullPage, not both.")
        syncCanvas()
        val box = ref?.let { r ->
            val frame = frameOf(r)
            val rect = evaluateValue(PageScripts.rect(r), contextId = frame.contextId, briefErrors = true) as? JsonObject
                ?: throw CdpException("Could not locate $r")
            if (frame.frameId == null) rect
            else {
                // The clip is in the top page's document coordinates: the frame's viewport point, moved by where the
                // frame sits in the top viewport, plus how far the top page is scrolled.
                val (ox, oy) = frameOffset(frame)
                val scroll = evaluateValue("[scrollX, scrollY]") as? JsonArray
                val sx = scroll?.getOrNull(0)?.jsonPrimitive?.doubleOrNull ?: 0.0
                val sy = scroll?.getOrNull(1)?.jsonPrimitive?.doubleOrNull ?: 0.0
                JsonObject(rect + mapOf(
                    "x" to JsonPrimitive((rect["vx"]?.jsonPrimitive?.doubleOrNull ?: 0.0) + ox + sx),
                    "y" to JsonPrimitive((rect["vy"]?.jsonPrimitive?.doubleOrNull ?: 0.0) + oy + sy),
                ))
            }
        }
        val params = buildJsonObject {
            put("format", "png")
            if (box != null) {
                val w = box["width"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                val h = box["height"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                if (w < 1 || h < 1) throw CdpException("Element $ref has no visible size (${w}x$h).")
                put("captureBeyondViewport", true)
                put("clip", buildJsonObject {
                    put("x", box["x"]!!.jsonPrimitive.doubleOrNull ?: 0.0)
                    put("y", box["y"]!!.jsonPrimitive.doubleOrNull ?: 0.0)
                    put("width", w); put("height", minOf(h, 16_000.0))
                    put("scale", 1)
                })
            }
        }
        // Full page: make the browser as tall as the page for the capture (as Puppeteer does), then restore it.
        var truncatedAt: Int? = null
        val requestsBefore = events.requestCount()
        var heightBefore: Int? = null
        val restore = if (fullPage && box == null) {
            val current = outerSize()
            val contentHeight = evaluateValue("Math.max(document.documentElement.scrollHeight, document.body ? document.body.scrollHeight : 0)")
                ?.jsonPrimitive?.doubleOrNull?.toInt()
            heightBefore = contentHeight
            if (current != null && contentHeight != null && contentHeight > current.height) {
                val height = minOf(contentHeight, MAX_FULL_PAGE_HEIGHT)
                if (contentHeight > height) truncatedAt = height
                val previous = renderSize
                val scroll = evaluateValue("[scrollX, scrollY]") as? kotlinx.serialization.json.JsonArray
                setRenderSize(Dimension(current.width, height))
                syncCanvas()
                scroll to previous
            }
            else null
        }
        else null
        val data = try {
            s.call("Page.captureScreenshot", params, timeoutMs = 25_000).str("data")
                ?: throw CdpException("Screenshot returned no data")
        }
        finally {
            if (restore != null) {
                setRenderSize(restore.second)
                restore.first?.let { runCatching { evaluateValue("window.scrollTo(${it[0]}, ${it[1]})", briefErrors = true) } }
            }
        }
        // Stretching the viewport for a full-page capture shows the whole page at once, so lazy images and
        // infinite feeds may start loading. Say so, since the page is no longer what it was.
        var changeNote = ""
        if (restore != null) {
            delay(300)
            val started = events.requestCount() - requestsBefore
            val heightAfter = runCatching {
                evaluateValue("Math.max(document.documentElement.scrollHeight, document.body ? document.body.scrollHeight : 0)")
                    ?.jsonPrimitive?.doubleOrNull?.toInt()
            }.getOrNull()
            val grew = heightBefore != null && heightAfter != null && heightAfter > heightBefore!! + 1
            if (started > 0 || grew) {
                changeNote = "\n\nNote: while the viewport was stretched for the capture the page " +
                    listOfNotNull(
                        if (started > 0) "started $started network request${if (started > 1) "s" else ""}" else null,
                        if (grew) "grew from ${heightBefore}px to ${heightAfter}px" else null,
                    ).joinToString(" and ") +
                    ", as lazy loading or an infinite feed does when it all comes into view. The screenshot may show " +
                    "loading placeholders, and the page " + (if (grew) "now has more content than before." else
                        "may have more content once that finishes; take a snapshot to check.")
            }
        }
        val bytes = flattenScreenshot(Base64.getDecoder().decode(data))
        val dir = screenshotDir()
        Files.createDirectories(dir)
        pruneScreenshots(dir)
        val file = dir.resolve("screenshot-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".png")
        Files.write(file, bytes)
        val what = (box?.let { "${it.str("target")} [ref=$ref] on " } ?: "") +
            (truncatedAt?.let { "the first ${it}px of " } ?: "")
        return "Saved screenshot of $what${currentUrl()} to:\n$file\n\n" +
            "Open this PNG file with your file-reading tool to view it. Screenshots are kept outside the project, " +
            "in ${screenshotDir()}; only the newest $MAX_SCREENSHOTS are kept." + changeNote
    }

    suspend fun waitFor(text: String?, textGone: String?, seconds: Double?, networkIdle: Boolean = false): String {
        status("wait")
        // One time limit covers both the network idle wait and the text wait.
        val deadline = System.currentTimeMillis() + ((seconds ?: 10.0) * 1000).toLong()
        if (networkIdle) {
            session()
            val timeoutMs = ((seconds ?: 10.0) * 1000).toLong()
            try {
                withTimeout(timeoutMs) {
                    while (events.networkIdleMillis() < NETWORK_IDLE_MS) delay(100)
                }
            }
            catch (_: TimeoutCancellationException) {
                val pending = events.pendingRequests()
                throw CdpException("Network did not become idle within ${timeoutMs / 1000.0}s; ${pending.size} request(s) still pending" +
                    pending.take(5).joinToString("") { "\n- $it" } +
                    "\nLong-lived connections (polling, server-sent events) never finish; wait for text instead.")
            }
            if (text == null && textGone == null) return "Network idle (no requests for ${NETWORK_IDLE_MS}ms)."
        }
        if (text == null && textGone == null) {
            delay(((seconds ?: 1.0) * 1000).toLong())
            return "Waited ${seconds ?: 1.0}s"
        }
        val timeoutMs = ((seconds ?: 10.0) * 1000).toLong()
        val remainingMs = (deadline - System.currentTimeMillis()).coerceAtLeast(1)
        // The text may be in the top page or in any iframe it can reach.
        suspend fun conditionMet(): Boolean {
            // The top page first (its context is among the others too; a repeat does no harm).
            val texts = mutableListOf(evaluateValue(PAGE_TEXT).asText())
            for (contextId in events.allContexts()) {
                texts += runCatching { evaluateValue(PAGE_TEXT, contextId = contextId, timeoutMs = 2_000).asText() }.getOrDefault("")
            }
            val all = texts.joinToString("\n")
            return (text == null || all.contains(text)) && (textGone == null || !all.contains(textGone))
        }
        try {
            withTimeout(remainingMs) {
                while (!conditionMet()) delay(200)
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
        val all = events.consoleEntries()
        val entries = all.filter { order.indexOf(it.level).coerceAtLeast(1) >= min }
        // Clearing removes only what is returned here, so messages below the requested level are not lost unseen.
        if (clear) events.removeConsole(entries)
        val kept = if (clear) all.size - entries.size else 0
        val keptNote = if (kept > 0) "\n($kept lower-level messages were not shown and are kept.)" else ""
        if (entries.isEmpty()) return "No console messages." + keptNote
        return entries.joinToString("\n") { e ->
            "[${e.level}] ${e.text}" + (e.location?.let { " ($it)" } ?: "")
        } + keptNote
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
        contextId: Int? = null,
    ): JsonElement? {
        val result = session().call("Runtime.evaluate", timeoutMs = timeoutMs, params = buildJsonObject {
            put("expression", expression)
            contextId?.let { put("contextId", it) }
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
        val vp = (viewport?.let { "\nViewport: ${it.describe()}" } ?: "") +
            (media?.let { "\nMedia: ${it.describe()}" } ?: "")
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
        syncCanvas()
    }

    /**
     * Shows the page on the background Chrome would paint. The embedded browser leaves areas the page does not
     * paint transparent: the tool window showed the IDE background through them (dark in dark themes) and
     * screenshots had transparent pixels (which image viewers show as white, hiding light text on dark pages).
     * Chrome fills them with the CSS `Canvas` colour: white, or dark when the page opts into a dark color-scheme
     * and the user prefers dark. This asks the page for that colour and uses it behind the browser and when
     * saving screenshots. (Emulation.setDefaultBackgroundColorOverride is accepted but has no effect in JCEF.)
     */
    private suspend fun syncCanvas() {
        if (session == null) return
        val color = runCatching { evaluateValue(PageScripts.CANVAS_COLOR, timeoutMs = 2_000, briefErrors = true)?.jsonPrimitive?.contentOrNull }
            .getOrNull() ?: return
        val (r, g, b) = Regex("""rgba?\((\d+),\s*(\d+),\s*(\d+)""").find(color)?.destructured ?: return
        val canvas = Color(r.toInt(), g.toInt(), b.toInt())
        if (canvas == canvasColor) return
        canvasColor = canvas
        withContext(Dispatchers.EDT) { browser?.let { paintBackground(it, canvas) } }
    }

    private fun paintBackground(b: JBCefBrowser, color: Color) {
        b.component.background = color
        b.cefBrowser.uiComponent?.let {
            it.background = color
            it.repaint()
        }
        b.component.repaint()
    }

    /** Fills transparent screenshot pixels with [canvasColor], as Chrome's own screenshots would show them. */
    private fun flattenScreenshot(png: ByteArray): ByteArray {
        val image = runCatching { ImageIO.read(ByteArrayInputStream(png)) }.getOrNull() ?: return png
        if (!image.colorModel.hasAlpha()) return png
        val opaque = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val g = opaque.createGraphics()
        try {
            g.color = canvasColor
            g.fillRect(0, 0, image.width, image.height)
            g.drawImage(image, 0, 0, null)
        }
        finally {
            g.dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(opaque, "png", it) }.toByteArray()
    }

    private suspend fun mouseClick(x: Double, y: Double, clickCount: Int) {
        val s = session()
        s.call("Input.dispatchMouseEvent", mouse("mouseMoved", x, y, 0, 0))
        for (i in 1..clickCount) {
            s.call("Input.dispatchMouseEvent", mouse("mousePressed", x, y, i, 1))
            s.call("Input.dispatchMouseEvent", mouse("mouseReleased", x, y, i, 0))
        }
    }

    /** A mouse event; [buttons] 1 means the left button is held, which during a move makes it a drag. */
    private fun mouse(type: String, x: Double, y: Double, clickCount: Int, buttons: Int) = buildJsonObject {
        put("type", type)
        put("x", x)
        put("y", y)
        put("button", if (type == "mouseMoved" && buttons == 0) "none" else "left")
        put("buttons", buttons)
        put("clickCount", clickCount)
    }

    /**
     * Presses a key or a combination such as "Shift+Tab", "Control+A" or "Control+Shift+K": the modifiers go down
     * first, then the key, then everything comes up in reverse order, as on a real keyboard. A lone uppercase
     * letter or a shifted symbol ("A", "!") holds Shift by itself.
     */
    private suspend fun pressKeyInternal(combo: String) {
        val s = session()
        val parts = when {
            combo.length == 1 -> listOf(combo)
            combo.endsWith("++") -> combo.dropLast(2).split('+') + "+"
            else -> combo.split('+')
        }.map { if (it.length > 1) it.trim() else it }
        if (parts.any { it.isEmpty() }) throw CdpException("Unsupported key \"$combo\". ${KEY_HELP}")
        val modifiers = parts.dropLast(1).map { name ->
            MODIFIERS.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
                ?: throw CdpException("Unknown modifier \"$name\" in \"$combo\". Use Shift, Control (Ctrl), Alt or Meta (Cmd, Win).")
        }.toMutableList()
        val last = parts.last()
        val lastModifier = MODIFIERS.entries.firstOrNull { it.key.equals(last, ignoreCase = true) }?.value
        val def = when {
            lastModifier != null -> null
            else -> KEYS.entries.firstOrNull { it.key.equals(last, ignoreCase = true) }?.value
                ?: charKey(last)
                ?: throw CdpException("Unsupported key \"$last\". ${KEY_HELP}")
        }
        if (lastModifier != null) modifiers += lastModifier
        // A lone uppercase letter or shifted symbol holds Shift by itself; in a combination such as Control+A the
        // letter's case does not matter, as on the key cap, and Shift is held only when named.
        val impliesShift = def != null && def.shifted && !(def.letter && parts.size > 1)
        if (impliesShift && modifiers.none { it.key == "Shift" }) modifiers += MODIFIERS.getValue("Shift")
        val held = modifiers.distinct()

        // Shortcut keys reach the page, but the embedded browser does not always run the editing action behind
        // select all, undo and redo, so run it in the page afterwards unless the page handled the key itself or the
        // browser already did it (seen from a trusted history beforeinput event). Clipboard
        // shortcuts are refused: paste would put the user's own clipboard (which may hold a password) into the page.
        val names = held.map { it.key }.toSet()
        val primary = names.contains("Control") || names.contains("Meta")
        val shortcutKey = def?.code?.removePrefix("Key")
        val onlyPrimary = primary && names.all { it == "Control" || it == "Meta" }
        val withShift = primary && names.contains("Shift") && names.all { it == "Control" || it == "Meta" || it == "Shift" }
        if (def != null && ((primary && shortcutKey in setOf("C", "X", "V")) || (names == setOf("Shift") && def.code == "Insert"))) {
            throw CdpException("Clipboard shortcuts (copy, cut, paste) are not supported: they would read or overwrite " +
                "the user's own clipboard. Use browser_type to enter text.")
        }
        val editCommand = when {
            def == null -> null
            onlyPrimary && shortcutKey == "A" -> "selectAll"
            onlyPrimary && shortcutKey == "Z" -> "undo"
            (onlyPrimary && shortcutKey == "Y") || (withShift && shortcutKey == "Z") -> "redo"
            else -> null
        }

        var mask = 0
        suspend fun modifierEvent(m: Modifier, down: Boolean) {
            s.call("Input.dispatchKeyEvent", buildJsonObject {
                put("type", if (down) "rawKeyDown" else "keyUp")
                put("key", m.key)
                put("code", m.code)
                put("windowsVirtualKeyCode", m.keyCode)
                put("nativeVirtualKeyCode", m.keyCode)
                put("modifiers", mask)
                put("location", 1)
            })
        }
        try {
            for (m in held) {
                mask = mask or m.bit
                modifierEvent(m, true)
            }
            if (def != null) {
                val shift = held.any { it.key == "Shift" }
                // With Control, Alt or Meta held the key is a shortcut and types nothing; with Shift, letters are uppercase.
                val shortcut = held.any { it.key != "Shift" }
                val keyName = if (def.letter) (if (shift) def.key.uppercase() else def.key.lowercase()) else def.key
                val text = if (shortcut) null else def.text?.let { if (def.letter && shift) it.uppercase() else it }
                val event = { type: String ->
                    buildJsonObject {
                        put("type", type)
                        put("key", keyName)
                        put("code", def.code)
                        put("windowsVirtualKeyCode", def.keyCode)
                        put("nativeVirtualKeyCode", def.keyCode)
                        put("modifiers", mask)
                        if (type == "keyDown" && text != null) {
                            put("text", text)
                            put("unmodifiedText", if (def.letter) text.lowercase() else text)
                        }
                    }
                }
                // The edit runs in the frame that has the focus, which may be an iframe.
                val editContext = if (editCommand != null) focusedContext() else null
                if (editCommand != null) {
                    // Remember the key's keydown event to see whether the page called preventDefault() on it, and
                    // whether the browser ran the undo or redo itself (it may), so it is not run a second time.
                    evaluateValue("""(() => {
                        window.__agentBrowserNative = false;
                        addEventListener('keydown', e => { window.__agentBrowserKey = e }, {capture: true, once: true});
                        const seen = e => { if (e.isTrusted && /^history/.test(e.inputType)) window.__agentBrowserNative = true; };
                        window.__agentBrowserSeen = seen;
                        addEventListener('beforeinput', seen, {capture: true});
                    })()""", contextId = editContext)
                }
                s.call("Input.dispatchKeyEvent", event(if (text != null) "keyDown" else "rawKeyDown"))
                s.call("Input.dispatchKeyEvent", event("keyUp"))
                if (editCommand != null) {
                    evaluateValue("""(() => {
                        const e = window.__agentBrowserKey; delete window.__agentBrowserKey;
                        removeEventListener('beforeinput', window.__agentBrowserSeen, {capture: true});
                        const native = window.__agentBrowserNative;
                        delete window.__agentBrowserSeen; delete window.__agentBrowserNative;
                        return !!e && !e.defaultPrevented && !native && document.execCommand('$editCommand');
                    })()""", contextId = editContext)
                }
            }
        }
        finally {
            for (m in held.reversed()) {
                mask = mask and m.bit.inv()
                runCatching { modifierEvent(m, false) }
            }
        }
    }

    /**
     * The JavaScript context of the frame whose document holds the keyboard focus (the innermost one when an iframe
     * is focused), or null for the top page.
     */
    private suspend fun focusedContext(): Int? {
        for (contextId in events.allContexts()) {
            val focused = runCatching {
                evaluateValue("document.hasFocus() && !/^I?FRAME$/.test(document.activeElement?.tagName || '')",
                    contextId = contextId, timeoutMs = 2_000)?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            if (focused == "true") return contextId
        }
        return null
    }

    /** A single typed character: its key code, physical key and whether it needs Shift on a US keyboard. */
    private fun charKey(c: String): KeyDef? {
        if (c.codePointCount(0, c.length) != 1) return null
        val ch = c[0]
        return when {
            ch in 'a'..'z' || ch in 'A'..'Z' ->
                KeyDef(c, "Key" + ch.uppercaseChar(), ch.uppercaseChar().code, c, shifted = ch.isUpperCase(), letter = true)
            ch in '0'..'9' -> KeyDef(c, "Digit$ch", ch.code, c)
            else -> PUNCTUATION[ch]?.let { (code, keyCode, shifted) -> KeyDef(c, code, keyCode, c, shifted = shifted) }
                // Any other character (accents, CJK, emoji) is typed as text with no physical key.
                ?: KeyDef(c, "", 0, c)
        }
    }

    private fun pruneScreenshots(dir: Path) {
        runCatching {
            Files.list(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).skip(MAX_SCREENSHOTS - 1L).forEach { Files.deleteIfExists(it) }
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

    /**
     * Starts with a white background, like a real browser, instead of JBCefBrowser's IDE background colour;
     * [syncCanvas] then keeps it in step with the page.
     */
    private class CanvasBackgroundBrowser(builder: JBCefBrowserBuilder) : JBCefBrowser(builder) {
        override fun getBackgroundColor(): Color = Color.WHITE
    }

    private data class MediaEmulation(val colorScheme: String?, val reducedMotion: String?, val mediaType: String?) {
        fun describe() = listOfNotNull(
            colorScheme?.let { "prefers-color-scheme: $it" },
            reducedMotion?.let { "prefers-reduced-motion: $it" },
            mediaType?.let { "media: $it" },
        ).joinToString(", ")
    }

    private fun screenshotDir(): Path = Path.of(System.getProperty("java.io.tmpdir"), "agent-browser", "screenshots")

    private data class KeyDef(
        val key: String,
        val code: String,
        val keyCode: Int,
        val text: String?,
        val shifted: Boolean = false,
        val letter: Boolean = false,
    )

    /** A modifier key and its bit in CDP's modifiers mask (Alt 1, Control 2, Meta 4, Shift 8). */
    private data class Modifier(val key: String, val code: String, val keyCode: Int, val bit: Int)

    companion object {
        const val TOOL_WINDOW_ID = "Agent Browser"

        fun getInstance(project: Project): AgentBrowserService = project.service()

        private const val MAX_SCREENSHOTS = 50
        private const val MAX_FULL_PAGE_HEIGHT = 10_000
        private const val DIALOG_PREFIX = "[dialog]"
        private const val NETWORK_IDLE_MS = 500L
        private const val MIN_SIZE = 200
        private const val MAX_WIDTH = 3840
        private const val MAX_HEIGHT = 4320

        /** The marker the page script puts on an iframe line, with the iframe's index. */
        private val FRAME_SLOT = Regex(""" \[frame-slot=(\d+)]""")

        /** A ref inside an iframe: the frame's prefix (f2) and the element (e5). */
        private val FRAME_REF = Regex("""^(f\d+)e\d+$""")
        private const val MAX_FRAME_DEPTH = 5
        private const val PAGE_TEXT = "document.body ? document.body.innerText : ''"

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
            "Insert" to KeyDef("Insert", "Insert", 45, null),
        ) + (1..12).associate { "F$it" to KeyDef("F$it", "F$it", 111 + it, null) }

        private val MODIFIERS = run {
            val shift = Modifier("Shift", "ShiftLeft", 16, 8)
            val control = Modifier("Control", "ControlLeft", 17, 2)
            val alt = Modifier("Alt", "AltLeft", 18, 1)
            val meta = Modifier("Meta", "MetaLeft", 91, 4)
            mapOf("Shift" to shift, "Control" to control, "Ctrl" to control, "Alt" to alt, "Option" to alt,
                "Meta" to meta, "Cmd" to meta, "Command" to meta, "Win" to meta)
        }

        /** US keyboard punctuation: physical key, Windows key code, and whether Shift is needed. */
        private val PUNCTUATION: Map<Char, Triple<String, Int, Boolean>> = buildMap {
            fun pair(plain: Char, shifted: Char, code: String, keyCode: Int) {
                put(plain, Triple(code, keyCode, false)); put(shifted, Triple(code, keyCode, true))
            }
            pair('-', '_', "Minus", 189); pair('=', '+', "Equal", 187); pair('[', '{', "BracketLeft", 219)
            pair(']', '}', "BracketRight", 221); pair('\\', '|', "Backslash", 220); pair(';', ':', "Semicolon", 186)
            pair('\'', '"', "Quote", 222); pair(',', '<', "Comma", 188); pair('.', '>', "Period", 190)
            pair('/', '?', "Slash", 191); pair('`', '~', "Backquote", 192)
            "!@#$%^&*()".forEachIndexed { i, c -> put(c, Triple("Digit${(i + 1) % 10}", 48 + (i + 1) % 10, true)) }
            put(' ', Triple("Space", 32, false))
        }

        private const val KEY_HELP = "Use a single character, a key name (Enter, Tab, Escape, Backspace, Delete, Space, " +
            "ArrowUp/Down/Left/Right, Home, End, PageUp, PageDown, Insert, F1-F12), or a combination such as " +
            "Shift+Tab, Control+A or Control+Shift+K."
    }
}
