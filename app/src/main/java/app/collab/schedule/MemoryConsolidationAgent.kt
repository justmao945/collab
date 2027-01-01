package app.collab.schedule

import app.collab.data.MemoryStore
import app.collab.data.SettingsStore
import app.collab.director.ModelMessageCodec
import app.collab.model.ModelMessage
import app.collab.net.DirectorGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Outcome of one memory-consolidation agent run, counted from actually executed tool calls. */
data class ConsolidationResult(
    val success: Boolean,
    val report: String,
    val merges: Int = 0,
    val removedKeys: Int = 0,
    val written: Int = 0,
    val forgotten: Int = 0,
    val toolCalls: Int = 0,
    val modelLabel: String = "",
)

private class ConsolidationStats {
    var merges = 0
    var removedKeys = 0
    var written = 0
    var forgotten = 0
    var toolCalls = 0
    var inspections = 0

    val mutated: Boolean get() = merges > 0 || written > 0 || forgotten > 0
}

private sealed interface ConsolidationLoopOutcome {
    data class Finished(val finalText: String?) : ConsolidationLoopOutcome
    data class Failed(val reason: String) : ConsolidationLoopOutcome
    data class RoundLimit(val lastText: String?) : ConsolidationLoopOutcome
}

/**
 * Standalone memory-consolidation agent. It exposes one scoped `memory` tool and applies every
 * merge/write/forget atomically through [MemoryStore]; counts and reports come from executed
 * tool results, never from model claims.
 */
class MemoryConsolidationAgent(
    private val settings: SettingsStore,
    private val memory: MemoryStore,
    private val gateway: DirectorGateway,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxRounds: Int = 24,
    private val modelTimeoutMs: Long = 120_000L,
    private val totalTimeoutMs: Long = 300_000L,
    /** Shared serialization gate for scheduled consolidation, manual consolidation and extraction. */
    internal val gate: Mutex = Mutex(),
) {
    private val executor = MemoryConsolidationToolExecutor(memory)

    suspend fun consolidate(): ConsolidationResult = gate.withLock { consolidateLocked() }

    private suspend fun consolidateLocked(): ConsolidationResult {
        val hasEntries = memory.scopeCounts().values.any { it > 0 }
        if (!hasEntries) {
            return ConsolidationResult(success = true, report = EMPTY_REPORT)
        }
        val target = MaintenanceModelResolver.fromSettings(settings).resolve()
            ?: return ConsolidationResult(success = false, report = NO_KEY_REPORT)
        val stats = ConsolidationStats()
        val outcome = withTimeoutOrNull(totalTimeoutMs) { runLoop(target, stats) }
        if (outcome == null) {
            return resultFrom(
                stats = stats,
                target = target,
                success = false,
                reportPrefix = "整理超时中断（已完成的变更已保留）",
                finalText = null,
            )
        }
        return when (outcome) {
            is ConsolidationLoopOutcome.Finished -> {
                val success = stats.toolCalls > 0 && (stats.mutated || stats.inspections > 0)
                val prefix = when {
                    stats.toolCalls == 0 -> "模型未调用任何记忆整理工具，未做任何变更"
                    !success -> "记忆整理未完成（工具调用均失败）"
                    else -> null
                }
                resultFrom(
                    stats = stats,
                    target = target,
                    success = success,
                    reportPrefix = prefix,
                    finalText = if (stats.toolCalls == 0) null else outcome.finalText,
                )
            }

            is ConsolidationLoopOutcome.Failed -> resultFrom(
                stats = stats,
                target = target,
                success = false,
                reportPrefix = "记忆整理失败：${outcome.reason}",
                finalText = null,
            )

            is ConsolidationLoopOutcome.RoundLimit -> resultFrom(
                stats = stats,
                target = target,
                success = false,
                reportPrefix = "达到最大轮次上限（${maxRounds.coerceAtLeast(1)} 轮），整理未完成",
                finalText = outcome.lastText,
            )
        }
    }

    private suspend fun runLoop(
        target: MaintenanceModelTarget,
        stats: ConsolidationStats,
    ): ConsolidationLoopOutcome {
        val specs = memoryConsolidationToolSpecs()
        val convo = ArrayList<ModelMessage>()
        convo += ModelMessage(
            localId = "consolidate:init",
            role = "user",
            content = CONSOLIDATION_INSTRUCTION,
            createdAt = clock(),
        )
        val rounds = maxRounds.coerceAtLeast(1)
        var round = 0
        while (round < rounds) {
            val wire = ModelMessageCodec.toWireMessages(
                systemPrompt = MEMORY_CONSOLIDATION_SYSTEM_PROMPT,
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
                        sessionId = SESSION_ID,
                        messages = wire,
                        tools = specs,
                        reasoningEffort = target.effort,
                        onDelta = {},
                    )
                }
            } catch (e: TimeoutCancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                return ConsolidationLoopOutcome.Failed("模型调用超时")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return ConsolidationLoopOutcome.Failed(
                    redactAgentError("模型调用失败", e, target.apiKey),
                )
            }
            val toolCalls = completion.toolCalls
            convo += ModelMessage(
                localId = "consolidate:assistant:$round",
                role = "assistant",
                content = completion.content?.takeIf { it.isNotBlank() },
                reasoningContent = completion.reasoning?.takeIf { it.isNotBlank() },
                toolCalls = toolCalls,
                createdAt = clock(),
            )
            if (toolCalls.isEmpty()) {
                return ConsolidationLoopOutcome.Finished(completion.content)
            }
            for (call in toolCalls) {
                stats.toolCalls++
                val execution = executor.execute(call)
                val effect = execution.effect
                if (effect.mergeSucceeded) stats.merges++
                stats.removedKeys += effect.removedKeys
                if (effect.writeSucceeded) stats.written++
                stats.forgotten += effect.forgotten
                if (effect.inspected) stats.inspections++
                convo += ModelMessageCodec.toolResultMessage(
                    localId = "consolidate:tool:$round:${call.id}",
                    call = call,
                    resultJson = capAgentToolResult(execution.resultJson),
                    createdAt = clock(),
                )
            }
            round++
        }
        val lastText = convo.lastOrNull { it.role == "assistant" }?.content
        return ConsolidationLoopOutcome.RoundLimit(lastText)
    }

    private fun resultFrom(
        stats: ConsolidationStats,
        target: MaintenanceModelTarget,
        success: Boolean,
        reportPrefix: String?,
        finalText: String?,
    ): ConsolidationResult {
        val parts = ArrayList<String>()
        if (reportPrefix != null) parts += reportPrefix
        parts += countsLine(stats)
        cleanModelSentence(finalText)?.let { parts += it }
        parts += "（模型 ${target.modelLabel}）"
        val report = truncateSafely(parts.joinToString("；"), MAX_REPORT_CHARS).trim()
        return ConsolidationResult(
            success = success,
            report = report,
            merges = stats.merges,
            removedKeys = stats.removedKeys,
            written = stats.written,
            forgotten = stats.forgotten,
            toolCalls = stats.toolCalls,
            modelLabel = target.modelLabel,
        )
    }

    private fun countsLine(stats: ConsolidationStats): String =
        "合并 ${stats.merges} 组（减少 ${stats.removedKeys} 条），" +
            "更新/归一 ${stats.written} 条，清理 ${stats.forgotten} 条"

    /** Model prose is appended only when it carries no digits, so it cannot fake counts. */
    private fun cleanModelSentence(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.any { it.isDigit() }) return null
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        val collapsed = line.replace(WHITESPACE, " ")
        return truncateSafely(collapsed, MAX_MODEL_SENTENCE_CHARS).trim().takeIf { it.isNotEmpty() }
    }

    companion object {
        private const val SESSION_ID = "memory-consolidation"
        private const val EMPTY_REPORT = "暂无记忆需要整理"
        private const val NO_KEY_REPORT = "未配置模型 API 密钥，无法整理记忆"
        private const val CONSOLIDATION_INSTRUCTION =
            "请现在整理记忆，合并重复与近义条目、统一命名和表述、清理过期或低价值条目，完成后给出简短中文总结。"
        private const val MAX_REPORT_CHARS = 400
        private const val MAX_MODEL_SENTENCE_CHARS = 120
        private val WHITESPACE = Regex("\\s+")
    }
}
