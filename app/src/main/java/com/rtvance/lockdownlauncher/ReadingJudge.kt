package com.rtvance.lockdownlauncher

/** How alike in meaning two sentences are, 0..1-ish (cosine similarity). */
fun interface SentenceSimilarity {
    fun similarity(a: String, b: String): Double
}

/**
 * Minimum meaning similarity (Universal Sentence Encoder cosine) for a reading to pass when the
 * words don't match. Set to 85% by the parent (2026-10-24). The popup shows each attempt's
 * meaning score so this can be tuned against what the phone actually reports.
 */
const val GIST_PASS_THRESHOLD = 0.85

private val NEGATIONS = setOf(
    "not", "no", "never", "dont", "doesnt", "cant", "cannot", "wont", "isnt", "arent",
    "wasnt", "didnt", "shouldnt", "couldnt", "nothing", "neither", "nor"
)

/**
 * True if the text contains a negation. Sentence embeddings are weak at telling "do not hit" from
 * "do hit", so a meaning pass additionally requires both sentences to agree on having one.
 */
fun hasNegation(text: String): Boolean =
    text.lowercase()
        .replace(Regex("""['’‘`]"""), "")
        .split(Regex("""[^a-z]+"""))
        .any { it in NEGATIONS }

/** Why a reading passed or not, so the popup can show it and tests can assert on it. */
data class ReadingVerdict(val passed: Boolean, val wordAccuracy: Double, val gist: Double?, val reason: String)

/**
 * Free, offline "did she read it" check. Pass if the words match (>= [WordMatcher.PASS_THRESHOLD])
 * OR the meaning matches: similarity >= [GIST_PASS_THRESHOLD], the same negation-ness, and the heard
 * sentence is at least as close to THIS rule as to any other rule (so reading a different rule
 * aloud fails). [similarity] is null when the model isn't available, which leaves only the word match.
 */
fun judgeReading(
    similarity: SentenceSimilarity?,
    target: String,
    heard: String,
    allRules: List<String>
): ReadingVerdict {
    val words = WordMatcher.accuracy(target, heard)
    if (words >= WordMatcher.PASS_THRESHOLD) return ReadingVerdict(true, words, null, "words match")
    if (similarity == null) return ReadingVerdict(false, words, null, "meaning check unavailable")

    val gist = similarity.similarity(target, heard)
    if (gist < GIST_PASS_THRESHOLD) return ReadingVerdict(false, words, gist, "meaning too different")
    if (hasNegation(target) != hasNegation(heard)) {
        return ReadingVerdict(false, words, gist, "meaning flipped (not/no)")
    }
    val closerToAnother = allRules.any { it != target && similarity.similarity(it, heard) > gist }
    if (closerToAnother) return ReadingVerdict(false, words, gist, "closer to a different rule")
    return ReadingVerdict(true, words, gist, "meaning matches")
}
