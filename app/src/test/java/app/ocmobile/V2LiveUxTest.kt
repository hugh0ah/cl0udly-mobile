package app.ocmobile

import app.ocmobile.api.OcJson
import app.ocmobile.api.AgentInfo
import app.ocmobile.api.parseEvent
import app.ocmobile.api.parseMessages
import app.ocmobile.api.str
import app.ocmobile.data.LiveTextBuffer
import app.ocmobile.data.LiveUi
import app.ocmobile.data.modeAgents
import app.ocmobile.data.reduceLive
import app.ocmobile.data.subAgents
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies the exact UX sequence: Working -> live deltas -> tool blocks -> consolidated history. */
class V2LiveUxTest {
    private fun res(n: String) = javaClass.getResource("/fx/v2/$n")!!.readText()

    @Test fun workingThenDeltasThenConsolidation() {
        val events = res("events-multi.txt").lines().filter { it.startsWith("data:") }
            .mapNotNull { parseEvent(it.removePrefix("data:").trim()) }
        val mid = events.first { it.type == "session.text.started" }.props.str("assistantMessageID")!!
        var live = LiveUi()
        val buffer = LiveTextBuffer()
        var workingWhenDeltas = false
        var textBeforeEnd = ""
        var endSeen = false
        events.forEach { e ->
            live = reduceLive(live, e.type, e.props)
            if (e.type == "session.text.delta") {
                workingWhenDeltas = live.working
                buffer.append(mid, "$mid:text", e.props.str("delta") ?: "")
                textBeforeEnd = buffer.value(mid to "$mid:text")
            }
            if (e.type == "session.execution.succeeded") {
                assertFalse("working is cleared at the end", live.working)
                endSeen = true
            }
        }
        assertTrue("Working state active while deltas arrived", workingWhenDeltas)
        assertTrue("partial reply was visible before the end", textBeforeEnd.startsWith("White drifters"))
        assertTrue("turn end was observed", endSeen)

        // Consolidation replaces streaming state with the authoritative history, once.
        val envelope = OcJson.parseToJsonElement(res("messages.json")) as JsonObject
        val history = parseMessages(envelope["data"] ?: envelope)
        val assistant = history.filter { !it.info.isUser }
        assertEquals("no duplicate assistant bubble", 1, assistant.size)
        assertTrue(assistant[0].parts.any { it.type == "text" && it.text.isNotBlank() })
    }

    @Test fun sessionIdIsAcceptedAtRootOrInProperties() {
        val root = parseEvent("""{"type":"session.text.delta","sessionID":"ses_root","data":{"assistantMessageID":"msg_1","delta":"hola"}}""")
        assertEquals("ses_root", root?.props?.str("sessionID"))
        val nested = parseEvent("""{"type":"session.text.delta","data":{"sessionID":"ses_nested","assistantMessageID":"msg_1","delta":"hi"}}""")
        assertEquals("ses_nested", nested?.props?.str("sessionID"))
    }

    @Test fun toolCallsBuildTheCollapsibleBlock() {
        val props = OcJson.parseToJsonElement("""{"sessionID":"ses_1","name":"bash","input":{"command":"echo hi"}}""") as JsonObject
        var live = LiveUi(working = true)
        live = reduceLive(live, "session.tool.called", props)
        live = reduceLive(live, "session.tool.called", props)
        assertEquals(listOf("bash"), live.tools)
    }

    @Test fun projectModesAreSplitFromSubagents() {
        val envelope = OcJson.parseToJsonElement(res("agents.json")) as JsonObject
        val all = OcJson.decodeFromJsonElement(ListSerializer(AgentInfo.serializer()), envelope["data"] as JsonArray)
        val modes = modeAgents(all).map { it.key }.toSet()
        val subs = subAgents(all).map { it.key }.toSet()
        listOf("build", "plan", "orchestrator", "wheels", "orquestador").forEach { assertTrue("$it in Modo", it in modes) }
        listOf("general", "explore").forEach { assertTrue("$it in Subagentes", it in subs) }
        assertTrue("subagents are not modes", subs.none { it in modes })
    }
}
