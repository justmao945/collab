package app.collab.schedule

import app.collab.data.SettingsStore
import app.collab.director.DirectorTools
import app.collab.director.ModelMessageCodec
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.net.DirectorGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ScheduledTaskResult(
    val success: Boolean,
    val report: String,
    val toolCalls: Int = 0,
)

/**
 * Standalone scheduled-task agent. Builtin schedules delegate to [MemoryConsolidationAgent];
 * general schedules run a bounded tool-calling loop restricted to the read-only whitelist and
 * never touch Director's chat timeline, context store or engine queue.
 */
class ScheduledTaskAgent(
    private val settings: SettingsStore,
    private val gateway: DirectorGateway,
    private val directorTools: DirectorTools,
    private val consolidationAgent: MemoryConsolidationAgent,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxRounds: Int = 16,
    private val modelTimeoutMs: Long = 120_000L,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun run(entry: ScheduleEntry): ScheduledTaskResult {
        if (entry.builtin) {
            val result = consolidationAgent.consolidate()
            return ScheduledTaskResult(result.success, result.report, result.toolCalls)
        }
        val target = MaintenanceModelResolver.fromSettings(settings).resolve()
            ?: return ScheduledTaskResult(false, NO_KEY_REPORT)
        return runGeneral(entry, target)
    }

    private suspend fun runGeneral(
        entry: ScheduleEntry,
        target: MaintenanceModelTarget,
    ): ScheduledTaskResult {
        val specs = scheduledAgentGeneralToolSpecs()
        val convo = ArrayList<ModelMessage>()
        convo += ModelMessage(
            localId = "scheduled:${entry.id}:init",
            role = "user",
            content = scheduleInstruction(entry),
            createdAt = clock(),
        )
        val rounds = maxRounds.coerceAtLeast(1)
        var toolCallsExecuted = 0
        var lastText: String? = null
        for (round in 0 until rounds) {
            val wire = ModelMessageCodec.toWireMessages(
                systemPrompt = SCHEDULED_AGENT_SYSTEM_PROMPT,
                digest = null,
                messages = convo,
                provider = target.provider,
            )
            val completion = try {
                withTimeout(modelTimeoutMs) {
                    gateway.streamChat(
                        providerId = target.provider.id,
                        modelId = target.model.modelId,
                        apiKey = target.apiKey,
                        sessionId = "scheduled-task:${entry.id}",
                        messages = wire,
                        tools = specs,
                        reasoningEffort = target.effort,
                        onDelta = {},
                    )
                }
            } catch (e: TimeoutCancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                return ScheduledTaskResult(
                    success = false,
                    report = capReport("定时任务超时：模型调用未在限定时间内返回。"),
                    toolCalls = toolCallsExecuted,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return ScheduledTaskResult(
                    success = false,
                    report = capReport(
                        "定时任务失败：${redactAgentError("模型调用失败", e, target.apiKey)}",
                    ),
                    toolCalls = toolCallsExecuted,
                )
            }
            val assistantLocalId = "scheduled:${entry.id}:assistant:$round"
            convo += ModelMessage(
                localId = assistantLocalId,
                role = "assistant",
                content = completion.content?.takeIf { it.isNotBlank() },
                reasoningContent = completion.reasoning?.takeIf { it.isNotBlank() },
                toolCalls = completion.toolCalls,
                createdAt = clock(),
            )
            completion.content?.takeIf { it.isNotBlank() }?.let { lastText = it }
            if (completion.toolCalls.isEmpty()) {
                val report = completion.content?.trim().orEmpty().ifBlank { DEFAULT_REPORT }
                return ScheduledTaskResult(
                    success = true,
                    report = capReport(report),
                    toolCalls = toolCallsExecuted,
                )
            }
            for (call in completion.toolCalls) {
                val resultJson = executeAllowedTool(call, assistantLocalId)
                toolCallsExecuted++
                convo += ModelMessageCodec.toolResultMessage(
                    localId = "scheduled:${entry.id}:tool:$round:${call.id}",
                    call = call,
                    resultJson = capAgentToolResult(resultJson),
                    createdAt = clock(),
                )
            }
        }
        val report = buildString {
            append("达到最大轮次上限（$rounds 轮），任务未完成。")
            val text = lastText?.trim().orEmpty()
            if (text.isNotEmpty()) {
                append(' ')
                append(text)
            }
        }
        return ScheduledTaskResult(
            success = false,
            report = capReport(report),
            toolCalls = toolCallsExecuted,
        )
    }

    private fun scheduleInstruction(entry: ScheduleEntry): String = buildString {
        appendLine("定时任务：${entry.name}")
        val projectId = entry.projectId?.trim()?.takeIf { it.isNotEmpty() }
        if (projectId != null) appendLine("目标项目 ID: $projectId")
        appendLine("任务指令：")
        append(entry.prompt.trim())
    }

    private suspend fun executeAllowedTool(call: ModelToolCall, assistantLocalId: String): String {
        if (!isAllowedToolCall(call)) return TOOL_NOT_ALLOWED_JSON
        return try {
            capAgentToolResult(directorTools.execute(call, assistantLocalId, trackProjectScope = false))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            buildJsonObject {
                put(
                    "error",
                    buildJsonObject {
                        put("code", "tool_failed")
                        put("message", (e.message ?: "Tool failed.").take(600))
                    },
                )
            }.toString()
        }
    }

    private fun isAllowedToolCall(call: ModelToolCall): Boolean {
        val allowedActions = ALLOWED_ACTIONS[call.name] ?: return false
        val args = parseArguments(call.arguments) ?: return false
        val action = args.stringArg("action")?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return action in allowedActions
    }

    private fun parseArguments(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        return runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    }

    private fun JsonObject.stringArg(name: String): String? {
        val element = this[name] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    private fun capReport(text: String): String {
        val limit = minOf(MAX_REPORT_TARGET_CHARS, ScheduleEntry.MAX_REPORT_CHARS)
        return truncateSafely(text.trim(), limit).trim()
    }

    companion object {
        private const val NO_KEY_REPORT = "未配置模型 API 密钥，无法运行定时任务"
        private const val DEFAULT_REPORT = "定时任务已完成，模型未返回文本报告。"
        private const val MAX_REPORT_TARGET_CHARS = 600
        private const val TOOL_NOT_ALLOWED_JSON =
            """{"error":{"code":"tool_not_allowed","message":"Only read-only scheduled-task tools are allowed."}}"""

        private val ALLOWED_ACTIONS: Map<String, Set<String>> = mapOf(
            "project" to setOf("list", "read", "search", "grep", "glob", "git"),
            "agent" to setOf("list"),
            "memory" to setOf("read", "search"),
            "web" to setOf("search", "fetch"),
        )
    }
}
