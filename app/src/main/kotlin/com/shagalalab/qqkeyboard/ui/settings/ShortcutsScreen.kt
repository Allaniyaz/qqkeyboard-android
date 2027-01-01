package com.shagalalab.qqkeyboard.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shagalalab.qqkeyboard.R
import com.shagalalab.qqkeyboard.keyboard.data.ShortcutRepository
import com.shagalalab.qqkeyboard.keyboard.model.Shortcut

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShortcutsScreen(
    viewModel: ShortcutsViewModel,
    onBackClick: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_shortcuts)) },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            painter = painterResource(R.drawable.arrow_back_24px),
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = { viewModel.showDialog(ShortcutsDialog.Add) }) {
                Text(stringResource(R.string.shortcuts_add))
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { contentPadding ->
        ShortcutList(
            shortcuts = viewModel.shortcuts,
            onEditClick = { viewModel.showDialog(ShortcutsDialog.Edit(it)) },
            onDeleteClick = { viewModel.showDialog(ShortcutsDialog.Delete(it)) },
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
        )
    }

    when (val dialog = viewModel.dialog) {
        null -> {}
        is ShortcutsDialog.Add -> ShortcutDialog(
            title = stringResource(R.string.shortcuts_add),
            initial = null,
            viewModel = viewModel,
        )
        is ShortcutsDialog.Edit -> ShortcutDialog(
            title = stringResource(R.string.shortcuts_edit),
            initial = dialog.shortcut,
            viewModel = viewModel,
        )
        is ShortcutsDialog.Delete -> DeleteDialog(
            message = stringResource(R.string.shortcuts_delete_confirm, dialog.shortcut.key),
            onConfirm = { viewModel.delete(dialog.shortcut) },
            onDismiss = viewModel::dismissDialog,
        )
    }
}

@Composable
private fun ShortcutList(
    shortcuts: List<Shortcut>?,
    onEditClick: (Shortcut) -> Unit,
    onDeleteClick: (Shortcut) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (shortcuts == null) return
    if (shortcuts.isEmpty()) {
        Text(
            text = stringResource(R.string.shortcuts_empty),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = modifier.padding(32.dp),
        )
        return
    }
    // The bottom padding lets the last entry scroll clear of the "add" button.
    LazyColumn(modifier = modifier, contentPadding = PaddingValues(bottom = 88.dp)) {
        items(shortcuts, key = { it.key }) { shortcut ->
            ListItem(
                headlineContent = { Text(shortcut.key) },
                supportingContent = { Text(shortcut.text, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                trailingContent = {
                    IconButton(onClick = { onDeleteClick(shortcut) }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_trash),
                            contentDescription = stringResource(R.string.action_delete),
                        )
                    }
                },
                modifier = Modifier.clickable { onEditClick(shortcut) },
            )
        }
    }
}

/** Adds a shortcut, or edits [initial] when there is one. */
@Composable
private fun ShortcutDialog(
    title: String,
    initial: Shortcut?,
    viewModel: ShortcutsViewModel,
) {
    var keyValue by rememberTextFieldValue(initial?.key.orEmpty())
    var textValue by rememberTextFieldValue(initial?.text.orEmpty())
    val key = keyValue.text
    val text = textValue.text
    val isKeyValid = ShortcutRepository.isValidKey(key)
    val isKeyTaken = viewModel.isTaken(key, current = initial)
    val isChanged = key != initial?.key || text != initial.text
    val focusRequester = remember { FocusRequester() }

    AlertDialog(
        onDismissRequest = viewModel::dismissDialog,
        title = { Text(title) },
        text = {
            NoLearningInput {
                // Scrolls because the keyboard leaves little room for two fields in landscape.
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = keyValue,
                        onValueChange = { keyValue = it },
                        label = { Text(stringResource(R.string.shortcuts_key)) },
                        singleLine = true,
                        isError = isKeyTaken || (key.isNotBlank() && !isKeyValid),
                        supportingText = {
                            Text(stringResource(if (isKeyTaken) R.string.shortcuts_key_taken else R.string.shortcuts_key_rules))
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                    )
                    OutlinedTextField(
                        value = textValue,
                        onValueChange = { textValue = it },
                        label = { Text(stringResource(R.string.shortcuts_text)) },
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
        },
        confirmButton = {
            TextButton(
                onClick = { viewModel.save(initial, key, text) },
                enabled = isKeyValid && !isKeyTaken && text.isNotBlank() && isChanged,
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = viewModel::dismissDialog) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
