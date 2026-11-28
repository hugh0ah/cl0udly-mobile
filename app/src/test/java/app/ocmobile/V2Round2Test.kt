package app.ocmobile

import app.ocmobile.api.OcJson
import app.ocmobile.api.AgentInfo
import app.ocmobile.api.parseEvent
import app.ocmobile.api.parseV2Providers
import app.ocmobile.api.str
import app.ocmobile.data.ConnectLink
import app.ocmobile.data.LiveTextBuffer
import app.ocmobile.data.visibleAgents
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Round-2 regressions with payloads captured from a real v2.4.2 server (custom agents + multi-delta stream). */
class V2Round2Test {
    private fun res(n: String) = javaClass.getResource("/fx/v2/$n")!!.readText()
    private fun json(n: String) = OcJson.parseToJsonElement(res(n))

    @Test fun liveAssistantTextAppearsBeforeTurnEnd() {
        val events = res("events-multi.txt").lines().filter { it.startsWith("data:") }
            .mapNotNull { parseEvent(it.removePrefix("data:").trim()) }
        val buffer = LiveTextBuffer()
        val mid = events.first { it.type == "session.text.started" }.props.str("assistantMessageID")!!
        var textBeforeEnd = ""
        var endIndex = -1
        events.forEachIndexed { i, e ->
            when (e.type) {
                "session.text.delta" -> {
                    buffer.append(mid, "$mid:text", e.props.str("delta") ?: "")
                    // the UI reads the buffer on every frame, before the closing event
                    textBeforeEnd = buffer.value(mid to "$mid:text")
                }
                "session.execution.succeeded" -> if (endIndex < 0) endIndex = i
            }
        }
        assertTrue("stream had deltas before the turn ended", endIndex > 0)
        assertTrue("partial text was visible before session.execution.succeeded", textBeforeEnd.startsWith("White drifters"))
        assertEquals(1, buffer.keys().size)
        assertTrue("no duplicate streaming slots", buffer.keys().all { it.first == mid })
    }

    @Test fun everyVisiblePcAgentIsSelectable() {
        val envelope = json("agents.json") as JsonObject
        val all = OcJson.decodeFromJsonElement(ListSerializer(AgentInfo.serializer()), envelope["data"] as JsonArray)
        val visible = visibleAgents(all)
        val ids = visible.map { it.key }.toSet()
        listOf("wheels", "orquestador", "build", "plan", "general").forEach {
            assertTrue("$it must be selectable", it in ids)
        }
        assertEquals(all.count { !it.hidden }, visible.size)
    }

    @Test fun providersAndModelsFromRealCapture() {
        val parsed = parseV2Providers(json("providers.json"), json("models.json"), json("model-default.json"))
        assertTrue(parsed.providers.isNotEmpty())
        assertTrue(parsed.providers.first { it.id == "opencode" }.models.size >= 80)
        val defaultId = parsed.default["opencode"]
        assertEquals("seaglass-alpha-free", defaultId)
        assertTrue(parsed.providers.first { it.id == "opencode" }.models.containsKey(defaultId!!))
    }

    @Test fun pairingLinksAndQrParse() {
        val tunnel = ConnectLink.parse("https://abc123.opentunnel.xyz/auth/connect/aU5kPN9q9SLpFh__EttGwg")
        assertEquals("https://abc123.opentunnel.xyz", tunnel?.url)
        assertEquals("aU5kPN9q9SLpFh__EttGwg", tunnel?.code)

        val qr = ConnectLink.parse("""{"code":"abc_123","urls":["https://abc.opentunnel.xyz"]}""")
        assertEquals("abc_123", qr?.code)
        assertEquals("https://abc.opentunnel.xyz", qr?.url)

        val deep = ConnectLink.parse("opencodepair://remote?host=192.168.1.5&port=4096&token=tok123&n=PC")
        assertEquals("http://192.168.1.5:4096", deep?.url)
        assertEquals("tok123", deep?.password)
        assertEquals("PC", deep?.name)
    }
}
