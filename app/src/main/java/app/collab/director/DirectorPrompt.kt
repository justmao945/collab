package app.collab.director

import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.ToolSpec

/** Builds the wire-time Director system prompt from fixed behavior plus current tool registry. */
object DirectorPrompt {
    fun systemPrompt(tools: List<ToolSpec>, memorySection: String? = null): String = buildString {
        append(DEFAULT_AGENT_PROMPT)
        append("\n\n<available_tools total=\"")
        append(tools.size)
        append("\">\n")
        for (tool in tools) {
            append("- ")
            append(tool.name)
            append(": ")
            append(tool.description.replace('\n', ' '))
            append('\n')
        }
        append("</available_tools>")
        val memory = memorySection?.trim().orEmpty()
        if (memory.isNotEmpty()) {
            append("\n\n")
            append(memory)
        }
    }
}
