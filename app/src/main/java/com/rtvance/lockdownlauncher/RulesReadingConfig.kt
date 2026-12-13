package com.rtvance.lockdownlauncher

import org.json.JSONObject

/** One parent the child may always call. Supplied by the parent app. */
data class ParentNumber(val label: String, val number: String)

/**
 * Parent-authored weekly rules-reading settings, delivered in the per-user config bundle as the
 * `rules_reading` object (contract in docs/superpowers/plans/2026-10-24-weekly-rules-reading.md).
 */
data class RulesReadingConfig(
    val enabled: Boolean,
    val phoneRules: List<String>,
    val houseRules: List<String>,
    val parentNumbers: List<ParentNumber>
) {
    /** Phone rules first, then house rules — the order the child reads them in. */
    val allRules: List<String> get() = phoneRules + houseRules
}

/** Returns null on malformed JSON. Trims entries and drops blank rules/numbers. */
fun parseRulesReadingConfig(json: String): RulesReadingConfig? {
    return try {
        val obj = JSONObject(json)
        fun strings(key: String): List<String> {
            val arr = obj.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).map { arr.optString(it, "").trim() }.filter { it.isNotEmpty() }
        }
        val numbers = obj.optJSONArray("parent_numbers")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val number = o.optString("number", "").trim()
                if (number.isEmpty()) null else ParentNumber(o.optString("label", "").trim(), number)
            }
        } ?: emptyList()
        RulesReadingConfig(
            enabled = obj.optBoolean("enabled", false),
            phoneRules = strings("phone_rules"),
            houseRules = strings("house_rules"),
            parentNumbers = numbers
        )
    } catch (e: Exception) {
        null
    }
}
