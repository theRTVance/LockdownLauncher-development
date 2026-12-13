package com.rtvance.lockdownlauncher

/**
 * Scores how closely dictated text matches a rule, for the weekly rules-reading lock
 * (see docs/superpowers/specs/2026-10-24-weekly-rules-reading-design.md).
 *
 * Pure Kotlin, no Android types, so it is JVM unit-testable. Comparison is word-level and
 * case/punctuation-insensitive; accuracy is 1 - (word edit distance / longer word count), so
 * both missing and extra spoken words cost accuracy.
 */
object WordMatcher {
    /** Parent-decided pass mark: 95% of words right. */
    const val PASS_THRESHOLD = 0.95

    fun accuracy(expected: String, spoken: String): Double {
        val a = words(expected)
        val b = words(spoken)
        if (a.isEmpty() && b.isEmpty()) return 1.0
        val longest = maxOf(a.size, b.size)
        val distance = editDistance(a, b)
        return (1.0 - distance.toDouble() / longest).coerceIn(0.0, 1.0)
    }

    /**
     * Dictation writes "9 p.m." where a rule says "9pm", so a.m./p.m. are normalized first and a
     * standalone "am"/"pm" token is glued onto the number before it ("9 pm" -> "9pm").
     */
    private fun words(text: String): List<String> {
        val tokens = text.lowercase()
            .replace(Regex("""\b([ap])\.\s?m\.?"""), "$1m")            .replace(Regex("""[^\p{L}\p{N}\s]"""), "")
            .split(Regex("""\s+"""))
            .filter { it.isNotEmpty() }
        val merged = ArrayList<String>(tokens.size)
        for (t in tokens) {
            if ((t == "am" || t == "pm") && merged.isNotEmpty() && merged.last().all { it.isDigit() }) {
                merged[merged.size - 1] = merged.last() + t
            } else {
                merged.add(t)
            }
        }
        return merged
    }

    private fun editDistance(a: List<String>, b: List<String>): Int {
        var prev = IntArray(b.size + 1) { it }
        for (i in 1..a.size) {
            val cur = IntArray(b.size + 1)
            cur[0] = i
            for (j in 1..b.size) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            prev = cur
        }
        return prev[b.size]
    }
}
