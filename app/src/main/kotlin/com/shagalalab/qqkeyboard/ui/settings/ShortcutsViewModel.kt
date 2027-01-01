package com.shagalalab.qqkeyboard.ui.settings

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shagalalab.qqkeyboard.keyboard.data.ShortcutRepository
import com.shagalalab.qqkeyboard.keyboard.model.Shortcut
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The dialog open on top of the shortcut list. */
sealed interface ShortcutsDialog {
    data object Add : ShortcutsDialog
    data class Edit(val shortcut: Shortcut) : ShortcutsDialog
    data class Delete(val shortcut: Shortcut) : ShortcutsDialog
}

class ShortcutsViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = ShortcutRepository(application)

    /** Null until the first load finishes, so that "empty" is not flashed while it runs. */
    var shortcuts by mutableStateOf<List<Shortcut>?>(null)
        private set

    var dialog by mutableStateOf<ShortcutsDialog?>(null)
        private set

    init {
        change {}
    }

    fun showDialog(target: ShortcutsDialog) {
        dialog = target
    }

    fun dismissDialog() {
        dialog = null
    }

    /** Whether [key] already belongs to a shortcut other than [current], the one being edited. */
    fun isTaken(key: String, current: Shortcut?): Boolean {
        val normalized = ShortcutRepository.normalizeKey(key)
        return normalized != current?.key && shortcuts.orEmpty().any { it.key == normalized }
    }

    fun save(old: Shortcut?, key: String, text: String) = change { repository.save(old, key, text) }

    fun delete(shortcut: Shortcut) = change { repository.delete(shortcut) }

    private fun change(action: () -> Unit) {
        dismissDialog()
        viewModelScope.launch {
            shortcuts = withContext(Dispatchers.IO) {
                action()
                repository.shortcuts()
            }
        }
    }
}
