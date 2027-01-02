package app.collab.director

import app.collab.model.ModelMessage
import app.collab.net.NodeJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class CompactionResult(
    val messages: List<ModelMessage>,
    val digest: String?,
    val shakenResults: Int,
    val digestedGroups: Int,
    val keptMessages: Int,
    val changed: Boolean,
    /**
     * Pre-compaction messages removed from the window by a digest replacement. Empty for
     * shaking-only compaction, which keeps every message group in place.
     */
    val compactedMessages: List<ModelMessage> = emptyList(),
)

/**
 * Craft-style local context management:
 *
 * 1. Tool-call batches (assistant tool_calls plus immediately following tool results) are atomic
 *    groups and are never split.
 * 2. Old read-only tool results outside the kept recent suffix are shaken to a tiny placeholder.
 *    If shaking alone brings the context under budget, shaking is the whole compaction: no model
 *    summary is requested and every message group stays in the window.
 * 3. If that is still over budget, the old prefix is replaced by an LLM summary when the supplied
 *    [ContextSummarizer] returns one, otherwise by a deterministic local digest of main excerpts.
 * 4. The recent suffix is always kept intact.
 */
object ContextCompactor {
    /**
     * Remote read-only results that may be shaken during compaction. This is not a concurrency
     * allowlist: some of these tools still mutate local caches, cards, or active tracking.
     */
    val READ_ONLY_TOOL_NAMES: Set<String> = setOf(
        "web",
        "project",
        "agent",
        "task",
        "memory",
        "schedule",
        "todo",
    )

    /**
     * Tools whose latest per-action result (`name:action`) the model depends on for current worker
     * state; each `task:<action>` key keeps its own most recent result during shaking.
     */
    val KEEP_LATEST_TOOL_NAMES: Set<String> = setOf("task")

    const val SHAKEN_TOOL_RESULT =
        """{"shaken":true,"note":"Old read-only tool result omitted during context compaction."}"""

    private const val DIGEST_HEADER =
        "Deterministic context digest (locally generated; older turns condensed):"
    private const val MAX_DIGEST_CHARS = 16_000
    private const val MAX_PREVIOUS_DIGEST_CHARS = 6_000
    private const val MESSAGE_OVERHEAD_TOKENS = 4

    /**
     * CJK code points (Han, kana, CJK punctuation and fullwidth forms) weigh about 0.75 token per
     * character; all other characters weigh about 0.25 token (chars/4). Rounded up once per call.
     */
    fun estimateTextTokens(text: String?): Int = (weightedUnits(text) + 3) / 4

    fun estimateMessageTokens(message: ModelMessage): Int {
        var units = weightedUnits(message.content) +
            weightedUnits(message.reasoningContent) +
            weightedUnits(message.toolCallId) +
            weightedUnits(message.name)
        for (call in message.toolCalls) {
            units += weightedUnits(call.id) + weightedUnits(call.name) + weightedUnits(call.arguments)
        }
        return MESSAGE_OVERHEAD_TOKENS + (units + 3) / 4
    }

    /** Character weights before division by four: 3 per CJK code point, 1 per other code point. */
    internal fun weightedUnits(text: String?): Int {
        if (text.isNullOrEmpty()) return 0
        var units = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            units += if (isCjkCodePoint(codePoint)) 3 else 1
            index += Character.charCount(codePoint)
        }
        return units
    }

    private fun isCjkCodePoint(codePoint: Int): Boolean {
        if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) return true
        return when (codePoint) {
            in 0x3000..0x303F, // CJK symbols and punctuation
            in 0x3040..0x30FF, // hiragana and katakana
            in 0x3400..0x4DBF, // Han extension A
            in 0x4E00..0x9FFF, // CJK unified ideographs
            in 0xF900..0xFAFF, // CJK compatibility ideographs
            in 0xFF00..0xFFEF, // fullwidth forms and punctuation
            in 0x20000..0x2FFFF -> true // supplementary Han and compatibility ideographs
            else -> false
        }
    }

    fun estimateTokens(messages: List<ModelMessage>, digest: String? = null): Int {
        var total = estimateTextTokens(digest)
        for (message in messages) total += estimateMessageTokens(message)
        return total
    }

    suspend fun compact(
        messages: List<ModelMessage>,
        thresholdTokens: Int,
        previousDigest: String? = null,
        summarizer: ContextSummarizer = ContextSummarizer { _, _ -> null },
    ): CompactionResult {
        val safeThreshold = thresholdTokens.coerceAtLeast(1)
        val before = estimateTokens(messages, previousDigest)
        if (before <= safeThreshold) {
            return CompactionResult(
                messages = messages,
                digest = previousDigest,
                shakenResults = 0,
                digestedGroups = 0,
                keptMessages = messages.size,
                changed = false,
            )
        }
        val groups = groupMessages(messages)
        if (groups.isEmpty()) {
            return CompactionResult(messages, previousDigest, 0, 0, 0, changed = false)
        }

        val keepBudget = (safeThreshold / 2).coerceAtLeast(1)
        var suffixStart = groups.lastIndex
        var suffixTokens = groups.last().tokens
        var cursor = groups.lastIndex - 1
        while (cursor >= 0 && suffixTokens + groups[cursor].tokens <= keepBudget) {
            suffixTokens += groups[cursor].tokens
            suffixStart = cursor
            cursor--
        }
        if (suffixStart == 0) {
            // The whole context fits in the recent budget; nothing old to condense.
            return CompactionResult(messages, previousDigest, 0, 0, messages.size, changed = false)
        }

        val oldGroups = groups.subList(0, suffixStart)
        val keptGroups = groups.subList(suffixStart, groups.size)
        val keptMessages = keptGroups.flatMap { it.messages }
        val compactedMessages = oldGroups.flatMap { it.messages }

        val toolKeyByCallId = HashMap<String, String>()
        for (group in groups) {
            for (message in group.messages) {
                if (message.role == "assistant") {
                    for (call in message.toolCalls) {
                        toolKeyByCallId[call.id] = callKey(call.name, call.arguments)
                    }
                }
            }
        }
        val latestKeptIndex = HashMap<String, Int>()
        var globalIndex = 0
        for (group in groups) {
            for (message in group.messages) {
                if (message.role == "tool") {
                    val toolKey = toolKeyByCallId[message.toolCallId]
                        ?: message.name?.takeIf { it.isNotBlank() }
                    if (toolKey != null && toolKey.substringBefore(':') in KEEP_LATEST_TOOL_NAMES) {
                        latestKeptIndex[toolKey] = globalIndex
                    }
                }
                globalIndex++
            }
        }
        var shakenCount = 0
        var shakeIndex = 0
        val shakenGroups = oldGroups.map { group ->
            val callsById = group.messages
                .firstOrNull { it.role == "assistant" && it.toolCalls.isNotEmpty() }
                ?.toolCalls
                ?.associateBy { it.id }
                .orEmpty()
            val updated = group.messages.map { message ->
                val currentIndex = shakeIndex++
                if (message.role != "tool") return@map message
                val call = callsById[message.toolCallId]
                val toolKey = call?.let { callKey(it.name, it.arguments) }
                    ?: message.name?.takeIf { it.isNotBlank() }
                val baseName = toolKey?.substringBefore(':')
                val protected = toolKey != null && latestKeptIndex[toolKey] == currentIndex
                if (baseName in READ_ONLY_TOOL_NAMES && !protected &&
                    message.content != SHAKEN_TOOL_RESULT
                ) {
                    shakenCount++
                    message.copy(content = SHAKEN_TOOL_RESULT)
                } else {
                    message
                }
            }
            MessageGroup(updated, totalTokens(updated))
        }

        val shakenMessages = shakenGroups.flatMap { it.messages } + keptMessages
        val afterShake = estimateTokens(shakenMessages, previousDigest)
        if (afterShake <= safeThreshold) {
            // Shaking alone fits the budget: no message group leaves the window, no model call.
            return CompactionResult(
                messages = shakenMessages,
                digest = previousDigest,
                shakenResults = shakenCount,
                digestedGroups = 0,
                keptMessages = shakenMessages.size,
                changed = shakenCount > 0,
                compactedMessages = emptyList(),
            )
        }

        val summary = summarizer.summarize(compactedMessages, previousDigest.orEmpty())
        val digest = summary?.trim()?.takeIf { it.isNotEmpty() }
            ?: buildDigest(previousDigest, shakenGroups)
        return CompactionResult(
            messages = keptMessages,
            digest = digest,
            shakenResults = shakenCount,
            digestedGroups = oldGroups.size,
            keptMessages = keptMessages.size,
            changed = true,
            compactedMessages = compactedMessages,
        )
    }

    private fun callKey(name: String, arguments: String): String {
        val action = runCatching {
            val element = NodeJson.parseToJsonElement(arguments) as? JsonObject ?: return@runCatching null
            (element["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }.getOrNull()
        return if (action.isNullOrBlank()) name else "$name:$action"
    }

    private data class MessageGroup(
        val messages: List<ModelMessage>,
        val tokens: Int,
    )

    private fun groupMessages(messages: List<ModelMessage>): List<MessageGroup> {
        val groups = mutableListOf<MessageGroup>()
        var index = 0
        while (index < messages.size) {
            val message = messages[index]
            if (message.role == "assistant" && message.toolCalls.isNotEmpty()) {
                val batch = mutableListOf(message)
                var cursor = index + 1
                while (cursor < messages.size && messages[cursor].role == "tool") {
                    batch += messages[cursor]
                    cursor++
                }
                groups += MessageGroup(batch, totalTokens(batch))
                index = cursor
            } else {
                groups += MessageGroup(listOf(message), totalTokens(listOf(message)))
                index++
            }
        }
        return groups
    }

    private fun totalTokens(messages: List<ModelMessage>): Int {
        var total = 0
        for (message in messages) total += estimateMessageTokens(message)
        return total
    }

    private fun buildDigest(previousDigest: String?, oldGroups: List<MessageGroup>): String {
        val builder = StringBuilder(DIGEST_HEADER)
        val prior = previousDigest?.trim().orEmpty()
        if (prior.isNotEmpty()) {
            builder.append("\nEarlier digest: ")
            builder.append(prior.take(MAX_PREVIOUS_DIGEST_CHARS))
            if (prior.length > MAX_PREVIOUS_DIGEST_CHARS) builder.append(" …")
        }
        val lines = mutableListOf<String>()
        var omitted = 0
        var projectedChars = builder.length
        for (group in oldGroups) {
            for (message in group.messages) {
                val line = digestLine(message)
                val projected = projectedChars + 1 + line.length
                if (projected > MAX_DIGEST_CHARS) {
                    omitted++
                } else {
                    lines += line
                    projectedChars = projected
                }
            }
        }
        for (line in lines) {
            builder.append('\n').append(line)
        }
        if (omitted > 0) {
            builder.append("\n- … ").append(omitted).append(" older messages omitted")
        }
        if (lines.isEmpty() && omitted == 0) {
            builder.append("\n- (no older content)")
        }
        return builder.toString()
    }

    private fun digestLine(message: ModelMessage): String = when (message.role) {
        "user" -> "- user: ${excerpt(message.content, 240)}"
        "assistant" -> {
            val parts = mutableListOf<String>()
            val content = message.content?.takeIf { it.isNotBlank() }
            if (content != null) parts += excerpt(content, 240)
            val reasoning = message.reasoningContent?.takeIf { it.isNotBlank() }
            if (reasoning != null) parts += "[reasoning] ${excerpt(reasoning, 120)}"
            if (message.toolCalls.isNotEmpty()) {
                val calls = message.toolCalls.joinToString(", ") { call ->
                    "${call.name}(${excerpt(call.arguments, 120)})"
                }
                parts += "[tool calls: $calls]"
            }
            "- assistant: ${parts.joinToString(" ").ifEmpty { "(empty)" }}"
        }
        "tool" -> "- tool(${message.name ?: "tool"}): ${excerpt(message.content, 200)}"
        "system" -> "- system: ${excerpt(message.content, 240)}"
        else -> "- ${message.role}: ${excerpt(message.content, 200)}"
    }

    private fun excerpt(text: String?, maxChars: Int): String {
        val collapsed = text.orEmpty().replace(WHITESPACE, " ").trim()
        if (collapsed.length <= maxChars) return collapsed
        return collapsed.take(maxChars) + "…"
    }

    private val WHITESPACE = Regex("\\s+")
}
