package app.ocmobile.api

import app.ocmobile.Graph
import app.ocmobile.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ApiException(val code: Int, message: String) : IOException(message)

/** OpenCode v2.4.2 validates `limit` with Zod: `Expected a value less than or equal to 200 at ["limit"]`. */
internal fun clampLimit(value: Int): Int = value.coerceIn(1, 200)

/** REST API client for OpenCode v2 (`/api/...`); also reads v1-shaped answers when a 1.x server is used. */
class OpenCodeApi(private val prefs: Prefs) {
    val baseUrl get() = Graph.devices.active()?.url ?: "http://127.0.0.1:${prefs.serverPort}"
    private val password get() = Graph.devices.active()?.password ?: prefs.serverPassword
    private val jsonType = "application/json".toMediaType()

    val http: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 32 })
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** SSE client: the server sends a heartbeat every 10 s, so 30 s of silence means a dropped connection and we reconnect. */
    /** SSE stays open indefinitely; ping keeps mobile/NAT links alive. */
    val streamHttp: OkHttpClient = http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()

    /**
     * v2.4.2 accepts Basic auth (`opencode:<password-or-pairing-token>`). A device can also be
     * configured with a Bearer token for servers that use it; both go through this single place,
     * so REST and the SSE stream always carry the same credential.
     */
    private fun authHeader(password: String, auth: String?): String =
        if (auth == "bearer") "Bearer $password" else Credentials.basic("opencode", password)

    fun request(path: String, query: Map<String, String?> = emptyMap()): Request.Builder {
        val url = (baseUrl + path).toHttpUrl().newBuilder().apply {
            query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()
        return Request.Builder().url(url).header("Authorization", authHeader(password, Graph.devices.active()?.auth))
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { c ->
        c.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (!c.isCancelled) c.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) { c.resume(response) }
        })
    }

    private suspend fun call(
        method: String,
        path: String,
        query: Map<String, String?> = emptyMap(),
        body: JsonElement? = null,
    ): JsonElement? {
        val rb = body?.let { OcJson.encodeToString(JsonElement.serializer(), it).toRequestBody(jsonType) }
            ?: if (method == "GET" || method == "DELETE" && body == null) null else "{}".toRequestBody(jsonType)
        val req = request(path, query).method(method, rb).build()
        return http.newCall(req).await().use { r ->
            val text = withContext(Dispatchers.IO) { r.body.string() }
            if (!r.isSuccessful) throw ApiException(r.code, errorText(text, r.code))
            if (text.isBlank()) null else runCatching { OcJson.parseToJsonElement(text) }.getOrNull()?.let(::unwrap)
        }
    }

    /**
     * v2 wraps almost every answer in `{"location":…,"data":…}` (and lists in
     * `{"data":[…],"cursor":…}`); v1 returned the value itself. Unwrap the envelope
     * so the rest of the app can keep using one model everywhere.
     */
    private fun unwrap(el: JsonElement): JsonElement {
        val o = el as? JsonObject ?: return el
        val data = o["data"] ?: return el
        val keys = o.keys
        if (keys.any { it == "message" || it == "error" }) return el
        if (keys.size <= 5) return data
        return el
    }

    private fun errorText(body: String, code: Int): String {
        val o = runCatching { OcJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val msg = o?.str("message") ?: (o?.obj("data"))?.str("message") ?: (o?.arr("error")?.firstOrNull() as? JsonObject)?.str("message")
        return msg ?: "HTTP $code" + body.take(200).let { if (it.isBlank()) "" else ": $it" }
    }

    /** v2 addresses a project with `location[directory]`; v1 used a plain `directory`. */
    private fun dir(d: String?) = mapOf("location[directory]" to d)

    // ---------- server ----------

    /** For readiness polling: a short timeout so a stuck request doesn't delay the next try. */
    private val healthHttp by lazy { http.newBuilder().callTimeout(2, TimeUnit.SECONDS).build() }

    /**
     * v2 has no `/global/health` (the web UI answers 404 for every unprefixed path).
     * `/api/info` is the real readiness route and reports the version; `/api/session`
     * is the fallback for servers that don't expose it. Both use Basic auth.
     */
    private suspend fun probeText(url: String, password: String, timeout: Boolean = false, auth: String? = null): Pair<Int, String> {
        val root = url.trimEnd('/')
        val client = if (timeout) healthHttp.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).build() else http
        suspend fun get(path: String): Pair<Int, String> {
            val req = Request.Builder().url(root + path).header("Authorization", authHeader(password, auth)).build()
            return client.newCall(req).await().use { r ->
                r.code to withContext(Dispatchers.IO) { r.body.string() }
            }
        }
        val info = get("/api/info")
        if (info.first == 401) return info
        if (info.first == 200) return info
        val sessions = get("/api/session")
        return if (sessions.first != 404) sessions else info
    }

    private fun versionOf(code: Int, text: String): String? {
        if (code != 200) return null
        val o = runCatching { OcJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        return o.str("version") ?: o.str("healthy")?.let { null } ?: "v2"
    }

    /** Round-trip latency to the active server, for the connection card (ms). */
    suspend fun latencyMs(): Long = withContext(Dispatchers.IO) {
        val t = System.nanoTime()
        http.newCall(request("/api/info").build()).execute().use { r ->
            if (!r.isSuccessful) -1L else (System.nanoTime() - t) / 1_000_000
        }
    }

    /** Readiness for the local server: returns the version, throws when it is not answering. */
    suspend fun healthVersionOrThrow(): String? {
        val (code, text) = probeText(baseUrl, password, timeout = true, auth = Graph.devices.active()?.auth)
        if (code != 200) throw ApiException(code, "health $code")
        return versionOf(code, text)
    }

    /** Checks another server before switching to it: null means fine, otherwise the reason. */
    suspend fun reachable(url: String, password: String, auth: String? = null): String? = try {
        val (code, _) = probeText(url, password, timeout = true, auth = auth)
        when (code) {
            401 -> "Wrong password"
            200 -> null
            else -> "Server answered $code"
        }
    } catch (e: Exception) { "Not reachable — is it on, on the same network, and is `opencode serve` running?" }

    suspend fun healthVersion(): String? = try {
        val (code, text) = probeText(baseUrl, password, auth = Graph.devices.active()?.auth)
        versionOf(code, text)
    } catch (_: Exception) { null }

    /** Checks a remote server's address and password before saving; returns the version or throws. */
    suspend fun probe(url: String, password: String, auth: String? = null): String {
        val (code, text) = probeText(url, password, auth = auth)
        if (code == 401) throw ApiException(401, "Wrong password")
        if (code != 200) throw ApiException(code, "Server answered $code")
        return versionOf(code, text) ?: "unknown"
    }

    /**
     * Official v2 pairing: a QR (or `opencodepair://remote`) carries a one-time code.
     * GET `/auth/connect/<code>` with `Accept: application/json` exchanges it for a
     * 30-day token, used afterwards as the Basic-auth password (`opencode:<token>`).
     */
    suspend fun redeemPairingCode(baseUrl: String, code: String): String {
        val trimmed = baseUrl.trimEnd('/')
        val req = Request.Builder().url("$trimmed/auth/connect/$code").header("Accept", "application/json").build()
        return http.newCall(req).await().use { r ->
            val text = withContext(Dispatchers.IO) { r.body.string() }
            when {
                r.code == 401 || r.code == 403 -> throw ApiException(r.code, "Pairing code expired or already used")
                !r.isSuccessful -> throw ApiException(r.code, "Pairing failed: HTTP ${r.code}")
                else -> (runCatching { OcJson.parseToJsonElement(text) as? JsonObject }.getOrNull())?.str("token")
                    ?: throw ApiException(r.code, "Pairing response had no token")
            }
        }
    }

    // ---------- sessions ----------

    /** v2 moved `directory` into `location.directory`; keep one shape for the UI. */
    private fun normalize(s: Session) = s.copy(directory = s.directory.ifBlank { s.location?.str("directory") ?: "" })

    suspend fun listSessions(directory: String? = null, limit: Int = 200, search: String? = null): List<Session> =
        OcJson.decodeFromJsonElement(
            ListSerializer(Session.serializer()),
            call("GET", "/api/session", dir(directory) + mapOf("limit" to clampLimit(limit).toString(), "search" to search)) ?: JsonArray(emptyList()),
        ).map(::normalize)

    suspend fun createSession(directory: String, title: String? = null, permission: JsonArray? = null): Session {
        val body = buildJsonObject {
            title?.let { put("title", it) }
            permission?.let { put("permission", it) }
        }
        return normalize(OcJson.decodeFromJsonElement(Session.serializer(), call("POST", "/api/session", dir(directory), body)!!))
    }

    suspend fun getSession(id: String, directory: String?): Session =
        normalize(OcJson.decodeFromJsonElement(Session.serializer(), call("GET", "/api/session/$id", dir(directory))!!))

    suspend fun renameSession(id: String, directory: String?, title: String) {
        call("PATCH", "/api/session/$id", dir(directory), buildJsonObject { put("title", title) })
    }

    suspend fun archiveSession(id: String, directory: String?) {
        // v2 2.1+ takes a boolean `archived`; 1.x took `time.archived` (a timestamp).
        call("PATCH", "/api/session/$id", dir(directory), buildJsonObject { put("archived", true) })
    }

    suspend fun setSessionPermission(id: String, directory: String?, rules: JsonArray) {
        call("PATCH", "/api/session/$id", dir(directory), buildJsonObject { put("permission", rules) })
    }

    suspend fun deleteSession(id: String, directory: String?) { call("DELETE", "/api/session/$id", dir(directory)) }

    suspend fun forkSession(id: String, directory: String?, messageID: String?): Session =
        normalize(OcJson.decodeFromJsonElement(
            Session.serializer(),
            call("POST", "/api/session/$id/fork", dir(directory), buildJsonObject { messageID?.let { put("messageID", it) } })!!,
        ))

    /** v2 calls compression "compact" and no longer takes provider/model here. */
    suspend fun summarize(id: String, directory: String?, providerID: String, modelID: String) {
        call("POST", "/api/session/$id/compact", dir(directory), buildJsonObject { })
    }

    /** v2 has no per-message delete route; the client keeps this as a no-op. */
    suspend fun deleteMessage(id: String, directory: String?, messageID: String) { }

    suspend fun abort(id: String, directory: String?) { call("POST", "/api/session/$id/interrupt", dir(directory)) }

    /** v2 reverts a session to its previous checkpoint (no messageID argument). */
    suspend fun revert(id: String, directory: String?, messageID: String) {
        call("DELETE", "/api/session/$id/revert", dir(directory))
    }

    /** v2 has no unrevert route; the app treats it as a no-op. */
    suspend fun unrevert(id: String, directory: String?) { }

    /** v2 reports active sessions in `/api/session/active`. */
    suspend fun statuses(directory: String?): Map<String, JsonObject> =
        (call("GET", "/api/session/active", dir(directory)) as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }?.toMap().orEmpty()

    suspend fun messages(id: String, directory: String?, limit: Int = 200): List<MessageWithParts> =
        parseMessages(call("GET", "/api/session/$id/message", dir(directory) + mapOf("limit" to clampLimit(limit).toString())) ?: JsonArray(emptyList()))

    /** v2 removed the todo endpoint; the UI simply shows no todos. */
    suspend fun todos(id: String, directory: String?): JsonArray = JsonArray(emptyList())

    suspend fun diff(id: String, directory: String?): JsonArray =
        call("GET", "/api/session/$id/diff", dir(directory)) as? JsonArray ?: JsonArray(emptyList())

    /**
     * v2's prompt takes `text` plus a `files` list instead of v1's `parts` array.
     * Model, agent and system instructions are set on the session with their own routes.
     */
    suspend fun promptAsync(
        id: String,
        directory: String?,
        parts: JsonArray,
        providerID: String?,
        modelID: String?,
        agent: String?,
        variant: String?,
        system: String? = null,
    ) {
        if (!providerID.isNullOrBlank() && !modelID.isNullOrBlank()) {
            runCatching {
                call("POST", "/api/session/$id/model", dir(directory), buildJsonObject {
                    putJsonObject("model") {
                        put("id", modelID); put("providerID", providerID)
                        variant?.takeIf { it.isNotBlank() }?.let { put("variant", it) }
                    }
                })
            }
        }
        if (!agent.isNullOrBlank()) runCatching {
            call("POST", "/api/session/$id/agent", dir(directory), buildJsonObject { put("agent", agent) })
        }
        if (!system.isNullOrBlank()) runCatching {
            call("PATCH", "/api/session/$id", dir(directory), buildJsonObject { put("instructions", system) })
        }
        val text = StringBuilder()
        val files = buildJsonArray {
            parts.forEach { p ->
                val o = p as? JsonObject ?: return@forEach
                when (o.str("type")) {
                    "text" -> {
                        val t = o.str("text") ?: return@forEach
                        // hidden synthetic notes stay in the text so the agent still sees them
                        if (text.isNotEmpty()) text.append('\n')
                        text.append(t)
                    }
                    "file" -> {
                        val uri = o.str("url") ?: o.str("uri") ?: return@forEach
                        add(buildJsonObject {
                            put("uri", uri)
                            o.str("filename")?.let { put("name", it) }
                            o.str("mime")?.let { put("description", it) }
                        })
                    }
                }
            }
        }
        val body = buildJsonObject {
            put("text", text.toString())
            if (!files.isEmpty()) put("files", files)
        }
        call("POST", "/api/session/$id/prompt", dir(directory), body)
    }

    // ---------- permissions and questions ----------

    /** v2 routes permission replies under the session, so remember which session asked. */
    private val permSessions = HashMap<String, String>()
    fun notePermissionSession(id: String, sessionID: String) { permSessions[id] = sessionID }

    suspend fun permissions(directory: String?): List<PermissionReq> {
        val list = (call("GET", "/api/permission/request", dir(directory)) as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(::parsePermission) }
        list.forEach { notePermissionSession(it.id, it.sessionID) }
        return list
    }

    suspend fun replyPermission(requestId: String, directory: String?, reply: String) {
        val sid = permSessions[requestId]
        val path = if (sid.isNullOrBlank()) "/api/permission/request/$requestId/reply"
                   else "/api/session/$sid/permission/$requestId/reply"
        call("POST", path, dir(directory), buildJsonObject { put("reply", reply) })
    }

    /** v2 replaced questions with per-session forms; there is no global list. */
    suspend fun questions(directory: String?): List<QuestionReq> = emptyList()

    suspend fun replyQuestion(requestId: String, directory: String?, answers: List<List<String>>) {
        val sid = permSessions[requestId].orEmpty()
        if (sid.isBlank()) return
        call("POST", "/api/session/$sid/form/$requestId/reply", dir(directory), buildJsonObject {
            putJsonArray("answers") { answers.forEach { a -> add(buildJsonArray { a.forEach { add(JsonPrimitive(it)) } }) } }
        })
    }

    suspend fun rejectQuestion(requestId: String, directory: String?) {
        val sid = permSessions[requestId].orEmpty()
        if (sid.isBlank()) return
        call("DELETE", "/api/session/$sid/form/$requestId", dir(directory))
    }

    // ---------- providers and models ----------

    suspend fun connectedProviders(): ProvidersResponse = try {
        val providersEl = call("GET", "/api/provider") ?: JsonArray(emptyList())
        val modelsEl = call("GET", "/api/model") ?: JsonArray(emptyList())
        val defaultEl = runCatching { call("GET", "/api/model/default") }.getOrNull()
        val v2 = parseV2Providers(providersEl, modelsEl, defaultEl)
        if (v2.providers.isNotEmpty()) v2
        else if (providersEl is JsonObject && providersEl["providers"] != null)
            OcJson.decodeFromJsonElement(ProvidersResponse.serializer(), providersEl)
        else v2
    } catch (_: Exception) { ProvidersResponse() }

    suspend fun allProviders(): AllProvidersResponse = try {
        val el = call("GET", "/api/integration") ?: JsonArray(emptyList())
        val parsed = parseV2Integrations(el)
        if (parsed.all.isNotEmpty()) parsed else {
            val connected = call("GET", "/api/provider") ?: JsonArray(emptyList())
            val list = (connected as? JsonArray).orEmpty().mapNotNull { o ->
                (o as? JsonObject)?.let { AllProvider(id = it.str("id") ?: "", name = it.str("name") ?: "") }
            }
            AllProvidersResponse(list, list.map { it.id })
        }
    } catch (_: Exception) { AllProvidersResponse() }

    /** v2 lists OAuth methods on each integration rather than in a global map. */
    suspend fun providerAuthMethods(): Map<String, List<AuthMethod>> = try {
        parseV2AuthMethods(call("GET", "/api/integration") ?: JsonArray(emptyList()))
    } catch (_: Exception) { emptyMap() }

    suspend fun setApiKey(providerId: String, key: String) {
        // v2 Credential.Key uses type "key" (verified against v2.4.2), not v1's "api".
        call("POST", "/api/credential", body = buildJsonObject {
            put("integrationID", providerId)
            putJsonObject("value") { put("type", "key"); put("key", key) }
            put("activate", true)
        })
    }

    /** v2 deletes a credential by its own id, so look it up by integration first. */
    suspend fun removeAuth(providerId: String) {
        val arr = call("GET", "/api/credential") as? JsonArray ?: return
        arr.forEach { e ->
            val o = e as? JsonObject ?: return@forEach
            if (o.str("integrationID") == providerId) {
                o.str("id")?.let { call("DELETE", "/api/credential/$it") }
            }
        }
    }

    private val oauthAttempts = HashMap<String, String>()

    /** Returns the sign-in link and a hint; method is an index from [providerAuthMethods]. */
    suspend fun oauthAuthorize(providerId: String, method: Int, inputs: Map<String, String> = emptyMap()): JsonObject {
        val r = call("POST", "/api/integration/$providerId/connect/oauth", body = buildJsonObject {
            put("methodID", method.toString())
            if (inputs.isNotEmpty()) putJsonObject("answer") { inputs.forEach { (k, v) -> put(k, v) } }
        }) as? JsonObject ?: JsonObject(emptyMap())
        r.str("id")?.let { oauthAttempts[providerId] = it }
        r.str("attemptID")?.let { oauthAttempts[providerId] = it }
        return r
    }

    /** Device-code sign-in waits for the user to confirm in the browser, hence the long timeout. */
    private val longHttp by lazy { http.newBuilder().readTimeout(10, TimeUnit.MINUTES).callTimeout(0, TimeUnit.MILLISECONDS).build() }

    suspend fun oauthCallback(providerId: String, method: Int, code: String?) {
        val attempt = oauthAttempts[providerId] ?: return
        val body = OcJson.encodeToString(JsonElement.serializer(), buildJsonObject { code?.let { put("code", it) } }).toRequestBody(jsonType)
        val req = request("/api/integration/$providerId/connect/oauth/$attempt/complete").post(body).build()
        longHttp.newCall(req).await().use { r ->
            val text = withContext(Dispatchers.IO) { r.body.string() }
            if (!r.isSuccessful) throw ApiException(r.code, errorText(text, r.code))
        }
    }

    /** v2 applies provider changes immediately; there is no dispose route. */
    suspend fun disposeAll() { }

    // ---------- config, agents, MCP ----------

    /** v2 `/api/config` lists config files rather than returning the config itself. */
    suspend fun config(): JsonObject = JsonObject(emptyMap())

    /**
     * v2's only config PATCH route accepts `shell` and nothing else; other settings are
     * file-based and have no REST equivalent. Keep a best-effort, non-failing behaviour.
     */
    suspend fun patchGlobalConfig(patch: JsonObject): JsonObject {
        if (patch.str("shell") == null) return JsonObject(emptyMap())
        return (runCatching { call("PATCH", "/api/experimental/config", body = buildJsonObject { put("shell", patch.str("shell")) }) }.getOrNull() as? JsonObject)
            ?: JsonObject(emptyMap())
    }

    suspend fun patchConfig(patch: JsonObject): JsonObject = patchGlobalConfig(patch)

    /** v2 scopes agents to a project via `location[directory]`; fall back to the global list. */
    suspend fun agents(directory: String? = null): List<AgentInfo> {
        val el = if (directory.isNullOrBlank()) null else
            runCatching { call("GET", "/api/agent", dir(directory)) }.getOrNull()
        val chosen = el ?: call("GET", "/api/agent") ?: JsonArray(emptyList())
        val fromApi = OcJson.decodeFromJsonElement(ListSerializer(AgentInfo.serializer()), chosen)
        val custom = parseConfigAgents(call("GET", "/api/config") ?: JsonArray(emptyList()))
        return fromApi + custom.filterNot { a -> fromApi.any { it.key == a.key } }
    }

    suspend fun commands(): List<NamedItem> =
        OcJson.decodeFromJsonElement(ListSerializer(NamedItem.serializer()), call("GET", "/api/command") ?: JsonArray(emptyList()))

    suspend fun skills(): List<NamedItem> =
        OcJson.decodeFromJsonElement(ListSerializer(NamedItem.serializer()), call("GET", "/api/skill") ?: JsonArray(emptyList()))

    /** v2 has no tool-list route; an empty list simply hides the capability panel. */
    suspend fun tools(providerId: String, modelId: String, directory: String?): JsonArray = JsonArray(emptyList())

    suspend fun mcpStatus(): JsonObject {
        val el = call("GET", "/api/mcp") ?: return JsonObject(emptyMap())
        return if (el is JsonObject) el else JsonObject(emptyMap())
    }

    suspend fun mcpConnect(name: String) { call("POST", "/api/experimental/mcp/$name/connect") }
    suspend fun mcpDisconnect(name: String) { call("POST", "/api/experimental/mcp/$name/disconnect") }

    suspend fun mcpAdd(name: String, config: JsonObject) {
        call("PUT", "/api/experimental/mcp/$name", body = config)
    }

    /** v2 reports the working directory through projects (`canonical`) rather than `/path`. */
    suspend fun serverDirectory(): String? = projects().mapNotNull { o ->
        (o as? JsonObject)?.let { it.str("canonical") ?: it.str("worktree") }
    }.firstOrNull()

    suspend fun projects(): JsonArray {
        val arr = call("GET", "/api/project") as? JsonArray ?: return JsonArray(emptyList())
        // v2 calls the folder `canonical`; the rest of the app reads `worktree`/`directory`.
        return JsonArray(arr.map { e ->
            val o = e as? JsonObject ?: return@map e
            val dir = o.str("canonical") ?: o.str("worktree")
            JsonObject(o.toMap() + listOfNotNull(
                dir?.let { "worktree" to JsonPrimitive(it) },
                dir?.let { "directory" to JsonPrimitive(it) },
            ).toMap())
        })
    }

    suspend fun findFiles(query: String, directory: String?): List<String> =
        (call("GET", "/api/fs/find", dir(directory) + mapOf("query" to query, "limit" to "20")) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        // fs/find's limit is capped as well; 20 is safely below it.

    /**
     * A file's contents from the server's computer (inside the project): text as is, anything else as
     * base64 with its type. For Remote Control, where the files are not on this phone.
     */
    suspend fun fileContent(path: String, directory: String?): JsonObject? =
        call("GET", "/api/fs/read/" + path.trimStart('/'), dir(directory)) as? JsonObject

    private fun JsonArray?.orEmpty() = this ?: JsonArray(emptyList())
}

/**
 * Pure mappers for the v2.4.2 provider/model contract, kept at file scope so unit tests can feed
 * JSON captured verbatim from `/usr/bin/opencode`:
 * `/api/provider` → `{"data":[{"id","name","activation"…}]}`,
 * `/api/model` → `{"data":[{"id","providerID","name","capabilities":{"input":["text","image"]},…}]}`.
 */
/** Custom agents declared in `opencode.json` (global or project) can be absent from `/api/agent`. */
internal fun parseConfigAgents(el: JsonElement): List<AgentInfo> {
    val arr = el as? JsonArray ?: (el as? JsonObject)?.get("data") as? JsonArray ?: JsonArray(emptyList())
    val out = LinkedHashMap<String, AgentInfo>()
    arr.forEach { e ->
        val doc = (e as? JsonObject)?.obj("info") ?: return@forEach
        val map = (doc["agents"] as? JsonObject ?: doc["agent"] as? JsonObject) ?: return@forEach
        map.forEach { (id, value) ->
            val o = value as? JsonObject ?: return@forEach
            out.putIfAbsent(id, AgentInfo(
                name = o.str("name")?.takeIf { it.isNotBlank() } ?: id,
                description = o.str("description"),
                mode = o.str("mode")?.takeIf { it.isNotBlank() } ?: "primary",
                hidden = o.bool("hidden") == true,
                id = id,
            ))
        }
    }
    return out.values.toList()
}

internal fun parseV2Models(el: JsonElement): List<ModelInfo> =
    (el as? JsonArray ?: (el as? JsonObject)?.get("data") as? JsonArray ?: JsonArray(emptyList())).mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: o.str("modelID") ?: return@mapNotNull null
        val provider = o.str("providerID") ?: return@mapNotNull null
        val caps = o.obj("capabilities")
        val inputs = (caps?.get("input") as? JsonArray ?: JsonArray(emptyList())).mapNotNull { (it as? JsonPrimitive)?.content }
        val variants = (o["variants"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { v ->
            (v as? JsonObject)?.str("id")?.let { it to v }
        }.toMap()
        val lim = o.obj("limit")
        ModelInfo(
            id = id,
            name = o.str("name")?.takeIf { it.isNotBlank() } ?: id,
            providerID = provider,
            family = o.str("family"),
            status = o.str("status"),
            capabilities = Caps(
                reasoning = inputs.contains("reasoning") || caps?.bool("reasoning") == true,
                attachment = inputs.contains("image") || inputs.contains("pdf"),
                toolcall = caps?.bool("tools") == true,
                input = Modalities(
                    text = "text" in inputs, image = "image" in inputs, pdf = "pdf" in inputs,
                    audio = "audio" in inputs, video = "video" in inputs,
                ),
            ),
            limit = Limit(context = lim?.long("context") ?: 0, output = lim?.long("output") ?: 0),
            cost = (o["cost"] as? JsonArray)?.firstOrNull() as? JsonObject,
            variants = variants.ifEmpty { null },
            release_date = o.obj("time")?.long("released")?.takeIf { it > 0 }?.toString(),
        )
    }

internal fun parseV2Providers(
    providersEl: JsonElement,
    modelsEl: JsonElement,
    defaultEl: JsonElement? = null,
): ProvidersResponse {
    val models = parseV2Models(modelsEl)
    val byProvider = models.groupBy { it.providerID }
    val ids = LinkedHashSet<String>()
    val names = HashMap<String, String>()
    (providersEl as? JsonArray ?: (providersEl as? JsonObject)?.get("data") as? JsonArray ?: JsonArray(emptyList())).forEach { e ->
        val o = e as? JsonObject ?: return@forEach
        val id = o.str("id") ?: o.str("integrationID") ?: return@forEach
        ids += id
        names[id] = o.str("name")?.takeIf { it.isNotBlank() } ?: id
    }
    // A model can be usable even before its integration shows up in /api/provider.
    models.forEach { ids.add(it.providerID) }
    val list = ids.map { id ->
        ProviderInfo(id = id, name = names[id] ?: id, models = byProvider[id].orEmpty().associateBy { it.id })
    }
    val def = defaultEl as? JsonObject
    val defModel = def?.obj("data") ?: def
    val defaults = defModel?.str("providerID")?.let { pid ->
        defModel.str("id")?.let { mid -> mapOf(pid to mid) }
    } ?: emptyMap()
    return ProvidersResponse(list, defaults)
}

internal fun parseV2Integrations(el: JsonElement): AllProvidersResponse {
    val arr = el as? JsonArray ?: (el as? JsonObject)?.get("data") as? JsonArray ?: JsonArray(emptyList())
    val list = arr.mapNotNull { e ->
        (e as? JsonObject)?.let { AllProvider(id = it.str("id") ?: "", name = it.str("name") ?: "") }
    }.filter { it.id.isNotBlank() }
    return AllProvidersResponse(list, list.map { it.id })
}

internal fun parseV2AuthMethods(el: JsonElement): Map<String, List<AuthMethod>> {
    val arr = el as? JsonArray ?: (el as? JsonObject)?.get("data") as? JsonArray ?: JsonArray(emptyList())
    return arr.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val methods = (o["methods"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { m ->
            val mo = m as? JsonObject ?: return@mapNotNull null
            when (mo.str("type")) {
                "key", "env" -> AuthMethod("api", mo.str("label") ?: "API key")
                "oauth" -> AuthMethod("oauth", mo.str("label") ?: "Sign in")
                else -> null
            }
        }
        id to methods
    }.toMap()
}
