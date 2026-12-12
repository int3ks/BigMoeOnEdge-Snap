package com.bigmoe.onedge.parser

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolProtocolArgsTest {
    private fun args(payload: String): JSONObject =
        JSONObject(((ToolProtocol.parseCall(payload)) as ToolCallParseResult.Ok).call.arguments)

    @Test
    fun topLevelArgumentsAreTaken() {
        assertEquals("ls -la", args("""{"name": "run_shell", "command": "ls -la"}""").getString("command"))
    }

    @Test
    fun doubleNestedArgumentsAreUnwrapped() {
        assertEquals("echo hi", args("""{"name": "run_shell", "arguments": {"arguments": {"command": "echo hi"}}}""").getString("command"))
    }

    @Test
    fun singleRealArgumentIsKept() {
        assertEquals("x", args("""{"name": "web_search", "arguments": {"query": "x"}}""").getString("query"))
    }
}
