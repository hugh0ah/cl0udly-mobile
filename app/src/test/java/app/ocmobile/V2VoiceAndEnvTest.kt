package app.ocmobile

import app.ocmobile.data.FreeVoiceApi
import app.ocmobile.data.shouldEndWorking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Free voice providers and the local/offline assistant guarantees. */
class V2VoiceAndEnvTest {
    @Test fun freeProvidersAreConfigurableWithoutPaidKeys() {
        assertTrue(FreeVoiceApi.providers.any { it.id == "gemini" })
        assertTrue(FreeVoiceApi.providers.any { it.id == "groq" })
        assertTrue(FreeVoiceApi.providers.any { it.id == "openrouter" })
        assertTrue(FreeVoiceApi.providers.all { it.endpoint.isBlank() || it.endpoint.startsWith("https://") })
    }

    @Test fun endpointFallsBackToCustomOpenAiCompatibleUrl() {
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", FreeVoiceApi.endpoint("gemini"))
        assertEquals("https://mi-servidor/v1/chat/completions", FreeVoiceApi.endpoint("custom", "https://mi-servidor/v1/chat/completions/"))
        assertEquals("", FreeVoiceApi.endpoint("custom", ""))
    }

    @Test fun nativeVoiceNeedsNoKey() {
        assertEquals("Nativo de Android (gratis)", FreeVoiceApi.label(""))
        assertEquals("Google Gemini (gratis)", FreeVoiceApi.label("gemini"))
        assertTrue("no paid OpenAI provider is required", FreeVoiceApi.providers.none { it.id == "openai" })
    }

    @Test fun voiceReplyEndsTheTurn() {
        assertTrue(shouldEndWorking(true, true, false))
        assertTrue(shouldEndWorking(true, false, true))
        assertTrue("abort ends voice too", shouldEndWorking(false, false, true))
    }
}
