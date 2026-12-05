package com.bigmoe.onedge.ui.models

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * The user's Hugging Face access token, for gated or private repos (the user accepted a repo's terms on the
 * website; without the token the app asks anonymously and gets 401/403). Kept in its own SharedPreferences, not in
 * the settings DataStore, so it is never part of the settings export or any sync, and never in the repository.
 *
 * Every request to Hugging Face goes through [open]: redirects are followed by hand and the token is sent to
 * huggingface.co only, never to the CDN a download redirects to (its signed URL needs no token, and a stray
 * Authorization header can make such a URL fail).
 */
object HfAuth {
    private const val PREFS = "hf_auth"
    private const val KEY = "token"
    private const val MAX_REDIRECTS = 8

    @Volatile var token: String = ""
        private set
    @Volatile private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        token = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        loaded = true
    }

    fun save(context: Context, value: String) {
        token = value.trim()
        loaded = true
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, token).apply()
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
