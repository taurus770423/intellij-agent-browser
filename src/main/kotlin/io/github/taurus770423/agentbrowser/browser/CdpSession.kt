package io.github.taurus770423.agentbrowser.browser

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.cef.browser.CefBrowser
import org.cef.browser.CefDevToolsClient

/**
 * A Chrome DevTools Protocol session on one JCEF browser, using JCEF's built-in DevTools client
 * (no remote-debugging port is opened).
 */
class CdpSession(
    cefBrowser: CefBrowser,
    private val onEvent: (method: String, params: JsonObject) -> Unit,
) : AutoCloseable {

    private val client: CefDevToolsClient = cefBrowser.devToolsClient
        ?: throw IllegalStateException("JCEF DevTools client is not available")

    private val listener = CefDevToolsClient.EventListener { method, paramsJson ->
        val params = runCatching { parseObject(paramsJson) }.getOrElse { EMPTY }
        runCatching { onEvent(method, params) }
    }

    init {
        client.addEventListener(listener)
    }

    val isClosed: Boolean get() = client.isClosed

    /** Calls a CDP method and returns its `result` object. Throws [CdpException] on a protocol error. */
    suspend fun call(method: String, params: JsonObject = EMPTY, timeoutMs: Long = 15_000): JsonObject {
        val raw = try {
            withTimeout(timeoutMs) { client.executeDevToolsMethod(method, params.toString()).await() }
        }
        catch (e: TimeoutCancellationException) {
            throw CdpException("$method did not respond within ${timeoutMs / 1000.0}s", e)
        }
        catch (e: CefDevToolsClient.DevToolsException) {
            throw CdpException("$method failed: ${e.message}", e)
        }
        val obj = parseObject(raw)
        // Be tolerant of either a bare result or a full protocol message.
        (obj["error"] as? JsonObject)?.let { throw CdpException("$method failed: $it") }
        return (obj["result"] as? JsonObject)?.takeIf { obj.containsKey("id") } ?: obj
    }

    /**
     * Sends a CDP command without waiting for its answer, for commands JCEF carries out but never answers (such
     * as Input.setInterceptDrags). Commands run in the order sent, so later calls see its effect.
     */
    fun send(method: String, params: JsonObject = EMPTY) {
        runCatching { client.executeDevToolsMethod(method, params.toString()) }
    }

    override fun close() {
        runCatching { client.removeEventListener(listener) }
        runCatching { client.close() }
    }

    companion object {
        val EMPTY = JsonObject(emptyMap())
        private val json = Json { ignoreUnknownKeys = true }

        fun parseObject(text: String?): JsonObject =
            if (text.isNullOrBlank()) EMPTY else json.parseToJsonElement(text).jsonObject
    }
}

class CdpException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
