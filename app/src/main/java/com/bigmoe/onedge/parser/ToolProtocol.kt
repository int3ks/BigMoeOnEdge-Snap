package com.bigmoe.onedge.parser

import org.json.JSONException
import org.json.JSONObject

/** A successfully parsed tool call. [arguments] is a JSON object string ("{}" when absent). */
data class ToolCall(val name: String, val arguments: String)

sealed interface ToolCallParseResult {
    data class Ok(val call: ToolCall) : ToolCallParseResult
    data class Malformed(val reason: String) : ToolCallParseResult
}

/**
 * The text tool protocol (optionally grammar-checked by the engine, see ToolGrammar and docs/tool-calling.md):
 *   model  -> <tool_call>{"name": "...", "arguments": {...}}</tool_call>
 *   app    -> a user turn: <tool_response>...</tool_response>
 * Small models get the JSON slightly wrong all the time, so parsing is deliberately tolerant. Models trained on the
 * Qwen3-Coder format (Qwen4, Qwen3.5/3.6) sometimes write that instead, mostly when the grammar sits out because they
 * reason first: <tool_call><function=name><parameter=key>value</parameter></function></tool_call>. It is read too.
 */
object ToolProtocol {
    const val CALL_OPEN = "<tool_call>"
    const val CALL_CLOSE = "</tool_call>"
    const val RESPONSE_OPEN = "<tool_response>"
    const val RESPONSE_CLOSE = "</tool_response>"

    fun wrapResult(toolName: String, result: String): String =
        "$RESPONSE_OPEN\n[$toolName]\n${result.trim()}\n$RESPONSE_CLOSE"

    fun wrapResults(results: List<Pair<String, String>>): String =
        results.joinToString("\n") { (name, res) -> wrapResult(name, res) }

    /** The corrective user turn sent after an unparseable call. */
    fun malformedFeedback(reason: String): String =
        "$RESPONSE_OPEN\nError: your tool call could not be parsed ($reason). " +
            "Reply with exactly one valid call in the form " +
            "$CALL_OPEN{\"name\": \"tool_name\", \"arguments\": {...}}$CALL_CLOSE, " +
            "or answer the user directly without a tool.\n$RESPONSE_CLOSE"

    /** Text with every complete or unterminated tool_call block removed (for display). */
    fun stripToolCalls(text: String): String {
        if (!text.contains(CALL_OPEN)) return text
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val s = text.indexOf(CALL_OPEN, i)
            if (s < 0) {
                out.append(text, i, text.length)
                break
            }
            out.append(text, i, s)
            val e = text.indexOf(CALL_CLOSE, s + CALL_OPEN.length)
            if (e < 0) break
            i = e + CALL_CLOSE.length
        }
        return out.toString().trim()
    }

    /** Payloads of all tool_call blocks; an unterminated last block is included (flag = terminated). */
    fun extractPayloads(text: String): List<Pair<String, Boolean>> {
        val result = ArrayList<Pair<String, Boolean>>()
        var i = 0
        while (true) {
            val s = text.indexOf(CALL_OPEN, i)
            if (s < 0) break
            val from = s + CALL_OPEN.length
            val e = text.indexOf(CALL_CLOSE, from)
            if (e < 0) {
                result.add(text.substring(from) to false)
                break
            }
            result.add(text.substring(from, e) to true)
            i = e + CALL_CLOSE.length
        }
        return result
    }

    fun parseCall(payload: String): ToolCallParseResult {
        // The XML form only when it comes before any JSON (a parameter value may itself contain braces).
        val fn = payload.indexOf(FUNCTION_OPEN)
        val brace = payload.indexOf('{')
        if (fn >= 0 && (brace < 0 || fn < brace)) return parseXmlCall(payload.substring(fn))
        val candidate = extractJsonObject(payload)
            ?: return ToolCallParseResult.Malformed("no JSON object found")
        val obj = parseLenient(candidate)
            ?: return ToolCallParseResult.Malformed("invalid JSON")
        val name = (obj.optString("name", "").ifBlank { obj.optString("tool", "") }).trim()
        if (name.isEmpty()) return ToolCallParseResult.Malformed("missing \"name\"")
        val rawArgs: Any? = when {
            obj.has("arguments") -> obj.opt("arguments")
            obj.has("parameters") -> obj.opt("parameters")
            obj.has("args") -> obj.opt("args")
            else -> null
        }
        var args: JSONObject = when (rawArgs) {
            // No arguments object: models also write them next to the name ({"name": "run_shell", "command": "ls"}).
            null -> JSONObject().also { top -> obj.keys().forEach { k -> if (k !in CALL_KEYS) top.put(k, obj.get(k)) } }
            JSONObject.NULL -> JSONObject()
            is JSONObject -> rawArgs
            is String -> if (rawArgs.isBlank()) JSONObject()
            else parseLenient(extractJsonObject(rawArgs) ?: rawArgs)
                ?: return ToolCallParseResult.Malformed("\"arguments\" is not a JSON object")
            else -> return ToolCallParseResult.Malformed("\"arguments\" is not a JSON object")
        }
        // Nested one level too deep: {"arguments": {"arguments": {...}}}.
        while (args.length() == 1) {
            val only = args.keys().next()
            val inner = args.opt(only)
            if (only in ARG_KEYS && inner is JSONObject) args = inner else break
        }
        return ToolCallParseResult.Ok(ToolCall(name, args.toString()))
    }

    private val CALL_KEYS = setOf("name", "tool", "type", "id")
    private val ARG_KEYS = setOf("arguments", "parameters", "args", "input")

    private const val FUNCTION_OPEN = "<function="
    private val XML_PARAM = Regex("<parameter=([^>\\s]+)\\s*>(.*?)(?:</parameter>|(?=<parameter=)|(?=</function>)|$)", RegexOption.DOT_MATCHES_ALL)

    /**
     * <function=name> then <parameter=key>value</parameter> per argument (a missing </parameter> ends at the next
     * parameter or </function>). A value is text, with the line breaks around it removed; one that is a JSON object
     * or array is taken as such.
     */
    private fun parseXmlCall(s: String): ToolCallParseResult {
        val nameEnd = s.indexOf('>')
        if (nameEnd < 0) return ToolCallParseResult.Malformed("unterminated <function=")
        val name = s.substring(FUNCTION_OPEN.length, nameEnd).trim().trim('"', '\'')
        if (name.isEmpty()) return ToolCallParseResult.Malformed("missing function name")
        val body = s.substring(nameEnd + 1).substringBefore("</function>")
        val args = JSONObject()
        for (m in XML_PARAM.findAll(body)) {
            val key = m.groupValues[1].trim('"', '\'')
            val raw = m.groupValues[2].removePrefix("\r").removePrefix("\n").removeSuffix("\n").removeSuffix("\r")
            val t = raw.trim()
            val structured: Any? = if (t.startsWith("{") || t.startsWith("[")) {
                runCatching { org.json.JSONTokener(t).nextValue() }.getOrNull()?.takeIf { it is JSONObject || it is org.json.JSONArray }
            } else null
            args.put(key, structured ?: raw)
        }
        return ToolCallParseResult.Ok(ToolCall(name, args.toString()))
    }

    /** First balanced {...} in [s] (string-literal aware); code fences around it are ignored. */
    internal fun extractJsonObject(s: String): String? {
        val start = s.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until s.length) {
            val c = s[i]
            if (inString) {
                when {
                    escape -> escape = false
                    c == '\\' -> escape = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return s.substring(start, i + 1)
                    }
                }
            }
        }
        // Unbalanced (generation cut off): close what is open so the repair pass can try.
        return if (depth > 0) s.substring(start) + "}".repeat(depth) else null
    }

    /**
     * Escapes raw line breaks / tabs / control characters that sit INSIDE string literals. Models write file
     * contents into "content" with real newlines; strict JSON parsers (and org.json on the JVM) reject that.
     */
    internal fun escapeControlCharsInStrings(text: String): String {
        val sb = StringBuilder(text.length + 16)
        var inString = false
        var escape = false
        for (c in text) {
            if (inString) {
                when {
                    escape -> { sb.append(c); escape = false }
                    c == '\\' -> { sb.append(c); escape = true }
                    c == '"' -> { sb.append(c); inString = false }
                    c == '\n' -> sb.append("\\n")
                    c == '\r' -> sb.append("\\r")
                    c == '\t' -> sb.append("\\t")
                    c.code < 0x20 -> sb.append(String.format("\\u%04x", c.code))
                    else -> sb.append(c)
                }
            } else {
                if (c == '"') inString = true
                sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun parseLenient(text: String): JSONObject? {
        try {
            return JSONObject(text)
        } catch (_: JSONException) {
        }
        val smart = text
            .replace('\u201C', '"').replace('\u201D', '"')
            .replace('\u2018', '\'').replace('\u2019', '\'')
        val candidates = ArrayList<String>()
        candidates.add(escapeControlCharsInStrings(text))
        val noTrailingCommas = smart.replace(Regex(",\\s*([}\\]])"), "$1")
        candidates.add(noTrailingCommas)
        candidates.add(escapeControlCharsInStrings(noTrailingCommas))
        if (!noTrailingCommas.contains('"')) { // Python-style single quotes
            candidates.add(noTrailingCommas.replace('\'', '"'))
        }
        for (c in candidates) {
            try {
                return JSONObject(c)
            } catch (_: JSONException) {
            }
        }
        return null
    }
}
