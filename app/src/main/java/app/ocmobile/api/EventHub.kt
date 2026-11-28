package app.ocmobile.api

import app.ocmobile.Graph
import app.ocmobile.runtime.RuntimeController
import app.ocmobile.runtime.RuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One global SSE connection to v2's `/api/event` (v1 used `/global/event`). */
class EventHub(private val api: OpenCodeApi, private val runtime: RuntimeController) {
    data class Event(val directory: String?, val type: String, val props: JsonObject)

    val events = MutableSharedFlow<Event>(extraBufferCapacity = 1024)
    val connected = MutableStateFlow(false)
    /** Bumped by the UI's "reconnect" action to restart the stream immediately. */
    private val reconnectTick = MutableStateFlow(0)
    fun reconnectNow() { reconnectTick.value++ }
    /** Grows on every (re)connect: subscribers must reload their state. */
    val generation = MutableStateFlow(0)

    fun start(scope: CoroutineScope) {
        scope.launch {
            // Connect to the local server when it runs, or to the selected remote device.
            combine(runtime.state, Graph.devices.activeId, reconnectTick) { s, d, _ -> if (d.isNotEmpty()) "remote:$d" else if (s is RuntimeState.Running) "local" else "" }
                .distinctUntilChanged()
                .collectLatest { target ->
                    if (target.isNotEmpty()) connectLoop() else connected.value = false
                }
        }
    }

    private suspend fun connectLoop() {
        var backoff = 500L
        while (currentCoroutineContext().isActive) {
            try {
                withContext(Dispatchers.IO) { stream { backoff = 500L } }
            } catch (_: Exception) { }
            connected.value = false
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(8000)
        }
    }

    private suspend fun stream(onOpen: () -> Unit) {
        // Explicit identity avoids proxy/tunnel buffering; no-cache and the location keep the
        // stream pinned to the same project as the rest of the app's requests.
        val directory = Graph.prefs.currentDir.takeIf { it.isNotBlank() }
        val call = api.streamHttp.newCall(api.request("/api/event", mapOf("location[directory]" to directory))
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .header("Accept-Encoding", "identity")
            .build())
        val handle = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) return
                onOpen()
                connected.value = true
                generation.value++
                // Compose reads these events as state; emit them on the Main dispatcher so every
                // delta is painted in the same frame it arrives, regardless of OkHttp's thread.
                suspend fun onFrame(json: String) {
                    withContext(Dispatchers.Main.immediate) { parseEvent(json)?.let(events::tryEmit) }
                }
                val src = r.body.source()
                val data = StringBuilder()
                while (true) {
                    val line = src.readUtf8Line() ?: break
                    if (line.isEmpty()) {
                        if (data.isNotEmpty()) { onFrame(data.toString()); data.setLength(0) }
                    } else if (line.startsWith("data:")) {
                        data.append(line.removePrefix("data:").removePrefix(" "))
                    }
                }
            }
        } finally { handle.dispose() }
    }

}

/**
 * Parses one SSE frame from either API version. Kept at file scope so unit tests can feed
 * payloads captured verbatim from `/usr/bin/opencode` v2.4.2.
 */
internal fun parseEvent(json: String): EventHub.Event? {
    val o = runCatching { OcJson.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return null
    val v1 = o.obj("payload")
    val payload = v1 ?: o
    val type = payload.str("type") ?: return null
    var props = v1?.obj("properties") ?: o.obj("data") ?: payload.obj("properties") ?: JsonObject(emptyMap())
    // v2 puts sessionID inside `data`; older/other frames put it at the root or in `properties`.
    if (props.str("sessionID") == null) {
        (o.str("sessionID") ?: payload.str("sessionID"))?.let { sid ->
            props = JsonObject(props.toMap() + ("sessionID" to JsonPrimitive(sid)))
        }
    }
    val dir = o.str("directory")
        ?: o.obj("location")?.str("directory")
        ?: payload.obj("location")?.str("directory")
    return EventHub.Event(dir, type, props)
}
