package com.shagalalab.qqkeyboard.keyboard.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.shagalalab.qqkeyboard.keyboard.utils.WordEnding
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

class SeedDictionary(context: Context) {

    private companion object {
        /**
         * Takes the prefix, and the prefix followed by [LAST_CHAR]. Unlike LIKE, which ignores case,
         * a range can use the index; the dictionary is too big to read through on every key press.
         */
        const val STARTS_WITH = "(word >= ? AND word < ?)"

        /** Sorts after every character that can occur in a word. */
        const val LAST_CHAR = '\uFFFF'
    }

    private val db: SQLiteDatabase?

    init {
        db = try {
            val dbFile = context.getDatabasePath("seed.db")
            // An update of the app may bring a newer dictionary, so the copy made by the previous
            // version has to be replaced.
            val installedAt = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            if (!dbFile.exists() || dbFile.lastModified() < installedAt) {
                dbFile.parentFile?.mkdirs()
                // Copied under another name first: an interrupted copy must not pass for a whole one.
                val partFile = File(dbFile.path + ".part")
                context.assets.open("seed.db").use { input ->
                    FileOutputStream(partFile).use { input.copyTo(it) }
                }
                if (!partFile.renameTo(dbFile)) throw IOException("Could not replace $dbFile")
            }
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
        } catch (e: Exception) {
            null // seed.db not yet generated — suggestions degrade gracefully
        }
    }

    /** All words in [script] with their frequencies. */
    fun words(script: String): List<Pair<String, Int>> {
        val database = db ?: return emptyList()
        val result = mutableListOf<Pair<String, Int>>()
        database.rawQuery("SELECT word, frequency FROM seed_words WHERE script = ?", arrayOf(script)).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursor.getString(0) to cursor.getInt(1))
            }
        }
        return result
    }

    /** What words in [script] end in when they are inflected. */
    fun endings(script: String): List<WordEnding> {
        val database = db ?: return emptyList()
        val result = mutableListOf<WordEnding>()
        try {
            database.rawQuery(
                "SELECT ending, after_back, frequency FROM endings WHERE script = ?",
                arrayOf(script)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(WordEnding(cursor.getString(0), cursor.getInt(1) == 1, cursor.getInt(2)))
                }
            }
        } catch (_: Exception) {
            // endings table absent in older seed.db — degrade gracefully
        }
        return result
    }

    fun query(prefix: String, script: String, limit: Int = 10): List<Pair<String, Int>> {
        val database = db ?: return emptyList()
        val result = mutableListOf<Pair<String, Int>>()
        database.rawQuery(
            """
            SELECT word, frequency FROM seed_words WHERE script = ? AND $STARTS_WITH
            ORDER BY frequency DESC, length(word) LIMIT ?
            """,
            arrayOf(script, prefix, prefix + LAST_CHAR, limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursor.getString(0) to cursor.getInt(1))
            }
        }
        return result
    }

    fun queryPrefixes(prefixes: List<String>, script: String, limit: Int = 10): List<Pair<String, Int>> {
        val database = db ?: return emptyList()
        if (prefixes.isEmpty()) return emptyList()
        val result = mutableListOf<Pair<String, Int>>()
        val conditions = prefixes.joinToString(" OR ") { "(script = ? AND $STARTS_WITH)" }
        val args = (prefixes.flatMap { listOf(script, it, it + LAST_CHAR) } + limit.toString()).toTypedArray()
        database.rawQuery(
            "SELECT word, frequency FROM seed_words WHERE $conditions ORDER BY frequency DESC, length(word) LIMIT ?",
            args
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursor.getString(0) to cursor.getInt(1))
            }
        }
        return result
    }

    fun queryBigrams(lastWord: String, script: String, limit: Int = 10): List<Pair<String, Int>> {
        val database = db ?: return emptyList()
        val result = mutableListOf<Pair<String, Int>>()
        try {
            database.rawQuery(
                "SELECT next_word, frequency FROM bigrams WHERE prefix = ? AND script = ? ORDER BY frequency DESC LIMIT ?",
                arrayOf(lastWord, script, limit.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(cursor.getString(0) to cursor.getInt(1))
                }
            }
        } catch (_: Exception) {
            // bigrams table absent in older seed.db — degrade gracefully
        }
        return result
    }
}
