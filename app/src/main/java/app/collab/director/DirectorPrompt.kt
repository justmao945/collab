package app.collab.director

import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.DEFAULT_MAX_PARALLEL_TASKS
import app.collab.model.ToolSpec

/** Builds the wire-time Director system prompt from fixed behavior plus current tool registry. */
object DirectorPrompt {
    fun systemPrompt(
        tools: List<ToolSpec>,
        memorySection: String? = null,
        maxParallelTasks: Int = DEFAULT_MAX_PARALLEL_TASKS,
    ): String = buildString {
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
        append("\n\n<delegation_limits>\n")
        append("Max parallel child tasks: ")
        append(maxParallelTasks)
        append(". Never have more than ")
        append(maxParallelTasks)
        append(" active (queued or running) child tasks you started at the same time. If task start ")
        append("returns max_parallel_reached or the Node returns worker_limit_reached, call task ")
        append("action=wait for running workers to finish, then launch remaining todo items.")
        append("\n</delegation_limits>")
        val memory = memorySection?.trim().orEmpty()
        if (memory.isNotEmpty()) {
            append("\n\n")
            append(memory)
        }
    }
}
