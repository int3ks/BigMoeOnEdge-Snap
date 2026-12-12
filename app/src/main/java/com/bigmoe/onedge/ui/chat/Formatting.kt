package com.bigmoe.onedge.ui.chat

import com.bigmoe.onedge.core.t
import com.bigmoe.onedge.core.GenerationPhase

/**
 * "12.3 t/s • prefill 850 ms • cache 74%" from the engine's own RunSummary numbers; null when the
 * message carries no telemetry (user/tool messages, stopped turns).
 */
fun formatStats(
    tokensPerSecond: Double?,
    prefillMs: Long?,
    generatedTokens: Int?,
    cacheHitPct: Double?,
    elapsedMs: Long? = null,
    contextUsed: Int? = null,
    contextTotal: Int? = null,
    prefillTokens: Int? = null,
    thinkingMs: Long? = null
): String? {
    val parts = ArrayList<String>()
    if (tokensPerSecond != null && tokensPerSecond > 0.0) parts.add(String.format(java.util.Locale.US, "%.1f t/s", tokensPerSecond))
    if (prefillMs != null && prefillMs > 0) {
        val speed = prefillSpeed(prefillTokens, prefillMs)
        // With the prompt size known: "prefill 42 tok/s (412 tok, 9.8 s)"; older messages keep "prefill 850 ms".
        parts.add(if (speed != null) String.format(java.util.Locale.US, "prefill %.0f tok/s (%d tok, %s)", speed, prefillTokens, formatDuration(prefillMs)) else "prefill $prefillMs ms")
    }
    if (thinkingMs != null && thinkingMs > 0) parts.add("thought ${formatDuration(thinkingMs)}")
    if (generatedTokens != null && generatedTokens > 0) parts.add("$generatedTokens tok")
    if (cacheHitPct != null && cacheHitPct >= 0.0) parts.add(String.format(java.util.Locale.US, "cache %.0f%%", cacheHitPct))
    if (elapsedMs != null && elapsedMs >= 0L) parts.add(formatElapsed(elapsedMs))
    if (contextUsed != null && contextTotal != null && contextTotal > 0) {
        parts.add("${contextUsed.formatWithCommas()} / ${contextTotal.formatWithCommas()} ctx")
    }
    return if (parts.isEmpty()) null else parts.joinToString(" • ")
}

private fun formatElapsed(elapsedMs: Long): String {
    val totalSeconds = elapsedMs / 1000L
    return when {
        totalSeconds >= 3600 -> "${totalSeconds / 3600}h %02dm %02ds".format((totalSeconds / 60) % 60, totalSeconds % 60)
        totalSeconds >= 60 -> "${totalSeconds / 60}m %02ds".format(totalSeconds % 60)
        else -> "%.1f s".format(java.util.Locale.US, elapsedMs / 1000.0)
    }
}

private fun Int.formatWithCommas(): String = java.text.NumberFormat.getIntegerInstance().format(this)

/** "850 ms", "3.2 s", "1m 05s", "1h 02m 03s". */
fun formatDuration(ms: Long): String {
    if (ms < 1000L) return "$ms ms"
    val totalSeconds = ms / 1000L
    return when {
        totalSeconds >= 3600 -> "${totalSeconds / 3600}h %02dm %02ds".format((totalSeconds / 60) % 60, totalSeconds % 60)
        totalSeconds >= 60 -> "${totalSeconds / 60}m %02ds".format(totalSeconds % 60)
        else -> String.format(java.util.Locale.US, "%.1f s", ms / 1000.0)
    }
}

/** Prompt tokens read per second, or null when either number is missing. */
fun prefillSpeed(tokens: Int?, ms: Long?): Double? {
    if (tokens == null || ms == null || tokens <= 0 || ms <= 0L) return null
    return tokens / (ms / 1000.0)
}

/**
 * The line shown under the answer while it is being written, e.g.
 * "Thinking 8.1 s • Prefill 42 tok/s (412 tok, 9.8 s) • Generation 6.7 tok/s". [nowMs] is passed in so the caller
 * can tick it and tests can fix it.
 */
fun formatLiveStatus(timing: LiveTiming, nowMs: Long): String {
    val parts = ArrayList<String>()
    val inPhase = if (timing.phaseStartedAt > 0L) maxOf(0L, nowMs - timing.phaseStartedAt) else 0L
    when (timing.phase) {
        GenerationPhase.PROMPT -> parts.add(t("Reading prompt {0}", formatDuration(inPhase)))
        GenerationPhase.THINKING -> parts.add(t("Thinking {0}", formatDuration(inPhase)))
        GenerationPhase.ANSWERING -> parts.add(t("Answering"))
        GenerationPhase.COMPACTING -> parts.add(t("Summarizing earlier messages {0}", formatDuration(inPhase)))
        GenerationPhase.TOOL -> parts.add(t("Using {0} {1}", timing.toolNames.take(3).joinToString(", ").ifBlank { t("a tool") }, formatDuration(inPhase)))
    }
    if (timing.phase != GenerationPhase.THINKING && timing.thinkingMs != null && timing.thinkingMs > 0L) parts.add(t("Thought for {0}", formatDuration(timing.thinkingMs)))
    if (timing.phase != GenerationPhase.TOOL && timing.toolMs != null) parts.add(t("Tools took {0}", formatDuration(timing.toolMs)))
    prefillSpeed(timing.prefillTokens, timing.prefillMs)?.let {
        parts.add(t("Prefill {0} tok/s ({1} tok, {2})", String.format(java.util.Locale.US, "%.0f", it), timing.prefillTokens, formatDuration(timing.prefillMs)))
    }
    if (timing.decodeTokensPerSecond > 0.0) parts.add(t("Generation {0} tok/s", String.format(java.util.Locale.US, "%.1f", timing.decodeTokensPerSecond)))
    return parts.joinToString(" • ")
}
