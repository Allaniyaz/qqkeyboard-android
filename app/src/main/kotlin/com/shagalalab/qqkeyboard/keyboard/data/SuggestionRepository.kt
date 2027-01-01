package com.shagalalab.qqkeyboard.keyboard.data

import android.content.Context
import com.shagalalab.qqkeyboard.keyboard.data.db.SeedDictionary
import com.shagalalab.qqkeyboard.keyboard.data.db.UserDictionary
import com.shagalalab.qqkeyboard.keyboard.utils.DiacriticRestorer
import com.shagalalab.qqkeyboard.keyboard.utils.FuzzyMatcher
import com.shagalalab.qqkeyboard.keyboard.utils.KeyPoint
import com.shagalalab.qqkeyboard.keyboard.utils.SpellingIndex
import com.shagalalab.qqkeyboard.keyboard.utils.SwipeLexicon
import com.shagalalab.qqkeyboard.keyboard.utils.SwipeRecognizer
import com.shagalalab.qqkeyboard.keyboard.utils.WordEnding
import com.shagalalab.qqkeyboard.keyboard.utils.kaaLowercase
import com.shagalalab.qqkeyboard.keyboard.utils.plainLetters

class SuggestionRepository(context: Context) {

    private val seed = SeedDictionary(context)
    private val user = UserDictionary.getInstance(context)

    private val seedWords = mutableMapOf<String, List<Pair<String, Int>>>()
    private val swipeLexicons = mutableMapOf<String, SwipeLexicon>()
    private val spellingIndexes = mutableMapOf<String, SpellingIndex>()
    private val endings = mutableMapOf<String, List<WordEnding>>()

    // Blocking — call from IO dispatcher
    fun getSuggestions(prefix: String, script: String, limit: Int = 5): List<String> {
        if (prefix.isEmpty()) return emptyList()
        val lowerPrefix = prefix.kaaLowercase()

        val seedExact = seed.query(lowerPrefix, script, 10)
        val userExact = user.query(lowerPrefix, script, 10)

        val scores = mutableMapOf<String, Int>()
        seedExact.forEach { (word, freq) -> scores[word] = freq }
        userExact.forEach { (word, freq) ->
            scores[word] = (scores[word] ?: 0) + freq * 2
        }

        val exactResults = scores.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }

        if (exactResults.size >= limit) return exactResults

        // Fuzzy fallback: transpositions + diacritic variants
        val candidates = FuzzyMatcher.candidatePrefixes(lowerPrefix).toList()
        if (candidates.isEmpty()) return exactResults

        val seedFuzzy = seed.queryPrefixes(candidates, script, 10)
        val userFuzzy = user.queryPrefixes(candidates, script, 10)

        val fuzzyScores = mutableMapOf<String, Int>()
        seedFuzzy.forEach { (word, freq) -> fuzzyScores[word] = freq }
        userFuzzy.forEach { (word, freq) ->
            fuzzyScores[word] = (fuzzyScores[word] ?: 0) + freq * 2
        }

        exactResults.forEach { fuzzyScores.remove(it) }

        val fuzzyResults = fuzzyScores.entries
            .sortedByDescending { it.value }
            .take(limit - exactResults.size)
            .map { it.key }

        return exactResults + fuzzyResults
    }

    /** Reads the dictionary of [script] into memory, which would otherwise hold up the first swipe. */
    // Blocking — call from IO dispatcher
    fun prepareForSwiping(script: String) {
        swipeLexicon(script)
    }

    @Synchronized
    private fun swipeLexicon(script: String): SwipeLexicon =
        swipeLexicons.getOrPut(script) { SwipeLexicon(seedWords(script)) }

    @Synchronized
    private fun seedWords(script: String): List<Pair<String, Int>> = seedWords.getOrPut(script) { seed.words(script) }

    /** Restores special letters by the dictionary of [script] and the user's own words as they are now. */
    // Blocking — call from IO dispatcher
    @Synchronized
    fun diacriticRestorer(script: String): DiacriticRestorer {
        // A learned word without special letters may have been typed that way out of convenience.
        // One that the user has added is meant as it is.
        val added = user.words("").filter { it.manual && it.script == script }.mapTo(mutableSetOf()) { it.word }
        val userWords = user.scoredWords(script)
            .filter { (word, _) -> word in added || word != word.plainLetters() }
            .map { (word, score) -> word to score * 2 }
        return DiacriticRestorer(
            indexes = listOf(
                spellingIndexes.getOrPut(script) { SpellingIndex(seedWords(script)) },
                SpellingIndex(userWords),
            ),
            endings = endings.getOrPut(script) { seed.endings(script) },
        )
    }

    /** Makes [word] one of the user's own, whose letters are left alone. */
    // Blocking — call from IO dispatcher
    fun keepSpelling(word: String, script: String) {
        user.addWord(word.kaaLowercase(), script)
    }

    /** The words most likely meant by sliding a finger along [path] over the letter [keys]. */
    // Blocking — call from IO dispatcher
    fun getSwipedWords(
        path: List<KeyPoint>,
        keys: Map<Char, KeyPoint>,
        script: String,
        limit: Int = 4,
    ): List<String> {
        // Read anew each time: it is small, and changes as the user types and edits it.
        val userWords = user.scoredWords(script).map { (word, score) -> word to score * 2 }
        return SwipeRecognizer(keys).recognize(path, listOf(swipeLexicon(script), SwipeLexicon(userWords)), limit)
    }

    // Blocking — call from IO dispatcher
    fun getBigramPredictions(lastWord: String, script: String, limit: Int = 5): List<String> {
        if (lastWord.isEmpty()) return emptyList()

        val lowerLastWord = lastWord.kaaLowercase()

        val seedResults = seed.queryBigrams(lowerLastWord, script, 10)
        val userResults = user.queryBigrams(lowerLastWord, script, 10)

        val scores = mutableMapOf<String, Int>()
        seedResults.forEach { (word, freq) -> scores[word] = freq }
        userResults.forEach { (word, freq) ->
            scores[word] = (scores[word] ?: 0) + freq * 2
        }

        return scores.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }
    }

    // Words are stored in lowercase, as in the seed dictionary, so that "Men" at the start of a
    // sentence and "men" in the middle of one are a single entry. The suggestion strip restores
    // the capitals to match what is being typed.

    // Blocking — call from IO dispatcher
    fun learnWord(word: String, script: String) {
        user.learnWord(word.kaaLowercase(), script)
    }

    // Blocking — call from IO dispatcher
    fun learnBigram(prefix: String, nextWord: String, script: String) {
        user.learnBigram(prefix.kaaLowercase(), nextWord.kaaLowercase(), script)
    }
}
