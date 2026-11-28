package app.ocmobile.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** Free-tier APIs selectable in Settings → Voz y APIs gratuitas. No paid OpenAI key is required. */
object FreeVoiceApi {
    data class Provider(val id: String, val label: String, val endpoint: String, val model: String)

    val providers = listOf(
        Provider("gemini", "Google Gemini (gratis)", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-2.0-flash"),
        Provider("groq", "Groq (gratis)", "https://api.groq.com/openai/v1/chat/completions", "llama-3.3-70b-versatile"),
        Provider("openrouter", "OpenRouter (modelos :free)", "https://openrouter.ai/api/v1/chat/completions", "deepseek/deepseek-r1:free"),
        Provider("custom", "Endpoint OpenAI-compatible", "", ""),
    )

    /** Pure: the endpoint used for a provider, or the user's custom URL. */
    fun endpoint(providerId: String, custom: String = ""): String =
        providers.firstOrNull { it.id == providerId }?.endpoint?.takeIf { it.isNotBlank() }
            ?: custom.trim().trimEnd('/')

    fun label(providerId: String): String = providers.firstOrNull { it.id == providerId }?.label ?: "Nativo de Android (gratis)"

    /** Quick validation of a free key: a 200/401/403 answer is enough, no text is generated. */
    suspend fun check(providerId: String, key: String, custom: String = ""): String = withContext(Dispatchers.IO) {
        val url = endpoint(providerId, custom)
        if (url.isBlank()) return@withContext "Introduce un endpoint"
        if (key.isBlank()) return@withContext "Introduce una clave API"
        runCatching {
            val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
            val req = Request.Builder().url(url).header("Authorization", "Bearer $key").header("Content-Type", "application/json")
                .post("""{"model":"${providers.firstOrNull { it.id == providerId }?.model ?: "test"}","messages":[{"role":"user","content":"ping"}],"max_tokens":1}""".toRequestBody("application/json".toMediaType())).build()
            client.newCall(req).execute().use { r ->
                when (r.code) {
                    200, 400, 404 -> "Conexión OK"
                    401, 403 -> "Clave no válida"
                    else -> "HTTP ${r.code}"
                }
            }
        }.getOrElse { it.message ?: "No se pudo conectar" }
    }
}
