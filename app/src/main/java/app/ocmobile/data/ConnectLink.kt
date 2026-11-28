package app.ocmobile.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.ocmobile.Graph
import app.ocmobile.api.OcJson
import app.ocmobile.api.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.net.URLDecoder

/**
 * Connecting to an OpenCode server by QR code or deep link.
 *
 * Supported forms:
 *  - the official v2 QR payload: `{"code":"…","urls":["http://192.168.1.5:4096", "https://…opentunnel.xyz"]}`
 *  - the official one-time link: `http(s)://host/auth/connect/<code>`
 *  - `opencodepair://remote?u=<url>&port=<port>&p=<token>&code=<code>&n=<name>`
 *  - the legacy OpenRemote link: `cl0udly://connect?n=…&u=…&p=…`
 *
 * A code is exchanged for a 30-day token at `/auth/connect/<code>` before the
 * device is saved; the token then works as the Basic-auth password.
 */
object ConnectLink {
    /** [session]: the chat open on the computer when the code was shown; it opens right after connecting. */
    data class Offer(
        val name: String,
        val url: String,
        val password: String,
        val code: String? = null,
        val urls: List<String> = emptyList(),
        val session: String? = null,
        val auth: String = "basic",
    )

    /** Waits for confirmation in the dialog (Root). */
    var pending by mutableStateOf<Offer?>(null)

    private val codePattern = Regex("^[A-Za-z0-9_-]+$")

    /** Parsed with java.net.URI so the same code runs on Android and in JVM unit tests. */
    private data class Parts(val scheme: String?, val host: String?, val authority: String?, val path: String?, val query: Map<String, String>)

    private fun parts(raw: String): Parts? {
        val u = runCatching { URI(raw) }.getOrNull() ?: return null
        val q = HashMap<String, String>()
        u.rawQuery?.split('&')?.forEach { part ->
            if (part.isBlank()) return@forEach
            val i = part.indexOf('=')
            val k = runCatching { URLDecoder.decode(if (i < 0) part else part.substring(0, i), "UTF-8") }.getOrDefault(part)
            val v = if (i < 0) "" else runCatching { URLDecoder.decode(part.substring(i + 1), "UTF-8") }.getOrDefault(part.substring(i + 1))
            q[k] = v
        }
        return Parts(u.scheme?.lowercase(), u.host, u.authority, u.rawPath, q)
    }

    fun parse(raw: String): Offer? = runCatching {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) return parseJson(trimmed)
        val u = parts(trimmed) ?: return null
        when (u.scheme) {
            "opencodepair" -> parsePairLink(u)
            "cl0udly" -> parseLegacyLink(u)
            "http", "https" -> parseConnectLink(u)
            else -> null
        }
    }.getOrNull()

    /** The official QR is JSON; the code works once and expires in 5 minutes. */
    private fun parseJson(raw: String): Offer? {
        val o = OcJson.parseToJsonElement(raw) as? JsonObject ?: return null
        val urls = (o["urls"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { (it as? JsonPrimitive)?.content }
        val code = o.str("code")?.takeIf { it.isNotBlank() && codePattern.matches(it) }
        val password = o.str("password") ?: ""
        val name = o.str("name") ?: ""
        if (code != null) {
            val base = chooseUrl(urls) ?: return null
            return Offer(name, Devices.normalize(base), password, code = code, urls = urls)
        }
        // "legacy" JSON QR: {urls, username, password}
        val base = chooseUrl(urls) ?: return null
        return Offer(name, Devices.normalize(base), password, urls = urls)
    }

    /** Prefer a public tunnel, then the first address reachable from another device. */
    private fun chooseUrl(urls: List<String>): String? = urls.firstOrNull { it.contains("opentunnel", true) }
        ?: urls.firstOrNull { !isLoopback(it) }
        ?: urls.firstOrNull()

    private fun isLoopback(u: String) = listOf("127.0.0.1", "localhost", "0.0.0.0", "::1").any { u.contains(it, true) }

    /** `opencodepair://remote?...` — one URI for every pairing variant. */
    private fun parsePairLink(u: Parts): Offer? {
        if (!u.host.equals("remote", true)) return null
        fun param(vararg names: String) = names.firstNotNullOfOrNull { u.query[it]?.takeIf { v -> v.isNotBlank() } }
        val code = param("code", "c")?.takeIf { codePattern.matches(it) }
        val urls = parseUrls(param("urls", "url", "u"))
        val host = param("host", "h")
        // `p` is ambiguous in the wild (port or password): a numeric value is a port.
        val numericP = param("p")?.takeIf { it.toIntOrNull() != null }
        val port = (param("port") ?: numericP)?.toIntOrNull()
        val token = param("token", "t", "password", "pass")
            ?: param("p")?.takeIf { it.toIntOrNull() == null } ?: ""
        val url = host?.let {
            val scheme = param("scheme") ?: "http"
            val h = if (":" in it && !it.startsWith("[")) "[$it]" else it
            "$scheme://$h" + (port?.let { ":$it" } ?: "")
        } ?: urls.firstOrNull() ?: param("u")?.let { Devices.normalize(it) }
        ?: return null
        return Offer(
            name = param("name", "n") ?: "",
            url = Devices.normalize(url),
            password = token,
            code = code,
            urls = urls,
            session = param("session", "s"),
            auth = param("auth")?.takeIf { it.equals("bearer", true) }?.let { "bearer" } ?: "basic",
        )
    }

    private fun parseUrls(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            when {
                raw.trimStart().startsWith("[") ->
                    (OcJson.parseToJsonElement(raw) as? JsonArray ?: JsonArray(emptyList())).mapNotNull { (it as? JsonPrimitive)?.content }
                raw.trimStart().startsWith("{") -> parseJson(raw)?.urls.orEmpty()
                else -> raw.split(',', ';', '\n').mapNotNull { s ->
                    runCatching {
                        val u = URI(s.trim())
                        if (u.scheme?.lowercase() in setOf("http", "https")) "${u.scheme}://${u.authority}" else null
                    }.getOrNull()
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun parseConnectLink(u: Parts): Offer? {
        val code = u.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { codePattern.matches(it) } ?: return null
        if (u.path?.contains("/auth/connect/", true) != true) return null
        val base = (u.scheme ?: return null) + "://" + (u.authority ?: return null)
        return Offer("", Devices.normalize(base), "", code = code, urls = listOf(base))
    }

    private fun parseLegacyLink(u: Parts): Offer? {
        if (!u.host.equals("connect", true)) return null
        val url = u.query["u"]?.takeIf { it.isNotBlank() } ?: return null
        return Offer(
            u.query["n"].orEmpty(),
            Devices.normalize(url),
            u.query["p"].orEmpty(),
            session = u.query["s"]?.takeIf { it.isNotBlank() },
        )
    }

    /** A link or text from a QR code; false means it isn't a connection code. */
    fun offer(raw: String): Boolean {
        val o = parse(raw) ?: return false
        pending = o
        return true
    }

    /** Redeems the code (if any), adds (or updates) the device and makes it active. */
    suspend fun accept(o: Offer): Device {
        var password = o.password
        // A one-time code is redeemed at GET /auth/connect/<code> (Accept: application/json).
        // v2.4.2 returns a token used as the Basic password; a Bearer device keeps the token as-is.
        o.code?.let { password = Graph.api.redeemPairingCode(o.url, it) }
        Graph.api.probe(o.url, password, o.auth)
        Graph.devices.list.value.filter { it.url == o.url }.forEach { Graph.devices.remove(it.id) }
        val d = Graph.devices.add(o.name, o.url, password, o.auth)
        Graph.devices.select(d.id)
        return d
    }
}
