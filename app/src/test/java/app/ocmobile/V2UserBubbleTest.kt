package app.ocmobile

import app.ocmobile.api.OcJson
import app.ocmobile.api.MessageInfo
import app.ocmobile.api.MessageWithParts
import app.ocmobile.api.Part
import app.ocmobile.api.TimeInfo
import app.ocmobile.api.cleanUserText
import app.ocmobile.api.parseMessages
import app.ocmobile.data.assistantAfter
import app.ocmobile.data.matchesOptimisticUser
import app.ocmobile.data.shouldEndWorking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Last real-mobile issues: injected Now: line, duplicate optimistic bubble, premature Stop. */
class V2UserBubbleTest {
    private val stamp = "\nNow: Saturday, 28 November 2026, 16:14 (Europe/Madrid)"

    @Test fun serverTimestampIsStrippedFromUserText() {
        assertEquals("hola", cleanUserText("hola$stamp"))
        assertEquals("line 1\nline 2", cleanUserText("line 1\nline 2$stamp"))
        assertEquals("plain", cleanUserText("plain"))
    }

    @Test fun parsedUserMessageIsCleanAndRightAligned() {
        val raw = """[{"id":"msg_u","type":"user","time":{"created":1000},"text":"hola$stamp"}]"""
        val parsed = parseMessages(OcJson.parseToJsonElement(raw))
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].info.isUser)
        assertEquals("hola", parsed[0].parts.first().text)
    }

    @Test fun optimisticBubbleMatchesCleanedServerText() {
        assertTrue(matchesOptimisticUser("hola", listOf("hola$stamp")))
        assertTrue(matchesOptimisticUser("hola$stamp", listOf("hola")))
        assertFalse(matchesOptimisticUser("otra cosa", listOf("hola$stamp")))
    }

    @Test fun stopStaysOnUntilAnAssistantReplyAfterThisTurnFinishes() {
        val old = msg("old", assistant = true, at = 500, text = "previous reply", complete = 900)
        val user = msg("u", assistant = false, at = 1000, text = "hola$stamp", complete = null)
        val partial = msg("a", assistant = true, at = 1100, text = "Thinking", complete = null)
        val done = msg("a", assistant = true, at = 1100, text = "Answer", complete = 1200)
        val since = 1000L

        assertFalse("old assistant reply does not end this turn", assistantAfter(listOf(old, user), since) != null)
        assertEquals("partial reply is visible", "Thinking", assistantAfter(listOf(user, partial), since)?.parts?.first()?.text)
        assertFalse("Working stays on with only a partial reply", shouldEndWorking(true, false, false))

        val finished = assistantAfter(listOf(user, done), since)!!
        assertTrue("finished assistant reply ends the turn", shouldEndWorking(true, finished.info.time.completed != null, true))
        assertTrue(finished.info.isUser.not())
    }

    private fun msg(id: String, assistant: Boolean, at: Long, text: String, complete: Long?): MessageWithParts {
        val role = if (assistant) "assistant" else "user"
        val info = MessageInfo(id = id, role = role, time = TimeInfo(created = at, completed = complete))
        val part = Part(JsonObject(mapOf(
            "id" to JsonPrimitive("$id:text"), "messageID" to JsonPrimitive(id),
            "type" to JsonPrimitive("text"), "text" to JsonPrimitive(text),
        )))
        return MessageWithParts(info, listOf(part))
    }
}
