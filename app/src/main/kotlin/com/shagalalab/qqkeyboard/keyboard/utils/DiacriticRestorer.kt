package com.shagalalab.qqkeyboard.keyboard.utils

/** Words that can be looked up by how they look when typed with plain letters only. */
class SpellingIndex(words: List<Pair<String, Int>>) {

    private class Entry(val plain: String, val word: String, val weight: Int)

    // Searched by halving rather than kept in a map, which for the whole dictionary would take
    // several times the memory.
    private val entries = words.map { (word, weight) -> Entry(word.plainLetters(), word, weight) }.sortedBy { it.plain }

    /** All words that turn into [plain], with their weights. */
    fun spellings(plain: String): List<Pair<String, Int>> {
        val found = entries.binarySearchBy(plain) { it.plain }
        if (found < 0) return emptyList()
        var start = found
        while (start > 0 && entries[start - 1].plain == plain) start--
        var end = found + 1
        while (end < entries.size && entries[end].plain == plain) end++
        return entries.subList(start, end).map { it.word to it.weight }
    }
}

/**
 * Something that words end in, and how common it is after words whose last vowel is a back one,
 * or else a front one: it is "dıń" after "a", but "diń" after "e".
 */
data class WordEnding(val text: String, val afterBackVowel: Boolean, val weight: Int)

/**
 * Puts back the special letters in words typed with the plain ones they resemble: "salem" becomes
 * "sálem". A word is only changed if there is little doubt about what was meant.
 *
 * The numbers were found by stripping the special letters from text that the dictionary had not been
 * built from. About nine words out of ten came back, and hardly any correct ones were changed.
 *
 * @param indexes the words to choose from; weights of a word in several of them add up
 */
class DiacriticRestorer(private val indexes: List<SpellingIndex>, endings: List<WordEnding>) {

    // Weights are logarithmic: 2 more means twice as common.
    private companion object {
        /** How far ahead of other spellings with special letters the chosen one has to be. */
        const val MIN_LEAD = 5

        /** The same for the word as it was typed, if that is a word too, as in "ush" and "úsh". */
        const val MIN_LEAD_OVER_TYPED = 7

        /** How common short words have to be. Words of other languages would be changed otherwise. */
        val MIN_WEIGHT = mapOf(1 to Int.MAX_VALUE, 2 to 15, 3 to 12, 4 to 6)

        /** "OK" in Cyrillic, far more common in messages than "оқ" is. */
        const val OK = "ок"

        // For words that are not in the dictionary, but consist of one that is and an ending.
        const val MIN_INFLECTED_LENGTH = 6
        const val MIN_STEM_LENGTH = 3
        const val MIN_INFLECTED_LEAD = 6
        const val MIN_INFLECTED_WEIGHT = 36

        const val BACK_VOWELS = "aouıаоуыюя"
        const val FRONT_VOWELS = "áeióúәеиөүэ"
    }

    private val endings = endings.groupBy { it.text.plainLetters() }
    private val longestEnding = endings.maxOfOrNull { it.text.length } ?: 0

    /** Returns [typed] with its special letters, or null if nothing should be changed. */
    fun restore(typed: String): String? {
        val word = typed.kaaLowercase()
        if (word == OK) return null
        val spellings = spellings(word.plainLetters())
        val restored = when {
            spellings.isNotEmpty() -> chooseSpelling(word, spellings)
            // Whoever has typed some of the special letters has most likely typed all of them.
            word == word.plainLetters() -> restoreInflected(word)
            else -> null
        }
        if (restored == null || restored == word) return null
        return restored.zip(typed) { letter, typedLetter ->
            if (typedLetter.isUpperCase()) letter.kaaUppercaseChar() else letter
        }.joinToString("")
    }

    private fun spellings(plain: String): Map<String, Int> {
        val result = HashMap<String, Int>()
        for (index in indexes) for ((word, weight) in index.spellings(plain)) {
            result[word] = (result[word] ?: 0) + weight
        }
        return result
    }

    private fun chooseSpelling(word: String, spellings: Map<String, Int>): String? {
        val others = spellings.entries
            .filter { it.key != word && it.key.canBeTypedAs(word) }
            .sortedByDescending { it.value }
        val best = others.firstOrNull() ?: return null
        val next = others.getOrNull(1)
        val typedWeight = spellings[word]
        return best.key.takeIf {
            best.value >= (MIN_WEIGHT[word.length] ?: 0) &&
                (next == null || best.value - next.value >= MIN_LEAD) &&
                (typedWeight == null || best.value - typedWeight >= MIN_LEAD_OVER_TYPED)
        }
    }

    private fun restoreInflected(word: String): String? {
        if (word.length < MIN_INFLECTED_LENGTH) return null
        val readings = HashMap<String, Int>()
        for (split in maxOf(MIN_STEM_LENGTH, word.length - longestEnding) until word.length) {
            val possibleEndings = endings[word.substring(split)] ?: continue
            for ((stem, stemWeight) in spellings(word.substring(0, split))) {
                val isBack = stem.endsInBackSyllable()
                for (ending in possibleEndings) {
                    if (ending.afterBackVowel != isBack) continue
                    val weight = stemWeight + 2 * ending.weight
                    readings.merge(stem + ending.text, weight, ::maxOf)
                }
            }
        }
        val ranked = readings.entries.sortedByDescending { it.value }
        val best = ranked.firstOrNull() ?: return null
        val next = ranked.getOrNull(1)
        return best.key.takeIf {
            best.value >= MIN_INFLECTED_WEIGHT && (next == null || best.value - next.value >= MIN_INFLECTED_LEAD)
        }
    }

    private fun String.endsInBackSyllable(): Boolean =
        (lastOrNull { it in BACK_VOWELS || it in FRONT_VOWELS } ?: return true) in BACK_VOWELS

    /** Whether every letter of [typed] is the one in this word or the plain one in its place. */
    private fun String.canBeTypedAs(typed: String): Boolean =
        zip(typed).all { (letter, typedLetter) -> letter == typedLetter || letter.plainLetter() == typedLetter }
}
