package io.github.taurus770423.agentbrowser.browser

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Collects console and network activity from CDP events into bounded buffers. */
class BrowserEvents {

    data class ConsoleEntry(val level: String, val text: String, val location: String?)

    data class NetworkEntry(
        val method: String,
        val url: String,
        val resourceType: String?,
        var status: Int? = null,
        var mimeType: String? = null,
        var failure: String? = null,
    )

    private val lock = Any()
    private val console = ArrayDeque<ConsoleEntry>()
    private val network = LinkedHashMap<String, NetworkEntry>()

    /** Requests that have started but not finished or failed, by request id, with their URL. */
    private val inFlight = LinkedHashMap<String, String>()
    private var lastNetworkActivity = System.currentTimeMillis()
    private var requestCount = 0L

    /** The data of an HTML5 drag the page started, caught by Input.setInterceptDrags; null until one starts. */
    @Volatile
    var interceptedDrag: JsonObject? = null

    /** The page's own (default) JavaScript context in each frame, by frame id, so scripts can run inside iframes. */
    private val frameContexts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun onEvent(method: String, params: JsonObject) {
        when (method) {
            "Runtime.executionContextCreated" -> {
                val context = params["context"] as? JsonObject ?: return
                val aux = context["auxData"] as? JsonObject ?: return
                val id = context["id"]?.jsonPrimitive?.intOrNull ?: return
                val frameId = aux.str("frameId") ?: return
                if (aux["isDefault"]?.jsonPrimitive?.contentOrNull == "true") frameContexts[frameId] = id
            }
            "Runtime.executionContextDestroyed" -> {
                val id = params["executionContextId"]?.jsonPrimitive?.intOrNull ?: return
                frameContexts.entries.removeIf { it.value == id }
            }
            "Runtime.executionContextsCleared" -> frameContexts.clear()
            "Input.dragIntercepted" -> interceptedDrag = params["data"] as? JsonObject
            "Runtime.consoleAPICalled" -> {
                val type = params.str("type") ?: "log"
                val args = (params["args"] as? JsonArray).orEmpty().joinToString(" ") { formatRemoteObject(it) }
                val frame = ((params["stackTrace"] as? JsonObject)?.get("callFrames") as? JsonArray)
                    ?.firstOrNull() as? JsonObject
                addConsole(ConsoleEntry(normalizeLevel(type), args, frame?.location()))
            }
            "Runtime.exceptionThrown" -> {
                val details = params["exceptionDetails"] as? JsonObject ?: return
                val exception = details["exception"] as? JsonObject
                addConsole(ConsoleEntry("error", uncaughtText(details.str("text"), exception), details.location()))
            }
            "Log.entryAdded" -> {
                val entry = params["entry"] as? JsonObject ?: return
                val text = entry.str("text") ?: return
                addConsole(ConsoleEntry(normalizeLevel(entry.str("level") ?: "info"), text, entry.location()))
            }
            "Network.requestWillBeSent" -> {
                val id = params.str("requestId") ?: return
                val request = params["request"] as? JsonObject ?: return
                val url = request.str("url") ?: return
                if (url.startsWith("data:")) return
                synchronized(lock) {
                    requestCount++
                    network[id] = NetworkEntry(request.str("method") ?: "GET", url, params.str("type"))
                    while (network.size > MAX_NETWORK) network.remove(network.keys.first())
                    inFlight[id] = url
                    lastNetworkActivity = System.currentTimeMillis()
                }
            }
            "Network.responseReceived" -> {
                val id = params.str("requestId") ?: return
                val response = params["response"] as? JsonObject ?: return
                synchronized(lock) {
                    network[id]?.apply {
                        status = response["status"]?.jsonPrimitive?.intOrNull
                        mimeType = response.str("mimeType")
                    }
                }
            }
            "Network.loadingFailed" -> {
                val id = params.str("requestId") ?: return
                synchronized(lock) {
                    network[id]?.failure = params.str("errorText") ?: "failed"
                    finished(id)
                }
            }
            "Network.loadingFinished" -> {
                val id = params.str("requestId") ?: return
                synchronized(lock) { finished(id) }
            }
            "Page.frameNavigated" -> {
                val frame = params["frame"] as? JsonObject ?: return
                if (frame["parentId"] == null) {
                    addConsole(ConsoleEntry("info", "--- navigated to ${frame.str("url")} ---", null))
                }
            }
        }
    }

    /** The default JavaScript context of a frame, or null when the frame is gone or out of reach. */
    fun contextOf(frameId: String): Int? = frameContexts[frameId]

    /** Default contexts of all frames this session can reach, the main frame's included. */
    fun allContexts(): Collection<Int> = frameContexts.values.toList()

    fun consoleEntries(): List<ConsoleEntry> = synchronized(lock) { console.toList() }

    fun networkEntries(): List<NetworkEntry> = synchronized(lock) { network.values.map { it.copy() } }

    fun clearConsole() = synchronized(lock) { console.clear() }

    /** Removes exactly these entries (by identity), keeping anything else, such as messages filtered out by level. */
    fun removeConsole(entries: Collection<ConsoleEntry>) = synchronized(lock) {
        val gone = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ConsoleEntry, Boolean>())
        gone.addAll(entries)
        console.removeAll { it in gone }
    }

    fun clearNetwork() = synchronized(lock) {
        network.clear()
        inFlight.clear()
        lastNetworkActivity = System.currentTimeMillis()
    }

    /** URLs of requests still in flight. */
    fun pendingRequests(): List<String> = synchronized(lock) { inFlight.values.toList() }

    /** How long there has been no request in flight, in milliseconds (0 while any request is pending). */
    /** How many requests the page has started since the session began; it only grows. */
    fun requestCount(): Long = synchronized(lock) { requestCount }

    fun networkIdleMillis(): Long = synchronized(lock) {
        if (inFlight.isEmpty()) System.currentTimeMillis() - lastNetworkActivity else 0
    }

    private fun finished(id: String) {
        if (inFlight.remove(id) != null) lastNetworkActivity = System.currentTimeMillis()
    }

    private fun addConsole(entry: ConsoleEntry) = synchronized(lock) {
        console.addLast(entry)
        while (console.size > MAX_CONSOLE) console.removeFirst()
    }

    private fun normalizeLevel(type: String) = when (type) {
        "warning", "warn" -> "warning"
        "error", "assert" -> "error"
        "debug", "verbose" -> "debug"
        "info" -> "info"
        else -> "log"
    }

    private fun formatRemoteObject(element: JsonElement): String {
        val obj = element as? JsonObject ?: return element.toString()
        val value = obj["value"]
        return when {
            value is JsonPrimitive && value.isString -> value.content
            value != null && value !is JsonNull -> value.toString()
            obj.str("unserializableValue") != null -> obj.str("unserializableValue")!!
            obj.str("subtype") == "error" && obj.str("description") != null -> obj.str("description")!!
            obj["preview"] is JsonObject -> formatPreview(obj["preview"] as JsonObject)
            obj.str("description") != null -> obj.str("description")!!
            obj.str("subtype") == "null" -> "null"
            else -> obj.str("type") ?: "?"
        }
    }

    /**
     * Text for an uncaught exception, labelled as DevTools does: "Uncaught Error: ..." or "Uncaught (in promise) ...",
     * so it can be told apart from a page calling console.error.
     */
    private fun uncaughtText(label: String?, exception: JsonObject?): String {
        val description = exception?.str("description")
            ?: exception?.let { formatRemoteObject(it) }
            ?: return label ?: "Uncaught exception"
        val firstLine = description.lineSequence().first()
        // CDP's text is "Uncaught", "Uncaught (in promise)", or sometimes already that plus the message.
        val prefix = (label ?: "").let { if (firstLine.isNotEmpty() && it.contains(firstLine)) it.substringBefore(firstLine) else it }
            .trim().ifEmpty { "Uncaught" }
        return if (description.startsWith(prefix)) description else "$prefix $description"
    }

    /** Formats a CDP ObjectPreview, e.g. {name: "a", n: 1} or [1, 2, 3]. */
    private fun formatPreview(preview: JsonObject): String {
        val isArray = preview.str("subtype") == "array"
        val props = (preview["properties"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { p ->
            val raw = p.str("value") ?: p.str("type") ?: "?"
            val value = if (p.str("type") == "string") "\"$raw\"" else raw
            if (isArray) value else "${p.str("name")}: $value"
        }
        val more = if (preview["overflow"]?.jsonPrimitive?.contentOrNull == "true") ", …" else ""
        val body = props.joinToString(", ") + more
        return if (isArray) "[$body]" else (preview.str("description")?.takeIf { it != "Object" }?.plus(" ") ?: "") + "{$body}"
    }

    private fun JsonObject.location(): String? {
        val url = str("url")?.takeIf { it.isNotEmpty() } ?: return null
        val line = this["lineNumber"]?.jsonPrimitive?.intOrNull
        return if (line != null) "$url:${line + 1}" else url
    }

    companion object {
        private const val MAX_CONSOLE = 1000
        private const val MAX_NETWORK = 500
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
