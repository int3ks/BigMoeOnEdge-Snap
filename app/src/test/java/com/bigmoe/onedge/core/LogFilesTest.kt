package com.bigmoe.onedge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogFilesTest {
    private val noise = "22:51:14.942 llama_graph_n_input_tensors: input tensor 'leaf_1' [i32] is used by node 'node_0' (GET_ROWS)"

    @Test
    fun theStartOfALongLogSurvivesTheExport() {
        val lines = sequenceOf("=== last Java crash: boom") + List(500) { noise } + List(1000) { "line $it" }
        val text = LogFiles.excerpt(lines, 100, 100).lines()
        assertEquals("=== last Java crash: boom", text.first())
        assertEquals("line 999", text.last())
        assertTrue(text.any { it.startsWith("[... ") && it.endsWith("lines left out ...]") })
        assertTrue(text.none { LogFiles.isNoise(it) })
    }

    @Test
    fun aShortLogStaysWhole() {
        assertEquals("a\nb\nc", LogFiles.excerpt(sequenceOf("a", noise, "b", "c"), 4, 100).trimEnd())
    }

    @Test
    fun aTraceKeepsEveryCauseAndItsFirstFrames() {
        val trace = "2026-12-25 20:04:15, thread \"main\"\njava.lang.IllegalStateException: outer\n" +
            List(30) { "\tat a.B.c$it(B.kt:$it)" }.joinToString("\n") + "\nCaused by: java.lang.NullPointerException\n\tat x.Y.z(Y.kt:1)\n\t... 20 more"
        val short = LogFiles.shortTrace(trace).split(" | ")
        assertEquals(14, short.size)
        assertEquals("Caused by: java.lang.NullPointerException", short[12])
        assertEquals("at x.Y.z(Y.kt:1)", short[13])
    }
}
