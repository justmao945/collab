package app.collab.director

import app.collab.data.SettingsStore
import app.collab.model.ModelMessage
import app.collab.net.DirectorGateway
import app.collab.schedule.MaintenanceModelResolver
import app.collab.schedule.MaintenanceModelTarget
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Compresses the old window into a digest; null or blank falls back to a local digest. */
fun interface ContextSummarizer {
    suspend fun summarize(earlier: List<ModelMessage>, previousDigest: String): String?
}

const val CONTEXT_SUMMARY_MARKER = "CONTEXT_SUMMARY_V1"

internal val CONTEXT_SUMMARY_SYSTEM_PROMPT =
    "$CONTEXT_SUMMARY_MARKER\n" +
        "你是 Android 端协作助手（Director）的上下文压缩摘要器。你会收到较早对话的纯文本记录，" +
        "以及可能存在的上一版摘要。请把较早对话压缩合并为一份新的、紧凑的 Markdown 摘要，" +
        "输出语言跟随对话使用的语言。\n要求：\n" +
        "- 只保留对话中已经出现的事实、决定和约束，绝不编造或推测未出现的信息。\n" +
        "- 使用以下小节（有内容才写）：## 用户目标与硬性约束；## 已确认的方案与关键决策；" +
        "## 子任务/worker 派发与结论（保留 workerId、profile/tier、关键结论）；" +
        "## 已核实的技术事实（文件路径、代码结论、配置值、接口行为）；" +
        "## 未完成事项与下一步；## 错误教训与避坑。\n" +
        "- 若提供了上一版摘要，在其基础上合并更新，直接输出完整新摘要，不要嵌套或重复旧摘要标题。\n" +
        "- 目标约 3000 字符以内，简洁、可执行；不要客套，不要调用工具。"

/**
 * Production summarizer over the maintained scheduled-agent model route. Earlier messages are
 * flattened into one plain-text user message so no orphaned `role=tool` message ever reaches the
 * provider. No saved provider key, blank output, timeout, or failure returns null for local fallback.
 */
class LlmContextSummarizer(
    private val gateway: DirectorGateway,
    private val settings: SettingsStore,
    private val resolveTarget: suspend () -> MaintenanceModelTarget? = {
        MaintenanceModelResolver.fromSettings(settings).resolve()
    },
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
) : ContextSummarizer {
    internal var log: (String) -> Unit = { message ->
        Logger.getLogger(LOGGER_NAME).warning(message)
    }

    override suspend fun summarize(earlier: List<ModelMessage>, previousDigest: String): String? {
        if (earlier.isEmpty()) return null
        var finished = false
        val result = try {
            withTimeoutOrNull(timeoutMillis) {
                val summary = requestSummary(earlier, previousDigest)
                finished = true
                summary
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(redactedFailure("context summary failed", e))
            return null
        }
        if (!finished) log("context summary timed out after ${timeoutMillis}ms")
        return result
    }

    private suspend fun requestSummary(
        earlier: List<ModelMessage>,
        previousDigest: String,
    ): String? {
        val target = resolveTarget() ?: return null
        val sessionId = settings.getOrCreateSessionId()
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "system")
                    put("content", CONTEXT_SUMMARY_SYSTEM_PROMPT)
                },
            )
            add(
                buildJsonObject {
                    put("role", "user")
                    put("content", buildUserContent(earlier, previousDigest))
                },
            )
        }
        return try {
            val completion = gateway.streamChat(
                providerId = target.provider.id,
                modelId = target.model.modelId,
                apiKey = target.apiKey,
                sessionId = sessionId,
                messages = messages,
                tools = emptyList(),
                reasoningEffort = target.effort,
                onDelta = {},
            )
            completion.content?.trim()?.takeIf { it.isNotEmpty() }?.let(::capSummary)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(redactedFailure("context summary failed", e, target.apiKey))
            null
        }
    }

    private fun buildUserContent(earlier: List<ModelMessage>, previousDigest: String): String {
        val cleanDigest = previousDigest.trim()
        val header = "以下是较早的对话记录（纯文本）。请压缩合并为新的 Markdown 摘要。"
        val digestSection = if (cleanDigest.isEmpty()) {
            ""
        } else {
            "\n\n【上一版摘要（请在其基础上合并更新，直接输出完整新摘要，不要嵌套或重复旧标题）】\n" +
                truncate(cleanDigest, MAX_PREVIOUS_DIGEST_CHARS)
        }
        val transcriptBudget = (MAX_TRANSCRIPT_CHARS - header.length - 2 - digestSection.length)
            .coerceAtLeast(1)
        return header + "\n\n" + buildTranscript(earlier, transcriptBudget) + digestSection
    }

    private fun buildTranscript(messages: List<ModelMessage>, budget: Int): String {
        val blocks = messages.map { message -> truncate(formatBlock(message), MAX_MESSAGE_CHARS) }
        val joined = blocks.joinToString("\n")
        if (joined.length <= budget) return joined
        val usable = (budget - OMISSION_RESERVE_CHARS).coerceAtLeast(1)
        val headBudget = usable / 4
        val tailBudget = usable - headBudget
        val head = ArrayList<String>()
        var used = 0
        var headEnd = 0
        while (headEnd < blocks.size) {
            val block = blocks[headEnd]
            val cost = block.length + if (head.isEmpty()) 0 else 1
            if (used + cost > headBudget) break
            head += block
            used += cost
            headEnd++
        }
        val tail = ArrayList<String>()
        used = 0
        var tailStart = blocks.size
        while (tailStart > headEnd) {
            val block = blocks[tailStart - 1]
            val cost = block.length + if (tail.isEmpty()) 0 else 1
            if (used + cost > tailBudget) break
            tail += block
            used += cost
            tailStart--
        }
        val omitted = tailStart - headEnd
        val builder = StringBuilder()
        if (head.isNotEmpty()) builder.append(head.joinToString("\n"))
        if (omitted > 0) {
            if (builder.isNotEmpty()) builder.append('\n')
            builder.append("… [省略 ").append(omitted).append(" 条较早消息] …")
        }
        val tailText = tail.asReversed().joinToString("\n")
        if (tailText.isNotEmpty()) {
            if (builder.isNotEmpty()) builder.append('\n')
            builder.append(tailText)
        }
        val result = builder.toString()
        return if (result.length <= budget) result else truncate(result, budget)
    }

    private fun formatBlock(message: ModelMessage): String = when (message.role) {
        "user" -> "[用户] " + oneLine(message.content)
        "assistant" -> {
            val content = oneLine(message.content)
            val calls = if (message.toolCalls.isEmpty()) {
                ""
            } else {
                message.toolCalls.joinToString(", ") { call ->
                    val name = call.name.ifBlank { "tool" }
                    val args = truncate(oneLine(call.arguments), MAX_TOOL_ARGUMENT_CHARS)
                    "$name($args)"
                }
            }
            buildString {
                append("[助手] ")
                if (content.isNotEmpty()) append(content)
                if (calls.isNotEmpty()) {
                    if (content.isNotEmpty()) append(' ')
                    append("(调用工具: ").append(calls).append(')')
                }
                if (content.isEmpty() && calls.isEmpty()) append("(空)")
            }
        }
        "tool" -> {
            val name = message.name?.takeIf { it.isNotBlank() } ?: "tool"
            "[工具结果]($name) " + oneLine(message.content)
        }
        "system" -> "[系统] " + oneLine(message.content)
        else -> "[${message.role}] " + oneLine(message.content)
    }

    private fun oneLine(text: String?): String =
        text.orEmpty().replace(WHITESPACE, " ").trim()

    private fun truncate(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars == 1) return "…"
        return text.take(maxChars - 1) + "…"
    }

    private fun capSummary(text: String): String {
        if (text.length <= MAX_SUMMARY_CHARS) return text
        val marker = "\n…[摘要已截断]…\n"
        val available = MAX_SUMMARY_CHARS - marker.length
        val head = available / 2
        val tail = available - head
        return text.take(head) + marker + text.takeLast(tail)
    }

    private fun redactedFailure(summary: String, error: Throwable, secret: String? = null): String {
        var detail = error.message.orEmpty()
        if (!secret.isNullOrBlank()) detail = detail.replace(secret, REDACTED)
        for (pattern in SECRET_PATTERNS) detail = pattern.replace(detail, REDACTED)
        detail = detail.replace(WHITESPACE, " ").trim().take(MAX_LOG_DETAIL_CHARS)
        val type = error.javaClass.simpleName
        return if (detail.isEmpty()) "$summary ($type)" else "$summary ($type): $detail"
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 90_000L
        const val MAX_TRANSCRIPT_CHARS = 120_000
        const val MAX_MESSAGE_CHARS = 3_000
        const val MAX_PREVIOUS_DIGEST_CHARS = 6_000
        const val MAX_SUMMARY_CHARS = 8_000
        private const val MAX_TOOL_ARGUMENT_CHARS = 300
        private const val OMISSION_RESERVE_CHARS = 64
        private const val LOGGER_NAME = "app.collab.director.ContextSummarizer"
        private const val REDACTED = "[redacted]"
        private const val MAX_LOG_DETAIL_CHARS = 200
        private val WHITESPACE = Regex("\\s+")
        private val SECRET_PATTERNS = listOf(
            Regex("(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]{4,}"),
            Regex(
                "(?i)\\b(?:api[\\s_-]?key|apikey|token|secret|password|passwd|pwd|authorization)\\b" +
                    "\\s*[:=]\\s*\\S+",
            ),
            Regex("\\b(?:sk-[A-Za-z0-9_-]{8,}|sk-ant-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|xoxb-[A-Za-z0-9-]{8,})\\b"),
        )
    }
}
