package app.ocmobile

import app.ocmobile.api.clampLimit
import app.ocmobile.api.OcJson
import app.ocmobile.api.Session
import app.ocmobile.data.Updater
import app.ocmobile.api.obj
import app.ocmobile.api.str
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wire shapes emitted by OpenCode v2.4.2 REST routes and the event stream. */
class V2ProtocolTest {
    @Test fun sessionUsesLocationDirectory() {
        val raw = """{"id":"ses_1","title":"Hi","time":{"created":1},"projectID":"p","location":{"directory":"/tmp/project"}}"""
        val s = OcJson.decodeFromString(Session.serializer(), raw)
        assertEquals("ses_1", s.id)
        assertEquals("/tmp/project", s.location?.str("directory"))
        assertTrue(s.directory.isEmpty())
    }

    @Test fun eventEnvelopeHasTopLevelTypeAndData() {
        val raw = """{"id":"evt_1","created":1,"type":"session.text.delta","data":{"sessionID":"ses_1","assistantMessageID":"msg_1","ordinal":0,"delta":"hello"},"location":{"directory":"/tmp/project"}}"""
        val o = OcJson.parseToJsonElement(raw) as JsonObject
        assertEquals("session.text.delta", o.str("type"))
        assertEquals("hello", o.obj("data")?.str("delta"))
        assertEquals("/tmp/project", o.obj("location")?.str("directory"))
    }

    @Test fun wrappedListIsUnwrappable() {
        val raw = """{"location":{"directory":"/tmp/project"},"data":[{"id":"ses_1","location":{"directory":"/tmp/project"}}],"cursor":{"previous":null,"next":null}}"""
        val o = OcJson.parseToJsonElement(raw) as JsonObject
        assertEquals("ses_1", (o["data"] as? kotlinx.serialization.json.JsonArray)?.get(0)?.let { (it as JsonObject).str("id") })
    }

    @Test fun limitsNeverExceedV2Maximum() {
        assertEquals(200, clampLimit(1000))
        assertEquals(200, clampLimit(500))
        assertEquals(200, clampLimit(201))
        assertEquals(4, clampLimit(4))
        assertEquals(1, clampLimit(0))
    }

    @Test fun updateVersionCompare() {
        assertTrue(Updater.compare("2.4.2", "2.4.1") > 0)
        assertEquals(0, Updater.compare("2.4.2", "2.4.2"))
        assertTrue(Updater.compare("2.4.2", "0.0.2 beta-2") > 0)
    }

    @Test fun officialPairingQrPayload() {
        val raw = """{"code":"aU5kPN9q9SLpFh__EttGwg","urls":["http://192.168.1.5:4096","https://abc.opentunnel.xyz"]}"""
        val o = OcJson.parseToJsonElement(raw) as JsonObject
        val code = o.str("code")!!
        assertTrue(code.matches(Regex("^[A-Za-z0-9_-]+\$")))
        val urls = (o["urls"] as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content }
        assertEquals(2, urls.size)
        assertTrue(urls.last().endsWith("opentunnel.xyz"))
    }
}
