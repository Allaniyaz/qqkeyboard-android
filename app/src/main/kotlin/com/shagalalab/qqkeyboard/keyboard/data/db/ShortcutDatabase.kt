package com.shagalalab.qqkeyboard.keyboard.data.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import com.shagalalab.qqkeyboard.keyboard.model.Shortcut

class ShortcutDatabase private constructor(context: Context) : SQLiteOpenHelper(context, "shortcuts.db", null, 1) {

    companion object {
        private const val TABLE = "shortcuts"

        @Volatile
        private var instance: ShortcutDatabase? = null

        /** Shared by the keyboard and the settings screen, for the same reason as [UserDictionary.getInstance]. */
        fun getInstance(context: Context): ShortcutDatabase = instance ?: synchronized(this) {
            instance ?: ShortcutDatabase(context.applicationContext).also { instance = it }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE $TABLE (shortcut TEXT PRIMARY KEY, full_text TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is the first release; nothing to migrate yet.
    }

    fun shortcuts(): List<Shortcut> {
        val result = mutableListOf<Shortcut>()
        readableDatabase.rawQuery("SELECT shortcut, full_text FROM $TABLE ORDER BY shortcut", null).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(Shortcut(cursor.getString(0), cursor.getString(1)))
            }
        }
        return result
    }

    /** Stores [shortcut], in place of [old] when an existing one is being edited. */
    fun save(old: Shortcut?, shortcut: Shortcut) = writableDatabase.transaction {
        old?.let { delete(TABLE, "shortcut = ?", arrayOf(it.key)) }
        val cv = ContentValues().apply {
            put("shortcut", shortcut.key)
            put("full_text", shortcut.text)
        }
        insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun delete(shortcut: Shortcut) {
        writableDatabase.delete(TABLE, "shortcut = ?", arrayOf(shortcut.key))
    }
}
