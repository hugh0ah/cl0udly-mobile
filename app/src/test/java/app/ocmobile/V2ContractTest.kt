package app.ocmobile

import app.ocmobile.api.OcJson
import app.ocmobile.api.parseEvent
import app.ocmobile.api.parseMessages
import app.ocmobile.api.parseV2AuthMethods
import app.ocmobile.api.parseV2Integrations
import app.ocmobile.api.parseV2Models
import app.ocmobile.api.parseV2Providers
import app.ocmobile.api.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire payloads captured verbatim from `/usr/bin/opencode` v2.4.2 on 2026-11-28:
 * `/api/provider`, `/api/model`, `/api/model/default`, `/api/config`, `/api/integration`,
 * `/api/session/{id}/message?limit=200` and the `/api/event` stream of a full turn.
 * Personal paths in them were replaced with /workspace/project before storing.
 */
class V2ContractTest {
    private fun res(n: String) = javaClass.getResource("/fx/v2/$n")!!.readText()
    private fun json(n: String) = OcJson.parseToJsonElement(res(n))

    @Test fun providersAndModelsAreNotEmpty() {
        val providers = json("providers.json")
        val models = json("models.json")
        val defaults = json("model-default.json")
        val parsed = parseV2Providers(providers, models, defaults)
        assertTrue("connected providers must not be empty", parsed.providers.isNotEmpty())
        val oc = parsed.providers.first { it.id == "opencode" }
        assertTrue("opencode must expose all server models", oc.models.size > 50)
        assertEquals("Big Pickle", oc.models["big-pickle"]?.name)
        assertTrue(oc.models["big-pickle"]!!.supportsImages.not())
        assertEquals("opencode", defaults.let { parseV2Providers(providers, models, it).default.keys.first() })
        assertEquals(84, parseV2Models(models).size)
    }

    @Test fun configIsOnlyAFileList() {
        val cfg = json("config.json")
        assertTrue(cfg is JsonArray)
        assertTrue("v2 /api/config lists config locations, not models", (cfg as JsonArray).all { it is JsonObject && it["type"] != null })
    }

    @Test fun integrationsProvideAuthMethods() {
        val integrations = json("integrations.json")
        val all = parseV2Integrations(integrations)
        assertTrue(all.all.size > 100)
        val methods = parseV2AuthMethods(integrations)
        assertTrue(methods["opencode"]!!.any { it.type == "api" })
        assertTrue(methods["opencode"]!!.any { it.type == "oauth" })
    }

    @Test fun flatV2MessagesBecomeFullHistory() {
        val envelope = json("messages.json") as JsonObject
        val history = parseMessages(envelope["data"] ?: envelope)
        assertEquals("idle markers are not messages", 2, history.size)
        assertEquals("user", history[0].info.role)
        assertEquals("Reply with exactly: HELLO_FROM_V2", history[0].parts.first().text)
        assertEquals("assistant", history[1].info.role)
        assertTrue(history[1].info.time.created >= history[0].info.time.created)
        assertTrue("reasoning part survived", history[1].parts.any { it.type == "reasoning" })
        assertEquals("HELLO_FROM_V2", history[1].parts.first { it.type == "text" }.text)
        assertEquals("opencode", history[1].info.model?.providerID)
        assertTrue(history[1].info.tokens!!.input > 0)
    }

    @Test fun sseTurnStreamsAssistantTextAndEnds() {
        val events = res("events.txt").lines().filter { it.startsWith("data:") }
            .mapNotNull { parseEvent(it.removePrefix("data:").trim()) }
        assertTrue(events.isNotEmpty())
        assertEquals("server.connected", events.first().type)
        val text = StringBuilder()
        events.filter { it.type == "session.text.delta" }.forEach { text.append(it.props.str("delta")) }
        assertEquals("HELLO_FROM_V2", text.toString())
        assertTrue(events.any { it.type == "session.reasoning.delta" })
        assertTrue("turn end event exists for the fallback refresh", events.any { it.type == "session.execution.succeeded" })
        val ended = events.first { it.type == "session.text.ended" }
        assertEquals("HELLO_FROM_V2", ended.props.str("text"))
    }
}
