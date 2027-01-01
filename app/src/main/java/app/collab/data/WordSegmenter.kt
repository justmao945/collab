package app.collab.data

import java.util.Locale

/** Word tokenizer used for memory indexing and query tokenization. */
fun interface WordSegmenter {
    fun tokenize(text: String): List<String>
}

/**
 * Production segmenter uses ICU `BreakIterator.getWordInstance(Locale.getDefault())` on the
 * Android runtime so CJK text segments into words. Plain JVM unit-test processes have no real
 * ICU implementation, so they fall back to a deterministic Unicode run/CJK-bigram tokenizer.
 */
object WordSegmenters {
    fun default(): WordSegmenter =
        if (isAndroidRuntime()) IcuWordSegmenter() else FallbackWordSegmenter()

    private fun isAndroidRuntime(): Boolean {
        val vm = System.getProperty("java.vm.name").orEmpty().lowercase(Locale.ROOT)
        return vm.contains("dalvik") || vm.contains("art")
    }
}

internal class IcuWordSegmenter(
    private val locale: Locale = Locale.getDefault(),
) : WordSegmenter {
    override fun tokenize(text: String): List<String> {
        val lowered = text.lowercase(locale)
        val iterator = android.icu.text.BreakIterator.getWordInstance(locale)
        iterator.setText(lowered)
        val out = ArrayList<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != android.icu.text.BreakIterator.DONE) {
            val token = lowered.substring(start, end)
            if (token.any { Character.isLetterOrDigit(it) }) out += token
            start = end
            end = iterator.next()
        }
        return out
    }
}

/** Deterministic JVM fallback: Latin/digit runs + CJK overlapping bigrams. */
internal class FallbackWordSegmenter(
    private val locale: Locale = Locale.getDefault(),
) : WordSegmenter {
    override fun tokenize(text: String): List<String> {
        val lowered = text.lowercase(locale)
        val out = ArrayList<String>()
        val run = StringBuilder()
        var runCjk = false
        fun flush() {
            if (run.isEmpty()) return
            val value = run.toString()
            if (runCjk && value.codePointCount(0, value.length) > 1) {
                var i = 0
                var previous: String? = null
                while (i < value.length) {
                    val cp = value.codePointAt(i)
                    val piece = String(Character.toChars(cp))
                    if (previous != null) out += previous + piece
                    previous = piece
                    i += Character.charCount(cp)
                }
            } else {
                out += value
            }
            run.setLength(0)
        }
        var i = 0
        while (i < lowered.length) {
            val cp = lowered.codePointAt(i)
            val isToken = Character.isLetterOrDigit(cp)
            val isCjk = isCjkCodePoint(cp)
            if (!isToken) {
                flush()
            } else {
                if (run.isNotEmpty() && (isCjk != runCjk)) flush()
                runCjk = isCjk
                run.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        flush()
        return out
    }

    private fun isCjkCodePoint(cp: Int): Boolean =
        cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xF900..0xFAFF ||
            cp in 0x3040..0x30FF || cp in 0xAC00..0xD7AF
}
