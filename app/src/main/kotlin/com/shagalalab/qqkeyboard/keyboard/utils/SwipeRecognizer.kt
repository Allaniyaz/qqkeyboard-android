package com.shagalalab.qqkeyboard.keyboard.utils

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** A position on the keyboard, where neighbouring keys are 1 apart along either axis. */
data class KeyPoint(val x: Float, val y: Float)

/**
 * Words that can be typed by swiping, each with a weight that says how common it is.
 *
 * They are grouped by their first and last letters: a swipe starts and ends on those, so only a
 * small part of the dictionary has to be compared with it.
 */
class SwipeLexicon(words: List<Pair<String, Int>>) {

    private val groups = words.filter { (word, _) -> word.length > 1 }
        .groupBy { (word, _) -> word.first().plainLetter() to word.last().plainLetter() }

    fun wordsBetween(first: Char, last: Char): List<Pair<String, Int>> = groups[first to last].orEmpty()
}

/**
 * Finds the words whose letters lie along the path of a finger over the keyboard.
 *
 * The path is compared with the one a perfectly precise finger would draw for each word, straight
 * from key to key, and the closest words win, with common ones given an advantage.
 *
 * Karakalpak letters such as "ó" or "қ" sit in the top row, or have no key at all when it shows
 * digits. They may be swiped through the key of the plain letter they derive from instead.
 *
 * @param keys the centre of each letter key
 */
class SwipeRecognizer(private val keys: Map<Char, KeyPoint>) {

    private companion object {
        /** Points each path is reduced to before comparing. */
        const val SAMPLES = 32

        /** How many samples one path may run ahead of the other; corners are cut in every real swipe. */
        const val MAX_LEAD = 2

        /** How far from the first and last letters a swipe may start and end. */
        const val MAX_END_DISTANCE = 1.6f

        /** How close to the own key of a letter like "ó" the finger has to come to mean that very key. */
        const val OWN_KEY_DISTANCE = 0.6f

        /** Paths are not compared if one is this many times longer than the other, plus a margin. */
        const val MAX_LENGTH_RATIO = 1.6f
        const val LENGTH_MARGIN = 1.5f

        /** Mean squared distance from the path beyond which a word is no match at all. */
        const val MAX_MISMATCH = 1f

        // Found by simulating swipes of varying precision. The result changes little around these.
        const val PATH_FACTOR = 44f
        const val ENDS_FACTOR = 5.5f
        const val WEIGHT_FACTOR = 0.35f

        /** About the weight of the most common words, so that a user's favourite cannot win against any path. */
        const val MAX_WEIGHT = 26
    }

    /** A path reduced to evenly spaced points. */
    private class Trace(val xs: FloatArray, val ys: FloatArray, val length: Float)

    private var previousRow = FloatArray(SAMPLES)
    private var currentRow = FloatArray(SAMPLES)

    /** The best matches for [path] out of all [lexicons], best first. Weights of a word in several add up. */
    fun recognize(path: List<KeyPoint>, lexicons: List<SwipeLexicon>, limit: Int): List<String> {
        if (path.size < 2) return emptyList()
        val swipe = trace(path)
        val ownKeys = keys.keys.filterTo(mutableSetOf()) { letter ->
            letter.plainLetter() != letter && swipe.comesWithin(OWN_KEY_DISTANCE, keys.getValue(letter))
        }
        val firstLetters = lettersNear(path.first(), ownKeys)
        val lastLetters = lettersNear(path.last(), ownKeys)

        val mismatches = HashMap<String, Float>()
        val weights = HashMap<String, Int>()
        for (lexicon in lexicons) for (first in firstLetters) for (last in lastLetters) {
            for ((word, weight) in lexicon.wordsBetween(first, last)) {
                val mismatch = mismatches.getOrPut(word) { mismatch(swipe, word, ownKeys) }
                if (mismatch != Float.MAX_VALUE) weights[word] = (weights[word] ?: 0) + weight
            }
        }
        return weights.keys
            .sortedBy { word -> mismatches.getValue(word) - WEIGHT_FACTOR * min(weights.getValue(word), MAX_WEIGHT) }
            .take(limit)
    }

    private fun lettersNear(point: KeyPoint, ownKeys: Set<Char>): Set<Char> =
        keys.entries.filter { (letter, center) ->
            (letter.plainLetter() == letter || letter in ownKeys) &&
                hypot(center.x - point.x, center.y - point.y) < MAX_END_DISTANCE
        }.mapTo(mutableSetOf()) { it.key.plainLetter() }

    private fun mismatch(swipe: Trace, word: String, ownKeys: Set<Char>): Float {
        val plain = mismatch(swipe, keysOf(word, emptySet()))
        if (word.none { it in ownKeys }) return plain
        return min(plain, mismatch(swipe, keysOf(word, ownKeys)))
    }

    /** The keys a finger passes to swipe [word], or null if the keyboard lacks one of its characters. */
    private fun keysOf(word: String, ownKeys: Set<Char>): List<KeyPoint>? {
        val result = ArrayList<KeyPoint>(word.length)
        for (letter in word) {
            val key = keys[if (letter in ownKeys) letter else letter.plainLetter()] ?: return null
            // A double letter does not move the finger.
            if (key != result.lastOrNull()) result.add(key)
        }
        return result
    }

    private fun mismatch(swipe: Trace, wordKeys: List<KeyPoint>?): Float {
        if (wordKeys == null || wordKeys.size < 2) return Float.MAX_VALUE
        val word = trace(wordKeys)
        if (word.length > swipe.length * MAX_LENGTH_RATIO + LENGTH_MARGIN ||
            swipe.length > word.length * MAX_LENGTH_RATIO + LENGTH_MARGIN
        ) return Float.MAX_VALUE

        val along = alignedDistance(swipe, word) / SAMPLES
        if (along > MAX_MISMATCH) return Float.MAX_VALUE
        val last = SAMPLES - 1
        val ends = squaredDistance(swipe, 0, word, 0) + squaredDistance(swipe, last, word, last)
        return along * PATH_FACTOR + ends * ENDS_FACTOR
    }

    /**
     * Sum of squared distances between the paths, with their points paired in the order that makes
     * it smallest (dynamic time warping).
     */
    private fun alignedDistance(a: Trace, b: Trace): Float {
        previousRow.fill(Float.MAX_VALUE)
        for (i in 0 until SAMPLES) {
            currentRow.fill(Float.MAX_VALUE)
            for (j in max(0, i - MAX_LEAD)..min(SAMPLES - 1, i + MAX_LEAD)) {
                val before = when {
                    i == 0 && j == 0 -> 0f
                    j == 0 -> previousRow[0]
                    else -> min(currentRow[j - 1], min(previousRow[j], previousRow[j - 1]))
                }
                currentRow[j] = before + squaredDistance(a, i, b, j)
            }
            previousRow = currentRow.also { currentRow = previousRow }
        }
        return previousRow[SAMPLES - 1]
    }

    private fun squaredDistance(a: Trace, i: Int, b: Trace, j: Int): Float {
        val dx = a.xs[i] - b.xs[j]
        val dy = a.ys[i] - b.ys[j]
        return dx * dx + dy * dy
    }

    private fun Trace.comesWithin(distance: Float, point: KeyPoint): Boolean =
        xs.indices.any { hypot(xs[it] - point.x, ys[it] - point.y) < distance }

    private fun trace(points: List<KeyPoint>): Trace {
        val travelled = FloatArray(points.size)
        for (i in 1 until points.size) {
            travelled[i] = travelled[i - 1] +
                hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
        }
        val length = travelled.last()
        val xs = FloatArray(SAMPLES)
        val ys = FloatArray(SAMPLES)
        var next = 1
        for (sample in 0 until SAMPLES) {
            val target = length * sample / (SAMPLES - 1)
            while (next < points.lastIndex && travelled[next] < target) next++
            val step = travelled[next] - travelled[next - 1]
            val fraction = if (step == 0f) 0f else ((target - travelled[next - 1]) / step).coerceIn(0f, 1f)
            val from = points[next - 1]
            val to = points[next]
            xs[sample] = from.x + (to.x - from.x) * fraction
            ys[sample] = from.y + (to.y - from.y) * fraction
        }
        return Trace(xs, ys, length)
    }
}

/** The letter this one derives from, which people type or swipe through in its place. */
fun Char.plainLetter(): Char = when (this) {
    'á' -> 'a'
    'ǵ' -> 'g'
    'ı' -> 'i'
    'ń' -> 'n'
    'ó' -> 'o'
    'ú' -> 'u'

    'ә' -> 'а'
    'ғ' -> 'г'
    'ё' -> 'е'
    'қ' -> 'к'
    'ң' -> 'н'
    'ө' -> 'о'
    'ў', 'ү' -> 'у'
    'ҳ' -> 'х'
    'ъ' -> 'ь'
    else -> this
}

fun String.plainLetters(): String = if (all { it.plainLetter() == it }) this else map { it.plainLetter() }.joinToString("")
