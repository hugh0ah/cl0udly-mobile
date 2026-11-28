package app.ocmobile

import app.ocmobile.api.OcJson
import app.ocmobile.api.parseConfigAgents
import app.ocmobile.data.LiveUi
import app.ocmobile.data.reduceLive
import app.ocmobile.data.resolvedAgent
import app.ocmobile.data.shouldEndWorking
import app.ocmobile.data.Updater
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Versioned updates, the 1.5 s anti-stall poll, and PC agent/mode preservation. */
class V2ReleaseAndModeTest {
    private fun res(n: String) = javaClass.getResource("/fx/v2/$n")!!.readText()

    @Test fun releaseNamesAreVersionedAndComparedByCode() {
        val name = "OpenRemote v2.4.2 (Build #123)"
        assertEquals(123, Updater.buildOf(name))
        assertEquals("2.4.2", Updater.versionOf(name, "latest"))
        assertTrue(Updater.isNewer(123, 242))
        assertTrue(Updater.isNewer(124, 24200 + 123))
        assertFalse(Updater.isNewer(123, 24200 + 123))
        assertEquals(0, Updater.buildOf("OpenRemote 2.4.2"))
    }

    @Test fun workingEndsOnlyWhenServerHasAFinishedReply() {
        var working = LiveUi(working = true)
        assertFalse(shouldEndWorking(true, false)) // partial reply during streaming
        assertFalse(shouldEndWorking(false, true))
        assertTrue(shouldEndWorking(true, true))
        val end = OcJson.parseToJsonElement("""{"sessionID":"ses_1"}""") as JsonObject
        working = reduceLive(working, "session.execution.succeeded", end)
        assertFalse(working.working)
        assertTrue(working.ended)
        assertTrue("SSE end also closes Working with content", shouldEndWorking(true, false, working.ended))
        assertTrue("stop/abort closes Working even with no assistant text", shouldEndWorking(false, false, true))
    }

    @Test fun customAgentsFromPcConfigAreLoaded() {
        val agents = parseConfigAgents(OcJson.parseToJsonElement(res("config-agents.json")))
        val ids = agents.map { it.key }.toSet()
        assertTrue("wheels" in ids)
        assertTrue("orquestador" in ids)
        assertTrue(agents.all { it.id.isNotBlank() })
        assertTrue(agents.all { it.mode == "primary" })
    }

    @Test fun sessionAgentIsNeverResetToBuild() {
        assertEquals("orchestrator", resolvedAgent("orchestrator", "build"))
        assertEquals("plan", resolvedAgent(null, "plan"))
        assertEquals("build", resolvedAgent("", "build"))
    }
}
