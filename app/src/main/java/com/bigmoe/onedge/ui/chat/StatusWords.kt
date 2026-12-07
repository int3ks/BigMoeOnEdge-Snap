package com.bigmoe.onedge.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.bigmoe.onedge.core.t
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * Changing words for the live status while the model works, so a long wait does not read as a frozen "Reading…".
 * Each list is one phase; [rememberStatusWord] picks a random entry and switches to another one every few seconds.
 * Every entry goes through [t] (English is the key, the language files translate it).
 */
object StatusWords {
    /** What the agent sets after a tool round; the UI shows a word from [RESULT] instead. */
    const val READING_RESULT = "Reading the result…"

    /** Before the first token: the prompt is being read (prefill). */
    val READING: List<() -> String> = listOf(
        { t("Reading…") }, { t("Reading carefully…") }, { t("Taking it all in…") }, { t("Sorting my thoughts…") },
        { t("Getting the picture…") }, { t("Studying the question…") }, { t("Leafing through…") },
        { t("Warming up…") }, { t("Digesting…") }, { t("Gathering my wits…") }
    )

    /** After a tool round: its result is being read. */
    val RESULT: List<() -> String> = listOf(
        { t("Reading the result…") }, { t("Checking the result…") }, { t("Looking at what came back…") },
        { t("Taking a closer look…") }, { t("Weighing the result…") }, { t("Going through it…") }
    )

    /** The reasoning span is streaming. */
    val THINKING: List<() -> String> = listOf(
        { t("Thinking…") }, { t("Pondering…") }, { t("Musing…") }, { t("Mulling it over…") }, { t("Brooding…") },
        { t("Working on it…") }, { t("Tinkering…") }, { t("Connecting the dots…") }, { t("Weighing it up…") },
        { t("Racking my brain…") }, { t("Hatching a plan…") }, { t("One moment…") }
    )
}

/** A word from [words], a random one first, then another one every 5 to 8 seconds (never the same twice in a row). */
@Composable
fun rememberStatusWord(words: List<() -> String>): String {
    var index by remember(words) { mutableIntStateOf(Random.nextInt(words.size)) }
    LaunchedEffect(words) {
        while (true) {
            delay(Random.nextLong(5_000, 8_000))
            val next = Random.nextInt(words.size - 1)
            index = if (next >= index) next + 1 else next
        }
    }
    return words[index]()
}
