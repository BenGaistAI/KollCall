package com.example.kollcall

import java.util.Locale

/**
 * Matches spoken (STT) text against contact display names.
 *
 * Handles common Hebrew STT quirks by stripping niqqud (vowel points) and
 * punctuation before comparing, and by scoring both the full contact name
 * and its individual words (so a one-word utterance like "אבא" can match
 * a contact saved as "אבא כהן").
 */
object FuzzyMatcher {

    private val NIQQUD_REGEX = Regex("[֑-ׇ]")
    private val NON_LETTER_REGEX = Regex("[^\\p{L}\\p{Nd}]")

    private const val MATCH_THRESHOLD = 0.6
    private const val CONTAINMENT_SCORE = 0.85

    // "call"/"dial" verbs he might lead with, e.g. "תתקשר לדני" - stripped so
    // "תתקשר" doesn't get compared against the contact list as if it were
    // part of the name.
    private val CALL_VERBS = setOf(
        "תתקשר", "תתקשרי", "תתקשרו",
        "תקשר", "תקשרי",
        "חייג", "חייגי", "תחייג", "תחייגי", "לחייג",
        "טלפן", "תטלפן", "לטלפן",
        "צלצל", "תצלצל", "לצלצל",
        "להתקשר"
    ).map { normalize(it) }.toSet()

    // Politeness words that can show up either before the command
    // ("בבקשה תתקשר לדני") or trailing after the name ("תתקשר לדני בבקשה").
    private val FILLER_WORDS = setOf("בבקשה", "אנא", "תודה").map { normalize(it) }.toSet()

    // Standalone preposition words ("תתקשר עם דני"). "ל" is usually fused
    // directly onto the next word instead ("תתקשר לדני") and is handled
    // separately below.
    private val STANDALONE_PREPOSITIONS = setOf("אל", "עם", "אצל", "ל").map { normalize(it) }.toSet()

    /**
     * Strips a leading "call [to] " command phrase, e.g. "תתקשר לדני" -> "דני",
     * "תתקשר עם דני" -> "דני", so only the name itself gets matched.
     */
    fun stripCallPrefix(text: String): String {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.toMutableList()
        if (words.isEmpty()) return text

        while (words.isNotEmpty() && normalize(words.first()) in FILLER_WORDS) {
            words.removeAt(0)
        }

        if (words.isNotEmpty() && normalize(words.first()) in CALL_VERBS) {
            words.removeAt(0)
            if (words.isNotEmpty()) {
                if (normalize(words.first()) in STANDALONE_PREPOSITIONS) {
                    words.removeAt(0)
                } else {
                    val firstWord = words[0]
                    if (firstWord.length > 2 && firstWord.first() == 'ל') {
                        words[0] = firstWord.substring(1)
                    }
                }
            }
        }

        // Trailing politeness words shouldn't be treated as part of the
        // name either, e.g. "תתקשר לדני בבקשה" -> "דני".
        while (words.isNotEmpty() && normalize(words.last()) in FILLER_WORDS) {
            words.removeAt(words.size - 1)
        }

        val result = words.joinToString(" ").trim()
        return result.ifEmpty { text }
    }

    fun normalize(input: String): String {
        val noNiqqud = NIQQUD_REGEX.replace(input, "")
        val lettersOnly = NON_LETTER_REGEX.replace(noNiqqud, "")
        return lettersOnly.lowercase(Locale.ROOT)
    }

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            for (j in 0..b.length) prev[j] = curr[j]
        }
        return prev[b.length]
    }

    fun similarity(a: String, b: String): Double {
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1.0
        return 1.0 - levenshtein(a, b).toDouble() / maxLen
    }

    /**
     * Returns the best-matching contact for [spokenText], or null if nothing
     * clears the match threshold.
     */
    fun findBestMatch(spokenText: String, contacts: List<Contact>): Contact? {
        val normSpoken = normalize(spokenText)
        if (normSpoken.isEmpty()) return null

        var best: Contact? = null
        var bestScore = 0.0

        for (contact in contacts) {
            val score = scoreContact(normSpoken, contact)
            if (score > bestScore) {
                bestScore = score
                best = contact
            }
        }

        return if (bestScore >= MATCH_THRESHOLD) best else null
    }

    private fun scoreContact(normSpoken: String, contact: Contact): Double {
        val normFullName = normalize(contact.name)
        if (normFullName.isEmpty()) return 0.0

        // A contact whose *entire* name is exactly what was said is
        // unambiguous - nothing else can outrank it. Without this, saying
        // "אמא" for a contact literally named "אמא" could otherwise tie
        // with (and lose to, depending on DB order) a contact like "יותם
        // אמא" that merely contains "אמא" as one of its words.
        if (normFullName == normSpoken) return 1.0

        val fullNameScore = comparisonScore(normSpoken, normFullName)

        var bestWordScore = 0.0
        for (word in contact.name.trim().split(Regex("\\s+"))) {
            val normWord = normalize(word)
            if (normWord.isEmpty()) continue
            val wordScore = comparisonScore(normSpoken, normWord)
            if (wordScore > bestWordScore) bestWordScore = wordScore
        }
        // A single matching word is real signal, but is capped just below
        // a true full-name match so it can never win a tie against one.
        val cappedWordScore = bestWordScore * 0.95

        return maxOf(fullNameScore, cappedWordScore)
    }

    private fun comparisonScore(a: String, b: String): Double {
        if (a == b) return 1.0

        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        if (shorter.length >= 2 && longer.contains(shorter)) {
            // Require the fragment to be a substantial chunk of the longer
            // string, not just a couple of letters that happen to appear
            // inside an unrelated (e.g. noisy/garbled) transcription.
            val coverage = shorter.length.toDouble() / longer.length
            if (coverage >= 0.5) return CONTAINMENT_SCORE
        }

        return similarity(a, b)
    }
}
