package com.bigmoe.onedge.tools

import org.json.JSONObject

/**
 * Tools on request: the system prompt carries only the tool groups switched on for the chat, plus this one tool that
 * names the other groups. When a task needs one of them the model asks; the user allows it (or Settings → Agent →
 * Approval allows everything), and the group's descriptions come back as this tool's result, at the end of the
 * context. So the system prompt (the engine's cached prefix) never changes, and a chat without tools stays small.
 * A grant holds until the answer it was asked for is finished (the user said so: "until the PDF is done"); its tools
 * then run without the per-call question. A later task asks again.
 */
object ToolGroups {
    /** Group name -> (what it is for, its tools). The order is the one shown to the model. */
    val GROUPS: Map<String, Pair<String, Set<String>>> = linkedMapOf(
        "files" to ("read, write and edit files in the user's workspace" to FILE_TOOL_NAMES),
        "termux" to ("a Linux shell on this device: Python, making PDF/Word/Excel files, converting files" to TERMUX_TOOL_NAMES),
        "web" to ("search the web and read web pages" to (WEB_PAGE_TOOL_NAMES + "web_search")),
        "code" to ("run JavaScript, search and analyze code" to CODE_TOOL_NAMES),
        "utilities" to ("calculator, date and time, unit conversion, device info" to UTILITY_TOOL_NAMES),
        "help" to ("this app's own documentation" to HELP_TOOL_NAMES),
        "wiki" to ("the user's offline wiki and notes" to WIKI_TOOL_NAMES)
    )

    const val GRANTED_PREFIX = "Granted: "
    private val GRANTED = Regex("""\[request_tools]\s*Granted: ([a-z]+)""")

    /** The groups granted earlier in this chat, from request_tools results in its history. */
    fun grantedIn(toolResults: List<String>): Set<String> =
        toolResults.flatMap { r -> GRANTED.findAll(r).map { it.groupValues[1] }.toList() }.filter { it in GROUPS }.toSet()
}

class RequestToolsTool(private val manager: ToolManager) : Tool {
    override val name = "request_tools"
    override val category = ToolCategory.UTILITIES
    override val description =
        "Get a group of tools you do not have yet, only when the task needs it (the user is asked). Groups: " +
            ToolGroups.GROUPS.entries.joinToString("; ") { (k, v) -> "$k (${v.first})" } +
            ". Their descriptions come back as the result; then call them as usual."
    override val parametersSchema: JSONObject = toolSchema(
        listOf(Triple("group", "string", "one group name, e.g. \"termux\"")),
        listOf("group")
    )

    override fun describe(arguments: JSONObject) = "Asking for tools: ${arguments.optString("group")}"

    override fun confirmation(arguments: JSONObject): ConfirmationRequest? {
        val group = arguments.optString("group").trim().lowercase()
        val what = ToolGroups.GROUPS[group]?.first ?: return null
        return ConfirmationRequest(
            title = "May the AI use $group for this?",
            message = "For this task it wants the \"$group\" tools ($what). Allowed, they run without asking again " +
                "until this answer is finished.\n\n" +
                "To allow such requests without asking: Settings → Agent → Approval → \"Allow everything without asking\".",
            confirmLabel = "Allow"
        )
    }

    override suspend fun execute(arguments: JSONObject): String {
        val group = arguments.optString("group").trim().lowercase()
        val names = ToolGroups.GROUPS[group]?.second?.intersect(manager.toolNames())
        if (names.isNullOrEmpty()) throw ToolInputException(
            "unknown group \"$group\"; groups: ${ToolGroups.GROUPS.keys.joinToString(", ")}"
        )
        return ToolGroups.GRANTED_PREFIX + group + " (until this answer is finished).\n" + manager.getToolsDescriptionPrompt(names, withRules = false)
    }
}
