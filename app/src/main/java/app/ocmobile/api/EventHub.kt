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

/** One global SSE connection to v2's `/api/event` (v1 used `/global/event`). */
class EventHub(private val api: OpenCodeApi, private val runtime: RuntimeController) {
    data class Event(val directory: String?, val type: String, val props: JsonObject)

    val events = MutableSharedFlow<Event>(extraBufferCapacity = 1024)
    val connected = MutableStateFlow(false)
    /** Grows on every (re)connect: subscribers must reload their state. */
    val generation = MutableStateFlow(0)

    fun start(scope: CoroutineScope) {
        scope.launch {
            // Connect to the local server when it runs, or to the selected remote device.
            combine(runtime.state, Graph.devices.activeId) { s, d -> if (d.isNotEmpty()) "remote:$d" else if (s is RuntimeState.Running) "local" else "" }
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
        val call = api.streamHttp.newCall(api.request("/api/event").header("Accept", "text/event-stream").build())
        val handle = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) return
                onOpen()
                connected.value = true
                generation.value++
                val src = r.body.source()
                val data = StringBuilder()
                while (true) {
                    val line = src.readUtf8Line() ?: break
                    if (line.isEmpty()) {
                        if (data.isNotEmpty()) { dispatch(data.toString()); data.setLength(0) }
                    } else if (line.startsWith("data:")) {
                        data.append(line.removePrefix("data:").removePrefix(" "))
                    }
                }
            }
        } finally { handle.dispose() }
    }

    /**
     * v2: `{"id":…,"type":"session.text.delta","data":{…},"location":{"directory":…}}`.
     * v1: `{"directory":…,"payload":{"type":…,"properties":{…}}}`.
     * Both are normalised to one [Event] so the UI code stays version-agnostic.
     */
    private fun dispatch(json: String) { parseEvent(json)?.let(events::tryEmit) }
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
    val props = v1?.obj("properties") ?: o.obj("data") ?: payload.obj("properties") ?: JsonObject(emptyMap())
    val dir = o.str("directory")
        ?: o.obj("location")?.str("directory")
        ?: payload.obj("location")?.str("directory")
    return EventHub.Event(dir, type, props)
}
