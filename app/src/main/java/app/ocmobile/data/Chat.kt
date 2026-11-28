package app.ocmobile.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.ocmobile.api.MessageInfo
import app.ocmobile.api.MessageWithParts
import app.ocmobile.api.OcJson
import app.ocmobile.api.cleanUserText
import app.ocmobile.api.OpenCodeApi
import app.ocmobile.api.TimeInfo
import app.ocmobile.api.Part
import app.ocmobile.api.arr
import app.ocmobile.api.obj
import app.ocmobile.api.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** The optimistic bubble and the server's copy are the same message once the injected Now: line is removed. */
internal fun matchesOptimisticUser(localText: String, serverTexts: List<String>): Boolean =
    serverTexts.any { cleanUserText(it) == cleanUserText(localText) }

/** Only an assistant message created after this turn's user message can finish the turn. */
internal fun assistantAfter(history: List<MessageWithParts>, since: Long): MessageWithParts? =
    history.filter { !it.info.isUser && it.info.time.created > since }
        .lastOrNull { m -> m.parts.any { it.type == "text" && it.text.isNotBlank() } }

/** The 1.2 s poll ends Working only with assistant content AND a finished turn (SSE or message). */
internal fun shouldEndWorking(hasAssistantText: Boolean, turnComplete: Boolean, turnEnded: Boolean = false): Boolean =
    // An abort/error ends the turn with no assistant content at all.
    turnEnded || (hasAssistantText && turnComplete)

data class LiveSync(val hasText: Boolean = false, val complete: Boolean = false, val changed: Boolean = false)

/** Small pure state machine used by the UI and by tests to replay a live turn. */
internal data class LiveUi(val working: Boolean = false, val tools: List<String> = emptyList(), val ended: Boolean = false)

internal fun reduceLive(state: LiveUi, type: String, props: JsonObject): LiveUi = when {
    type == "session.execution.started" || type == "session.status" && props.obj("status")?.str("type") == "busy" -> state.copy(working = true, ended = false)
    type in setOf("session.execution.succeeded", "session.execution.failed", "session.execution.interrupted", "session.idle") -> state.copy(working = false, ended = true)
    type.startsWith("session.tool.") || type.startsWith("tool.") -> {
        val name = v2ToolName(props) ?: return state
        state.copy(tools = if (state.tools.lastOrNull() == name) state.tools else state.tools + name)
    }
    else -> state
}

/** v2 tool frames carry `name` (or a nested `tool`); v1 used a `tool` string. */
internal fun v2ToolName(p: JsonObject): String? =
    p.str("name") ?: p.obj("tool")?.str("name") ?: p.str("tool")?.substringBefore('(')

/** Observable-independent accumulator: also used by unit tests to replay captured SSE frames. */
internal class LiveTextBuffer {
    private val map = LinkedHashMap<Pair<String, String>, StringBuilder>()
    fun append(mid: String, partId: String, delta: String) { map.getOrPut(mid to partId) { StringBuilder() }.append(delta) }
    fun keys(): Set<Pair<String, String>> = map.keys.toSet()
    fun value(key: Pair<String, String>): String = map[key]?.toString() ?: ""
    fun take(key: Pair<String, String>): String? = map.remove(key)?.toString()
    fun clear() = map.clear()
}

class ChatMessage(val id: String, info: MessageInfo) {
    var info by mutableStateOf(info)
    val parts = mutableStateListOf<Part>()

    fun upsertPart(p: Part) {
        val i = parts.indexOfFirst { it.id == p.id }
        if (i >= 0) parts[i] = p else parts.add(p)
    }
}

data class Todo(val content: String, val status: String, val priority: String)

/** State of an open chat. All changes come from the main thread (SSE events and loading). */
class Chat(val id: String, private val api: OpenCodeApi) {
    var directory: String? = null
    val messages = mutableStateListOf<ChatMessage>()
    var loading by mutableStateOf(true)
    var loadError by mutableStateOf<String?>(null)
    var todos by mutableStateOf<List<Todo>>(emptyList())
    /** Messages that came with the initial load: they need no appear animation. */
    val initialIds = HashSet<String>()
    var live = false
    /** Immediate "Working" state, driven by the send action and cleared when the turn ends. */
    var working by mutableStateOf(false)
    /** Set by the terminal SSE event; the poll also accepts the message's completed timestamp. */
    var turnEnded by mutableStateOf(false)
    /** Timestamp of the user message that started this turn (old assistant replies don't count). */
    var pendingUserAt by mutableStateOf(0L)
    /** Tool calls seen in this turn, shown as a collapsible block while they arrive. */
    val tools = mutableStateListOf<String>()

    fun beginLive() {
        working = true
        turnEnded = false
        pendingUserAt = System.currentTimeMillis()
        tools.clear()
    }

    /** Shows a sent message right away, before the server confirms it. */
    /** Our message shown at once, before the server has it; with its pictures, so text and images arrive together. */
    fun addLocalUser(text: String, atts: List<Attachment> = emptyList()): String {
        val id = "zzzz-local-" + System.nanoTime()
        val raw = kotlinx.serialization.json.buildJsonObject {
            put("id", kotlinx.serialization.json.JsonPrimitive("$id-p")); put("messageID", kotlinx.serialization.json.JsonPrimitive(id))
            put("type", kotlinx.serialization.json.JsonPrimitive("text")); put("text", kotlinx.serialization.json.JsonPrimitive(text))
        }
        val m = ChatMessage(id, MessageInfo(id = id, sessionID = this.id, role = "user", time = TimeInfo(created = System.currentTimeMillis())))
        m.parts.add(Part(raw))
        atts.forEachIndexed { i, a ->
            m.parts.add(Part(kotlinx.serialization.json.buildJsonObject {
                put("id", kotlinx.serialization.json.JsonPrimitive("$id-f$i")); put("messageID", kotlinx.serialization.json.JsonPrimitive(id))
                put("type", kotlinx.serialization.json.JsonPrimitive("file")); put("mime", kotlinx.serialization.json.JsonPrimitive(a.mime))
                put("filename", kotlinx.serialization.json.JsonPrimitive(a.name)); put("url", kotlinx.serialization.json.JsonPrimitive(a.uri.toString()))
            }))
        }
        messages.add(m)
        return id
    }

    /** An empty assistant bubble shown the moment a prompt is sent; replaced by the real message on the first delta. */
    private val streaming = HashSet<String>()

    fun addLocalAssistant(): String {
        val id = "zzzz-stream-" + System.nanoTime()
        val m = ChatMessage(id, MessageInfo(id = id, sessionID = this.id, role = "assistant", time = TimeInfo(created = System.currentTimeMillis())))
        m.parts.add(Part(JsonObject(mapOf(
            "id" to JsonPrimitive("$id:text"), "messageID" to JsonPrimitive(id),
            "type" to JsonPrimitive("text"), "text" to JsonPrimitive(""),
        ))))
        insert(m)
        streaming += id
        return id
    }

    fun dropLocal(id: String) { messages.removeAll { it.id == id }; streaming.remove(id) }

    /** v2 message ids are random, so order by timestamp instead of by id. */
    fun truncateFrom(messageId: String) {
        val at = find(messageId)?.info?.time?.created ?: Long.MAX_VALUE
        messages.removeAll { it.info.time.created >= at }
    }

    /**
     * Polling fallback: merge the server's authoritative history into the live UI without
     * wiping an in-flight stream. Returns (hasAssistantText, turnComplete).
     */
    suspend fun syncLive(): LiveSync {
        val list = api.messages(id, directory, 200)
        var changed = false
        // The server stores the user text with an injected "\nNow: …" suffix: compare cleaned text
        // and drop the optimistic bubble instead of showing the same message twice.
        val serverUserTexts = list.filter { it.info.isUser }.flatMap { m ->
            m.parts.filter { it.type == "text" }.map { it.text }
        }
        val duplicates = messages.filter { m ->
            m.id.startsWith("zzzz-local-") && matchesOptimisticUser(
                m.parts.filter { it.type == "text" }.joinToString("\n") { it.text }, serverUserTexts,
            )
        }
        if (duplicates.isNotEmpty()) {
            val ids = duplicates.map { it.id }.toSet()
            messages.removeAll { it.id in ids }
            changed = true
        }
        // Prefer the server clock of this turn's user message (phone and PC clocks may differ).
        val since = list.filter { it.info.isUser }.maxOfOrNull { it.info.time.created }
            ?.takeIf { it > 0 } ?: pendingUserAt
        val reply = assistantAfter(list, since)
        val hasText = reply != null
        val complete = reply?.info?.time?.completed != null
        for (m in list) {
            val existing = find(m.info.id)
            if (existing == null) {
                val cm = ChatMessage(m.info.id, m.info)
                cm.parts.addAll(m.parts)
                insert(cm)
                changed = true
            } else {
                m.parts.forEach { p ->
                    val old = existing.parts.firstOrNull { it.id == p.id }
                    if (old == null || old.text != p.text) changed = true
                    existing.upsertPart(p)
                }
                if (existing.info.time.completed != m.info.time.completed) { existing.info = m.info; changed = true }
            }
        }
        if (hasText && messages.any { it.id.startsWith("zzzz-stream-") }) {
            messages.removeAll { it.id.startsWith("zzzz-stream-") }
            changed = true
        }
        return LiveSync(hasText, complete, changed)
    }

    suspend fun load() {
        try {
            val list = api.messages(id, directory, 200)
            val fresh = list.map { m -> ChatMessage(m.info.id, m.info).also { it.parts.addAll(m.parts) } }
            // Keep optimistic local messages AND an in-flight stream across an SSE reconnect reload.
            val preserved = messages.filter { m ->
                if (fresh.any { it.info.id == m.id }) return@filter false
                if (m.id in streaming) return@filter true
                m.id.startsWith("zzzz-local-") && fresh.none { f ->
                    f.info.isUser && matchesOptimisticUser(
                        m.parts.filter { p -> p.type == "text" }.joinToString("\n") { it.text },
                        f.parts.filter { p -> p.type == "text" }.map { it.text },
                    ) && f.info.time.created >= m.info.time.created - 5000
                }
            }
            messages.clear()
            messages.addAll(fresh)
            preserved.forEach(::insert)
            streaming.removeAll { id -> fresh.any { it.info.id == id } }
            initialIds.clear(); initialIds.addAll(fresh.map { it.id })
            // Do NOT clear `working` here: load() also runs on SSE reconnects, i.e. mid-turn.
            live = true
            loadError = null
            runCatching { api.todos(id, directory) }.getOrNull()?.let { todos = parseTodos(it) }
        } catch (e: Exception) {
            loadError = e.message ?: "Could not load the chat"
        } finally {
            loading = false
        }
    }

    private val pending = LiveTextBuffer()
    private var flushQueued = false
    private val frameHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val flusher = Runnable { flushQueued = false; flushDeltas() }

    private fun flushDeltas() {
        val keys = pending.keys()
        if (keys.isEmpty()) return
        for (key in keys) {
            val text = pending.take(key) ?: continue
            val m = find(key.first) ?: continue
            val i = m.parts.indexOfFirst { it.id == key.second }
            if (i >= 0) m.parts[i] = m.parts[i].withText(m.parts[i].text + text)
        }
    }

    /**
     * v2 streams text with `session.text.started/delta/ended` carrying an
     * `assistantMessageID` instead of v1's part IDs. Deltas go through the same
     * per-frame buffer so the reply grows word by word without leaving the chat.
     */
    private fun v2Text(type: String, p: JsonObject) {
        // v2.4.2 uses these exact spellings; tolerate camel-case variants from other 2.x builds.
        val mid = p.str("assistantMessageID") ?: p.str("assistantMessageId") ?: p.str("messageID") ?: return
        val sid = p.str("sessionID") ?: p.str("sessionId") ?: p.obj("session")?.str("id")
        if (sid != null && sid != id) return
        val field = if (type.startsWith("session.reasoning")) "reasoning" else "text"
        val partId = mid + ":" + field
        fun ensure(): ChatMessage {
            find(mid)?.let { streaming += mid; return it }
            // replace the optimistic empty bubble with the real streaming message
            messages.removeAll { it.id.startsWith("zzzz-stream-") }
            streaming.removeAll { it.startsWith("zzzz-stream-") }
            val m = ChatMessage(mid, MessageInfo(id = mid, sessionID = this.id, role = "assistant", time = TimeInfo(created = System.currentTimeMillis())))
            insert(m)
            streaming += mid
            return m
        }
        when {
            type.endsWith(".started") -> {
                val m = ensure()
                m.upsertPart(Part(kotlinx.serialization.json.buildJsonObject {
                    put("id", JsonPrimitive(partId))
                    put("messageID", JsonPrimitive(mid))
                    put("type", JsonPrimitive(field))
                    put("text", JsonPrimitive(""))
                }))
            }
            type.endsWith(".delta") -> {
                ensure()
                val delta = p.str("delta") ?: return
                pending.append(mid, partId, delta)
                if (!flushQueued) { flushQueued = true; frameHandler.postDelayed(flusher, 24) }
            }
            type.endsWith(".ended") -> {
                flushDeltas()
                val text = p.str("text") ?: return
                val m = find(mid) ?: return
                val i = m.parts.indexOfFirst { it.id == partId }
                if (i >= 0) m.parts[i] = m.parts[i].withText(text)
            }
        }
    }

    fun onEvent(type: String, props: JsonObject) {
        val next = reduceLive(LiveUi(working, tools.toList(), turnEnded), type, props)
        working = next.working
        turnEnded = next.ended
        if (next.tools.size != tools.size) { tools.clear(); tools.addAll(next.tools) }
        if (type.startsWith("session.tool.") || type.startsWith("tool.")) return
        if (type.startsWith("session.text.") || type.startsWith("session.reasoning.")) {
            v2Text(type, props)
            return
        }
        // any other part event must see the text accumulated so far
        if (type != "message.part.delta") flushDeltas()
        when (type) {
            "message.updated" -> {
                val info = props.obj("info")?.let { runCatching { OcJson.decodeFromJsonElement(MessageInfo.serializer(), it) }.getOrNull() } ?: return
                val m = find(info.id)
                if (m != null) m.info = info else {
                    // the real user message replaces the "local" one (the one we showed right away)
                    if (info.role == "user") messages.removeAll { it.id.startsWith("zzzz-local-") }
                    insert(ChatMessage(info.id, info))
                }
            }
            "message.removed" -> props.str("messageID")?.let { mid -> messages.removeAll { it.id == mid } }
            "message.part.updated" -> {
                val part = props.obj("part")?.let(::Part) ?: return
                val m = find(part.messageID) ?: insert(ChatMessage(part.messageID, MessageInfo(id = part.messageID, sessionID = id, role = "assistant")))
                m.upsertPart(part)
            }
            "message.part.delta" -> {
                if (props.str("field") != "text") return
                val mid = props.str("messageID") ?: return
                val pid = props.str("partID") ?: return
                // Tokens arrive dozens per second: buffer them and apply at most once per frame.
                pending.append(mid, pid, props.str("delta") ?: "")
                if (!flushQueued) { flushQueued = true; frameHandler.postDelayed(flusher, 24) }
            }
            "message.part.removed" -> {
                val m = find(props.str("messageID") ?: return) ?: return
                val pid = props.str("partID")
                m.parts.removeAll { it.id == pid }
            }
            "todo.updated" -> props.arr("todos")?.let { todos = parseTodos(it) }
        }
    }

    private fun find(mid: String) = messages.firstOrNull { it.id == mid }

    /** v2 ids are random; messages are ordered chronologically by their creation time. */
    private fun insert(m: ChatMessage): ChatMessage {
        val at = m.info.time.created
        var i = messages.size
        while (i > 0 && messages[i - 1].info.time.created > at) i--
        messages.add(i, m)
        return m
    }

    private fun parseTodos(a: kotlinx.serialization.json.JsonArray) = a.mapNotNull {
        val o = it as? JsonObject ?: return@mapNotNull null
        Todo(o.str("content") ?: "", o.str("status") ?: "pending", o.str("priority") ?: "medium")
    }
}
