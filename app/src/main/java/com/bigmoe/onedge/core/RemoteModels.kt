package com.bigmoe.onedge.core

import com.bigmoe.onedge.tools.BigBrotherClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** The models a server offers (GET /models), so nobody has to type a model name. Never wakes a machine. */
object RemoteModels {

    class Failure(message: String) : Exception(message)

    /** Model names for the chat, sorted; throws [Failure] with a readable reason. */
    suspend fun list(server: RemoteServer): List<String> = withContext(Dispatchers.IO) {
        val conn = try {
            URL(server.endpoint("models")).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw Failure(t("invalid address"))
        }
        try {
            conn.connectTimeout = 5_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/json")
            if (server.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${server.apiKey.trim()}")
            val code = conn.responseCode
            if (code !in 200..299) {
                val text = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                throw Failure(BigBrotherClient.httpError(code, text))
            }
            parse(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }, server.isGoogle)
                .ifEmpty { throw Failure(t("the server names no models")) }
        } catch (e: java.io.IOException) {
            throw Failure(t("not reachable ({0})", e.message ?: e.javaClass.simpleName))
        } finally {
            conn.disconnect()
        }
    }

    /** Google may list its models as "models/<name>"; the plain name is what its documentation uses for requests. */
    internal fun parse(json: String, google: Boolean): List<String> {
        val data = runCatching { JSONObject(json).optJSONArray("data") }.getOrNull() ?: return emptyList()
        val all = (0 until data.length()).mapNotNull { data.optJSONObject(it)?.optString("id")?.trim()?.ifEmpty { null } }
            .map { if (google) it.removePrefix("models/") else it }.distinct().sorted()
        // Only a convenience: when nothing is left, the names say nothing about their use, so show all of them.
        return all.filterNot { NOT_FOR_CHAT.containsMatchIn(it) }.ifEmpty { all }
    }

    private val NOT_FOR_CHAT = Regex(
        "(^|[-_/.])(embedding|embed|imagen|veo|lyria|tts|aqa|whisper|moderation|dall-e|sora|live|image|audio|realtime|transcribe|robotics)([-_/.:]|\\d|$)",
        RegexOption.IGNORE_CASE
    )
}
