package com.bigmoe.onedge.ui.models

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * The user's Hugging Face access token, for gated or private repos (the user accepted a repo's terms on the
 * website; without the token the app asks anonymously and gets 401/403). Kept in its own SharedPreferences, not in
 * the settings DataStore, so it is never part of the settings export, and never in the repository. The chat sync
 * carries it in the user's own OneDrive (settings/hf_token.json, like the server models' API keys); an empty token
 * there or here never replaces a set one (ChatSync.syncHfToken).
 *
 * Every request to Hugging Face goes through [open]: redirects are followed by hand and the token is sent to
 * huggingface.co only, never to the CDN a download redirects to (its signed URL needs no token, and a stray
 * Authorization header can make such a URL fail).
 */
object HfAuth {
    private const val PREFS = "hf_auth"
    private const val KEY = "token"
    private const val KEY_AT = "updatedAt"
    private const val MAX_REDIRECTS = 8

    @Volatile var token: String = ""
        private set
    /** Time of the last change by the user (0 = never set here); the sync keeps the newer of two set tokens. */
    @Volatile var updatedAt: Long = 0L
        private set
    @Volatile private var loaded = false

    /** Bumped on every change by the user, so the chat sync runs soon after. */
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)

    fun load(context: Context) {
        if (loaded) return
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        token = p.getString(KEY, "") ?: ""
        updatedAt = p.getLong(KEY_AT, 0L)
        loaded = true
    }

    /** The user's change (Save / Remove). */
    fun save(context: Context, value: String) {
        store(context, value.trim(), System.currentTimeMillis())
        changes.value = updatedAt
    }

    /** A token taken over from the sync, keeping its time. */
    fun takeSynced(context: Context, value: String, at: Long) = store(context, value.trim(), at)

    private fun store(context: Context, value: String, at: Long) {
        token = value
        updatedAt = at
        loaded = true
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, token).putLong(KEY_AT, at).apply()
    }

    private fun isHf(url: URL) = url.host.equals("huggingface.co", true) || url.host.endsWith(".huggingface.co", true)

    /**
     * Opens [url] (after [setup] set timeouts and headers on each hop) and returns the connection of the last
     * hop, its response code already read. The caller disconnects it.
     */
    fun open(url: String, setup: (HttpURLConnection) -> Unit): HttpURLConnection {
        var u = URL(url)
        repeat(MAX_REDIRECTS) {
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            setup(c)
            if (token.isNotBlank() && isHf(u)) c.setRequestProperty("Authorization", "Bearer $token")
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) error("HTTP $code without a target")
                u = URL(u, loc)
                return@repeat
            }
            return c
        }
        error("too many redirects")
    }

    /** A readable error for a refused request: gated/private repos need the accepted terms and a token. */
    fun refused(code: Int): String = when (code) {
        401, 403 -> if (token.isBlank())
            "HTTP $code: this repo is gated or private. Accept its terms on huggingface.co and enter your Hugging Face token (Hugging Face search → Token)."
        else
            "HTTP $code: access refused. Accept the repo's terms on huggingface.co with the account of your token, and check that the token can read."
        else -> "HTTP $code"
    }
}
