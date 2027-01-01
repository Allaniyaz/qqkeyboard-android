package com.shagalalab.qqkeyboard.keyboard.data

import android.content.Context
import com.shagalalab.qqkeyboard.keyboard.data.db.ShortcutDatabase
import com.shagalalab.qqkeyboard.keyboard.model.Shortcut
import com.shagalalab.qqkeyboard.keyboard.utils.WORD_SPLIT_REGEX
import com.shagalalab.qqkeyboard.keyboard.utils.kaaLowercase

class ShortcutRepository(context: Context) {

    private val db = ShortcutDatabase.getInstance(context)

    // Blocking — call from IO dispatcher
    fun shortcuts(): List<Shortcut> = db.shortcuts()

    // Blocking — call from IO dispatcher
    fun save(old: Shortcut?, key: String, text: String) = db.save(old, Shortcut(normalizeKey(key), text.trim()))

    // Blocking — call from IO dispatcher
    fun delete(shortcut: Shortcut) = db.delete(shortcut)

    companion object {
        /** Keys ignore case, so that one still works at the start of a sentence. */
        fun normalizeKey(key: String): String = key.trim().kaaLowercase()

        /** A key is looked up by the text since the last separator, so it cannot contain one. */
        fun isValidKey(key: String): Boolean = normalizeKey(key).let { it.isNotEmpty() && !WORD_SPLIT_REGEX.containsMatchIn(it) }
    }
}
