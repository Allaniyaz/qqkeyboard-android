package com.shagalalab.qqkeyboard.keyboard.viewmodel

import android.content.Context
import android.text.InputType
import android.text.TextUtils
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shagalalab.qqkeyboard.keyboard.data.ClipboardRepository
import com.shagalalab.qqkeyboard.keyboard.data.ShortcutRepository
import com.shagalalab.qqkeyboard.keyboard.data.SuggestionRepository
import com.shagalalab.qqkeyboard.keyboard.feedback.FeedbackManager
import com.shagalalab.qqkeyboard.keyboard.model.ClipItem
import com.shagalalab.qqkeyboard.keyboard.model.KeyboardHeight
import com.shagalalab.qqkeyboard.keyboard.model.KeyboardLayout
import com.shagalalab.qqkeyboard.keyboard.model.KeyboardPanel
import com.shagalalab.qqkeyboard.keyboard.model.KeyboardState
import com.shagalalab.qqkeyboard.keyboard.model.ShiftState
import com.shagalalab.qqkeyboard.keyboard.model.TopRowMode
import com.shagalalab.qqkeyboard.keyboard.preferences.KeyboardPreferences
import com.shagalalab.qqkeyboard.keyboard.theme.KeyboardThemes
import com.shagalalab.qqkeyboard.keyboard.utils.DiacriticRestorer
import com.shagalalab.qqkeyboard.keyboard.utils.EmojiUtils
import com.shagalalab.qqkeyboard.keyboard.utils.KeyPoint
import com.shagalalab.qqkeyboard.keyboard.utils.WORD_SPLIT_REGEX
import com.shagalalab.qqkeyboard.keyboard.utils.detectScript
import com.shagalalab.qqkeyboard.keyboard.utils.kaaLowercase
import com.shagalalab.qqkeyboard.keyboard.utils.kaaUppercase
import com.shagalalab.qqkeyboard.keyboard.utils.withShift
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class KeyboardViewModel : ViewModel() {

    private var preferences: KeyboardPreferences? = null
    private var feedbackManager: FeedbackManager? = null
    private var repository: SuggestionRepository? = null
    private var clipboardRepository: ClipboardRepository? = null

    var keyboardState by mutableStateOf(KeyboardState())
        private set

    var recentEmojis by mutableStateOf<List<String>>(emptyList())
        private set

    var clips by mutableStateOf<List<ClipItem>>(emptyList())
        private set

    var currentImeAction by mutableStateOf<Int?>(null)
        private set

    var currentTheme by mutableStateOf(KeyboardThemes.SystemAuto)
        private set

    private var topRowMode by mutableStateOf(TopRowMode.EXTRA_LETTERS)

    var keyboardHeight by mutableStateOf(KeyboardHeight.DEFAULT)
        private set

    var keyBorderEnabled by mutableStateOf(true)
        private set

    var suggestionStripEnabled by mutableStateOf(true)
        private set

    private var swipeTypingEnabled by mutableStateOf(true)
    private var keyPreviewEnabled by mutableStateOf(true)
    private var restoreDiacriticsEnabled = true

    var isPasswordField by mutableStateOf(false)
        private set

    var bottomRowCommaKey by mutableStateOf(",")
        private set

    var suggestions by mutableStateOf<List<String>>(emptyList())
        private set

    private var currentWordForSuggestions by mutableStateOf("")

    val suggestionShiftState: ShiftState
        get() = shiftStateForWord(currentWordForSuggestions)

    /**
     * True while the focused field forces a special-purpose layout — a password field, or one of
     * the numeric/phone pads. These layouts replace the suggestion strip entirely.
     */
    val isSpecialLayout: Boolean
        get() = isPasswordField || keyboardState.layout in SPECIAL_LAYOUTS

    /**
     * Whether a pressed key shows its letter above the finger. Never for passwords, where someone
     * could read it over the user's shoulder, and not on number pads, whose keys are wide enough
     * to see past the finger.
     */
    val showsKeyPreview: Boolean
        get() = keyPreviewEnabled && !isSpecialLayout

    /** The chosen top row. Passwords mix letters with digits, so their fields always have the digits. */
    val visibleTopRowMode: TopRowMode
        get() = if (isPasswordField && topRowMode == TopRowMode.EXTRA_LETTERS) {
            TopRowMode.NUMBERS_AND_LETTERS
        } else {
            topRowMode
        }

    /** Whether words can be typed by sliding a finger over the letters. */
    val canSwipe: Boolean
        get() = swipeTypingEnabled && !isPasswordField && currentScript() != null

    /**
     * The clipboard is reached from the suggestion strip, so it goes away with the strip: no
     * button to open it, and nothing recorded while it is unreachable.
     */
    val clipboardEnabled: Boolean
        get() = suggestionStripEnabled && !isSpecialLayout

    /**
     * True while the focused field holds something secret: a password, a PIN, or anything typed in
     * an incognito window.
     */
    private val isPrivateField: Boolean
        get() = isPasswordField || !isSuggestionsAllowed()

    /**
     * Copy time of a clip recorded while the keyboard was hidden. It counts as harmless only once
     * the keyboard has opened in an ordinary field; see [onClipboardChanged].
     */
    private var unconfirmedClipTime: Long? = null

    /** Text copied a moment ago, which the strip offers to paste until something else is typed. */
    var offeredClip by mutableStateOf<ClipItem?>(null)
        private set

    private var clipOfferEnabled = true

    /** Copy time of the clip that the user typed past in this field. Another field offers it again. */
    private var passedOverClipTime: Long? = null

    /** Copy time of the clip pasted last, which is not offered any more. */
    private var pastedClipTime: Long? = null

    private var inputConnection: InputConnection? = null
    private var editorInfo: EditorInfo? = null

    /** Set by the service; invoked to open the system input-method (keyboard) picker. */
    var onShowInputMethodPicker: (() -> Unit)? = null

    private var lastShiftTapTime: Long = 0L
    private var suggestionJob: Job? = null
    private var lastCommittedWord: String = ""
    private var lastCommittedChar: String = ""

    /** The punctuation typed last, together with the space that was added to it automatically. */
    private var lastAutoSpaced: String? = null

    /** Whether the word before the punctuation at the cursor was learned before the punctuation was typed. */
    private var isMarkedWordLearned = false

    private var shortcuts: Map<String, String> = emptyMap()

    /** What the last key press put in place of the text before it, which backspace can still take back. */
    private var lastReplacement: Replacement? = null

    /**
     * @property respelledWord the word as it was typed, if only its special letters were restored
     */
    private data class Replacement(val typed: String, val inserted: String, val respelledWord: String? = null)

    /** The last word of the last expanded shortcut: the user has chosen its spelling already. */
    private var expandedWord: String? = null

    private var diacriticRestorers: Map<String, DiacriticRestorer> = emptyMap()

    /** The respelling that backspace has just taken back. Typing on means that the word was right. */
    private var undoneRespelling: Replacement? = null

    private var swipeJob: Job? = null

    /**
     * The word typed by the last swipe, for as long as the strip offers its alternatives: picking
     * one of them, or backspace, still replaces the whole word.
     */
    private var lastSwipe: SwipedWord? = null

    private data class SwipedWord(
        val word: String,
        val script: String,
        val spaceBefore: String,
        val previousWord: String,
    ) {
        val inserted = "$word "
    }

    companion object {
        private const val DOUBLE_TAP_DELAY_MS = 300L
        private const val SUGGESTION_DEBOUNCE_MS = 100L
        private const val SENTENCE_CONTEXT_LENGTH = 50
        private const val WORD_CONTEXT_LENGTH = 100

        /** How long copied text is offered in the strip. The clipboard panel keeps it for longer. */
        private const val CLIP_OFFER_MS = 5 * 60 * 1000L

        /** The keys that leave the text as it is. */
        private val MODE_KEYS = setOf("SHIFT", "LAYOUT_SWITCH", "123", "ABC", "EMOJI", "€~\\")

        /**
         * A word that a space would finish, and the punctuation after it. What comes before tells
         * words from parts of addresses such as "user@site.uz"; "5-" is for numbers with an ending.
         */
        private val FINISHED_WORD = Regex("""(?:^|[\s(\["«„“—–]|\d-)(\p{L}+(?:-\p{L}+)*)([.,!?;:…)\]»”"]*)$""")

        /** What a word can follow, unlike the "@" and "." in the middle of an address. */
        private val OPENING_PUNCTUATION = setOf('(', '[', '"', '«', '„', '“', '—', '–')
        private val PUNCTUATION_BEFORE_SPACE = setOf(",", ".", "?", "!", "…", ";", ":", "»", "”", ")")
        private val PUNCTUATION_AUTO_SPACE = PUNCTUATION_BEFORE_SPACE + setOf("—")
        private val SENTENCE_ENDS = setOf('.', '!', '?', '…', '\n')
        private val SUBMIT_ACTIONS = setOf(
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_NEXT,
            EditorInfo.IME_ACTION_PREVIOUS,
            EditorInfo.IME_ACTION_DONE,
        )
        private val SPECIAL_LAYOUTS = setOf(
            KeyboardLayout.NUMBER_PAD,
            KeyboardLayout.NUMBER_PASSWORD,
            KeyboardLayout.PHONE
        )
        private val ADDRESS_VARIATIONS = setOf(
            InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
        )
        private val DEFAULT_SUGGESTIONS_LATIN = listOf("men", "sálem", "sen")
        private val DEFAULT_SUGGESTIONS_CYRILLIC = listOf("мен", "сәлем", "сен")

        /** Punctuation that no full stop can follow, so a double space stays one. */
        private val MARK_AND_SPACE = Regex("""[.!?…,;:—–]\s+$""")
    }

    fun initialize(context: Context) {
        if (preferences == null) {
            val prefs = KeyboardPreferences(context)
            preferences = prefs
            feedbackManager = FeedbackManager(context, prefs)
            recentEmojis = prefs.recentEmojis
            viewModelScope.launch(Dispatchers.IO) {
                repository = SuggestionRepository(context.applicationContext)
                // On the main thread the startup layout is known: it is set below.
                withContext(Dispatchers.Main) { prepareDictionary() }
            }
            // Available at once, as the clipboard is read right after this.
            val clipboard = ClipboardRepository(context.applicationContext)
            clipboardRepository = clipboard
            // Purging here clears whatever expired while the keyboard was closed.
            viewModelScope.launch(Dispatchers.IO) { clipboard.purge() }
        }
        preferences?.let { prefs ->
            feedbackManager?.refreshSettings(prefs)
            keyboardState = keyboardState.copy(layout = prefs.startupLayout, panel = KeyboardPanel.NONE)
            currentTheme = KeyboardThemes.getByName(prefs.selectedTheme)
            topRowMode = prefs.topRowMode
            keyboardHeight = prefs.keyboardHeight
            keyBorderEnabled = prefs.keyBorderEnabled
            keyPreviewEnabled = prefs.keyPreviewEnabled
            suggestionStripEnabled = prefs.suggestionStripEnabled
            swipeTypingEnabled = prefs.swipeTypingEnabled
            restoreDiacriticsEnabled = prefs.restoreDiacriticsEnabled
            clipOfferEnabled = prefs.clipOfferEnabled
        }
        // Loaded every time the keyboard opens, to pick up edits made in the settings.
        viewModelScope.launch {
            shortcuts = withContext(Dispatchers.IO) {
                ShortcutRepository(context).shortcuts().associate { it.key to it.text }
            }
        }
        prepareDictionary()
    }

    fun setInputConnection(connection: InputConnection?) {
        inputConnection = connection
        if (connection == null) {
            acceptSwipe()
            suggestions = emptyList()
            lastCommittedWord = ""
            lastCommittedChar = ""
            lastReplacement = null
            undoneRespelling = null
            lastAutoSpaced = null
            isMarkedWordLearned = false
            expandedWord = null
            offeredClip = null
            passedOverClipTime = null
        }
    }

    fun setEditorInfo(info: EditorInfo?) {
        editorInfo = info
        val newImeAction = info?.let { it.imeOptions and (EditorInfo.IME_MASK_ACTION or EditorInfo.IME_FLAG_NO_ENTER_ACTION) }
        currentImeAction = newImeAction

        if (info == null) {
            isPasswordField = false
            bottomRowCommaKey = ","
        } else {
            val inputClass = info.inputType and InputType.TYPE_MASK_CLASS
            val inputVariation = info.inputType and InputType.TYPE_MASK_VARIATION
            // A variation only has meaning within its class: the value for "password" in number
            // fields is the one for "web address" in text fields.
            isPasswordField = when (inputClass) {
                InputType.TYPE_CLASS_TEXT -> inputVariation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    inputVariation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    inputVariation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                InputType.TYPE_CLASS_NUMBER -> inputVariation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
            bottomRowCommaKey = when (inputVariation) {
                InputType.TYPE_TEXT_VARIATION_URI -> "/"
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> "@"
                else -> ","
            }
            if (inputVariation == InputType.TYPE_TEXT_VARIATION_URI ||
                inputVariation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                inputVariation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
            ) {
                keyboardState = keyboardState.switchToLayout(KeyboardLayout.LATIN)
            }
            val specialLayout = when (inputClass) {
                InputType.TYPE_CLASS_PHONE -> KeyboardLayout.PHONE
                InputType.TYPE_CLASS_NUMBER -> when (inputVariation) {
                    InputType.TYPE_NUMBER_VARIATION_PASSWORD -> KeyboardLayout.NUMBER_PASSWORD
                    else -> KeyboardLayout.NUMBER_PAD
                }
                else -> null
            }
            if (specialLayout != null) {
                keyboardState = keyboardState.switchToLayout(specialLayout)
            } else if (keyboardState.layout in SPECIAL_LAYOUTS) {
                val lastLayout = preferences?.lastUsedLayout ?: KeyboardLayout.LATIN
                keyboardState = keyboardState.switchToLayout(lastLayout)
            }
        }
        updateShiftForCursor()
        if (!isSuggestionsAllowed()) suggestions = emptyList() else updateSuggestions()
    }

    fun onKeyPressed(key: String) {
        val previousReplacement = lastReplacement
        val undone = undoneRespelling
        undoneRespelling = null
        val autoSpaced = lastAutoSpaced
        if (key !in MODE_KEYS) {
            lastReplacement = null
            lastAutoSpaced = null
            passOverClip()
        }
        inputConnection?.let { ic ->
            if (undone?.respelledWord != null && key != "BACKSPACE" && ic.isPrecededBy(undone.typed)) {
                keepSpelling(undone.respelledWord)
            }
            when (key) {
                "BACKSPACE" -> {
                    val swipe = lastSwipe
                    lastSwipe = null
                    val selectedText = ic.getSelectedText(0)
                    if (selectedText != null && selectedText.isNotEmpty()) {
                        ic.commitText("", 1)
                    } else if (swipe != null && ic.isPrecededBy(swipe.spaceBefore + swipe.inserted)) {
                        ic.deleteSurroundingText(swipe.spaceBefore.length + swipe.inserted.length, 0)
                        lastCommittedWord = swipe.previousWord
                    } else if (previousReplacement == null || !undoReplacement(ic, previousReplacement)) {
                        val textBefore = ic.getTextBeforeCursor(20, 0)?.toString()
                        val deleteLength = EmojiUtils.getGraphemeClusterLength(textBefore)
                        if (deleteLength > 0) {
                            ic.deleteSurroundingText(deleteLength, 0)
                        }
                    }
                    feedbackManager?.playBackspaceFeedback()
                    lastCommittedChar = ""
                    updateShiftForCursor()
                    updateSuggestions()
                }
                "ENTER" -> {
                    acceptSwipe()
                    val action = enterAction()
                    val ending = if (action == null) "\n" else ""
                    val isExpanded = isMessage(action) && expandFinishedShortcut(ic, ending)
                    if (!isExpanded) {
                        if (isMessage(action)) lastReplacement = restoreDiacritics(ic, ending)
                        finishWord(ic)
                    }
                    if (action != null) {
                        ic.performEditorAction(action)
                    } else {
                        if (!isExpanded) ic.commitText(ending, 1)
                        updateShiftForCursor()
                    }
                    feedbackManager?.playReturnFeedback()
                    lastCommittedWord = ""
                    lastCommittedChar = "\n"
                    suggestionJob?.cancel()
                    suggestions = emptyList()
                }
                "SPACE" -> {
                    val swipe = lastSwipe
                    if (swipe != null && ic.isPrecededBy(swipe.inserted)) {
                        // The swipe has typed this space already.
                        feedbackManager?.playSpacebarFeedback()
                        updateSuggestions()
                        return
                    }
                    if (autoSpaced != null && ic.isPrecededBy(autoSpaced)) {
                        // Pressed out of habit: the space is there already.
                        lastReplacement = previousReplacement
                        feedbackManager?.playSpacebarFeedback()
                        return
                    }
                    if (expandShortcut(ic, getCurrentWord(), ending = " ")) {
                        feedbackManager?.playSpacebarFeedback()
                        return
                    }
                    lastReplacement = restoreDiacritics(ic, ending = " ")
                    val isWordFinished = finishWord(ic)
                    if ((preferences?.doubleSpacePeriodEnabled ?: true) && hasJustTypedSpace(ic) &&
                        lastReplacement == null
                    ) {
                        val contextBefore = ic.getTextBeforeCursor(30, 0)?.toString() ?: ""
                        if (MARK_AND_SPACE.containsMatchIn(contextBefore)) {
                            ic.commitText(" ", 1)
                        } else {
                            ic.beginBatchEdit()
                            ic.deleteSurroundingText(1, 0)
                            ic.commitText(". ", 1)
                            ic.endBatchEdit()
                        }
                        updateShiftForCursor()
                    } else {
                        ic.commitText(" ", 1)
                        updateShiftForCursor()
                    }
                    feedbackManager?.playSpacebarFeedback()
                    lastCommittedChar = " "
                    if (isWordFinished) {
                        updateSuggestions()
                    } else {
                        acceptSwipe()
                        suggestions = emptyList()
                    }
                }
                "SHIFT" -> {
                    val currentTime = System.currentTimeMillis()
                    val timeSinceLast = currentTime - lastShiftTapTime

                    if (timeSinceLast <= DOUBLE_TAP_DELAY_MS && lastShiftTapTime != 0L) {
                        keyboardState = keyboardState.doubleTapShift()
                        lastShiftTapTime = 0L
                    } else {
                        toggleShift()
                        lastShiftTapTime = currentTime
                    }
                    feedbackManager?.playKeyPressFeedback()
                }
                "LAYOUT_SWITCH" -> {
                    switchLanguage()
                    prepareDictionary()
                    feedbackManager?.playKeyPressFeedback()
                    updateSuggestions()
                }
                "123" -> {
                    switchToLayout(KeyboardLayout.NUMERIC)
                    feedbackManager?.playKeyPressFeedback()
                }
                "ABC" -> {
                    switchToLastLanguage()
                    prepareDictionary()
                    feedbackManager?.playKeyPressFeedback()
                    updateSuggestions()
                }
                "EMOJI" -> {
                    toggleEmoji()
                    feedbackManager?.playKeyPressFeedback()
                }
                "€~\\" -> {
                    switchToLayout(KeyboardLayout.SYMBOLIC)
                    feedbackManager?.playKeyPressFeedback()
                }
                else -> {
                    val textToCommit = if (keyboardState.shouldShowUpperCase) {
                        key.kaaUppercase()
                    } else {
                        key.kaaLowercase()
                    }
                    val removeSpace = (preferences?.autoRemoveSpaceBeforePunctuation ?: true) &&
                        textToCommit in PUNCTUATION_BEFORE_SPACE && hasJustTypedSpace(ic)
                    val addSpace = (preferences?.autoSpaceAfterPunctuation ?: false) &&
                        textToCommit in PUNCTUATION_AUTO_SPACE
                    val committedText = if (addSpace) "$textToCommit " else textToCommit
                    if (addSpace) lastAutoSpaced = committedText
                    // With a space right before, the word has been through this already.
                    if (!removeSpace && textToCommit in PUNCTUATION_BEFORE_SPACE && expandFinishedShortcut(ic, committedText)) {
                        feedbackManager?.playKeyPressFeedback()
                        return
                    }
                    if (addSpace && !removeSpace) {
                        lastReplacement = restoreDiacritics(ic, ending = committedText)
                        finishWord(ic)
                    }
                    if (addSpace && textToCommit.single() in SENTENCE_ENDS) lastCommittedWord = ""
                    isMarkedWordLearned = textToCommit in PUNCTUATION_BEFORE_SPACE && (removeSpace || isMarkedWordLearned)
                    ic.beginBatchEdit()
                    if (removeSpace) ic.deleteSurroundingText(1, 0)
                    ic.commitText(committedText, 1)
                    ic.endBatchEdit()
                    lastCommittedChar = if (addSpace) " " else textToCommit
                    feedbackManager?.playKeyPressFeedback()

                    if (isEmoji(key)) {
                        addRecentEmoji(key)
                    }

                    keyboardState = keyboardState.resetShift()
                    updateShiftForCursor()
                    updateSuggestions()
                }
            }
        }
    }

    /**
     * Whether the last thing typed is the space before the cursor. The cursor may have been moved
     * since, by a tap in the text.
     */
    private fun hasJustTypedSpace(ic: InputConnection): Boolean = lastCommittedChar == " " && ic.isPrecededBy(" ")

    /** What Enter does in this field, or null if it starts a new line. */
    private fun enterAction(): Int? {
        val options = editorInfo?.imeOptions ?: return null
        return (options and (EditorInfo.IME_MASK_ACTION or EditorInfo.IME_FLAG_NO_ENTER_ACTION))
            .takeIf { it in SUBMIT_ACTIONS }
    }

    /**
     * Whether Enter, performing [action], ends a piece of writing, whose last word is then corrected
     * as by a space. What the other actions submit is as often a login or a search query, and it is
     * gone before the user can see that it was changed.
     */
    private fun isMessage(action: Int?): Boolean {
        val inputType = editorInfo?.inputType ?: return false
        return inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            (action == null || action == EditorInfo.IME_ACTION_SEND)
    }

    /**
     * Expands the shortcut before the cursor, which [ending] is about to finish, as in "as!". Unlike
     * a space, a full stop can also be part of an address, where nothing should be expanded.
     */
    private fun expandFinishedShortcut(ic: InputConnection, ending: String): Boolean {
        if (isAddressField() || !isAtWordEnd(ic)) return false
        val typed = getCurrentWord()
        val textBefore = ic.getTextBeforeCursor(typed.length + 1, 0) ?: return false
        val charBefore = textBefore.dropLast(typed.length).lastOrNull()
        if (charBefore != null && !charBefore.isWhitespace() && charBefore !in OPENING_PUNCTUATION) return false
        return expandShortcut(ic, typed, ending)
    }

    /**
     * Replaces [typed] with the full text and [ending] if it is a shortcut; returns whether it was.
     */
    private fun expandShortcut(ic: InputConnection, typed: String, ending: String): Boolean {
        if (!isSuggestionsAllowed()) return false
        val text = shortcuts[typed.kaaLowercase()] ?: return false
        val expansion = Replacement(typed = typed + ending, inserted = text + ending)
        ic.beginBatchEdit()
        ic.deleteSurroundingText(typed.length, 0)
        ic.commitText(expansion.inserted, 1)
        ic.endBatchEdit()
        lastReplacement = expansion
        expandedWord = FINISHED_WORD.find(text)?.groupValues?.get(1)
        // Neither the shortcut nor its text says anything about which words follow each other.
        lastCommittedWord = ""
        lastCommittedChar = ending.takeLast(1)
        updateShiftForCursor()
        updateSuggestions()
        return true
    }

    /**
     * Restores the special letters of the word before the cursor, which [ending] is about to
     * finish. Returns what backspace has to take back once [ending] is there, or null if the word
     * was left as it is.
     */
    private fun restoreDiacritics(ic: InputConnection, ending: String): Replacement? {
        if (!isCorrectionAllowed() || !isAtWordEnd(ic)) return null
        val textBefore = ic.getTextBeforeCursor(WORD_CONTEXT_LENGTH, 0) ?: return null
        val (word, punctuation) = FINISHED_WORD.find(textBefore)?.destructured ?: return null
        if (word == expandedWord) return null
        val restored = diacriticRestorers[word.detectScript()]?.restore(word) ?: return null

        ic.beginBatchEdit()
        ic.deleteSurroundingText(word.length + punctuation.length, 0)
        ic.commitText(restored + punctuation, 1)
        ic.endBatchEdit()
        return Replacement(
            typed = word + punctuation + ending,
            inserted = restored + punctuation + ending,
            respelledWord = word,
        )
    }

    /**
     * Learns the word that has just been finished, which punctuation may follow already, and keeps
     * it for predicting the next one. Returns whether there was a word.
     */
    private fun finishWord(ic: InputConnection): Boolean {
        val isLearned = isMarkedWordLearned
        isMarkedWordLearned = false
        val word = getCurrentWord()
        if (word.isNotEmpty()) {
            learnCurrentWord(word)
            lastCommittedWord = word
            return true
        }
        val textBefore = ic.getTextBeforeCursor(WORD_CONTEXT_LENGTH, 0) ?: return false
        val (markedWord, marks) = FINISHED_WORD.find(textBefore)?.destructured ?: return false
        val isExpansion = markedWord == expandedWord
        if (!isLearned && !isExpansion) learnCurrentWord(markedWord)
        lastCommittedWord = if (isExpansion || marks.any { it in SENTENCE_ENDS }) "" else markedWord
        return true
    }

    /** Whether the cursor follows a whole word. A selection is about to be replaced. */
    private fun isAtWordEnd(ic: InputConnection): Boolean = ic.getSelectedText(0).isNullOrEmpty() &&
        ic.getTextAfterCursor(1, 0)?.firstOrNull()?.isLetterOrDigit() != true

    /**
     * Puts back what was typed before [replacement], unless the text has changed since. The space
     * stays, otherwise pressing it again would only make the same replacement once more.
     */
    private fun undoReplacement(ic: InputConnection, replacement: Replacement): Boolean {
        val length = replacement.inserted.length
        if (!ic.isPrecededBy(replacement.inserted)) return false
        ic.beginBatchEdit()
        ic.deleteSurroundingText(length, 0)
        ic.commitText(replacement.typed, 1)
        ic.endBatchEdit()
        if (replacement.respelledWord != null) {
            undoneRespelling = replacement
            lastCommittedWord = if (replacement.typed.any { it in SENTENCE_ENDS }) "" else replacement.respelledWord
        }
        return true
    }

    /** Adds [word] to the user's own words, so that its letters are not changed again. */
    private fun keepSpelling(word: String) {
        val script = word.detectScript() ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repository?.keepSpelling(word, script) }
            loadDiacriticRestorer(script)
        }
    }

    private suspend fun loadDiacriticRestorer(script: String) {
        val restorer = withContext(Dispatchers.IO) { repository?.diacriticRestorer(script) } ?: return
        diacriticRestorers += script to restorer
    }

    /** Moves the cursor by [steps] characters, to the left if negative. */
    fun onCursorMove(steps: Int) {
        val ic = inputConnection ?: return
        val field = ic.getExtractedText(ExtractedTextRequest(), 0) ?: return
        val text = field.text?.toString() ?: return
        val start = minOf(field.selectionStart, field.selectionEnd)
        val end = maxOf(field.selectionStart, field.selectionEnd)
        if (start < 0 || end > text.length) return

        val target = if (steps < 0) {
            start - EmojiUtils.getCharactersLength(text.substring(0, start), steps)
        } else {
            end + EmojiUtils.getCharactersLength(text.substring(end), steps)
        }
        if (target == start && target == end) return
        ic.setSelection(field.startOffset + target, field.startOffset + target)
        feedbackManager?.playKeyPressVibration()

        // What was typed last is no longer what precedes the cursor.
        acceptSwipe()
        lastReplacement = null
        undoneRespelling = null
        lastAutoSpaced = null
        isMarkedWordLearned = false
        lastCommittedWord = ""
        lastCommittedChar = ""
        suggestionJob?.cancel()
        suggestions = emptyList()
        updateShiftForCursor()
    }

    fun onSuggestionSelected(suggestion: String) {
        inputConnection?.let { ic ->
            val swipe = lastSwipe?.takeIf { ic.isPrecededBy(it.inserted) }
            lastSwipe = null
            if (swipe != null) lastCommittedWord = swipe.previousWord
            val replacedText = swipe?.inserted ?: getCurrentWord()
            ic.beginBatchEdit()
            if (replacedText.isNotEmpty()) {
                ic.deleteSurroundingText(replacedText.length, 0)
            }
            ic.commitText("$suggestion ", 1)
            ic.endBatchEdit()
            lastCommittedChar = " "
            feedbackManager?.playKeyPressFeedback()

            val suggestionLower = suggestion.kaaLowercase()
            val prev = lastCommittedWord
            val script = currentScript()
            if (prev.isNotEmpty() && script != null && isLearningAllowed()) {
                viewModelScope.launch(Dispatchers.IO) {
                    repository?.learnWord(suggestionLower, script)
                    repository?.learnBigram(prev, suggestionLower, script)
                }
            }

            lastCommittedWord = suggestionLower
            updateShiftForCursor()
            updateSuggestions()
        }
    }

    /** Reads what the first swipe or space would otherwise have to wait for. */
    private fun prepareDictionary() {
        val script = currentScript() ?: return
        if (restoreDiacriticsEnabled) viewModelScope.launch { loadDiacriticRestorer(script) }
        if (canSwipe) viewModelScope.launch(Dispatchers.IO) { repository?.prepareForSwiping(script) }
    }

    /**
     * Types the word that a finger sliding along [path] over the letter [keys] most likely meant,
     * and offers the next best ones in the strip.
     */
    fun onWordSwiped(path: List<KeyPoint>, keys: Map<Char, KeyPoint>) {
        val ic = inputConnection ?: return
        val script = currentScript() ?: return
        val previousJob = swipeJob
        swipeJob = viewModelScope.launch {
            previousJob?.join()
            val words = withContext(Dispatchers.IO) { repository?.getSwipedWords(path, keys, script) }.orEmpty()
            if (words.isNotEmpty() && inputConnection === ic) typeSwipedWord(ic, words, script)
        }
    }

    private fun typeSwipedWord(ic: InputConnection, words: List<String>, script: String) {
        passOverClip()
        acceptSwipe()
        lastReplacement = null

        // A word swiped right after another one, or after punctuation, needs a space in between.
        val charBefore = ic.getTextBeforeCursor(1, 0)?.lastOrNull()
        val needsSpace = charBefore != null &&
            (charBefore.isLetterOrDigit() || charBefore.toString() in PUNCTUATION_BEFORE_SPACE)
        if (needsSpace && !finishWord(ic)) lastCommittedWord = ""

        val word = words.first()
        // The shift key was set for the text as it stands. With a space added to "jol.", a new
        // sentence begins.
        val shiftState = if (needsSpace && keyboardState.shiftState == ShiftState.OFF && ic.startsSentenceAfterSpace()) {
            ShiftState.ON
        } else {
            keyboardState.shiftState
        }
        val swipe = SwipedWord(
            word = word.withShift(shiftState),
            script = script,
            spaceBefore = if (needsSpace) " " else "",
            previousWord = lastCommittedWord,
        )
        ic.commitText(swipe.spaceBefore + swipe.inserted, 1)
        feedbackManager?.playKeyPressFeedback()
        lastSwipe = swipe
        lastCommittedWord = word
        lastCommittedChar = " "
        keyboardState = keyboardState.resetShift()
        updateShiftForCursor()

        suggestionJob?.cancel()
        currentWordForSuggestions = swipe.word
        suggestions = words.drop(1)
    }

    private fun InputConnection.startsSentenceAfterSpace(): Boolean {
        if (!(preferences?.autoCapEnabled ?: true)) return false
        val text = "${getTextBeforeCursor(SENTENCE_CONTEXT_LENGTH, 0) ?: return false} "
        return TextUtils.getCapsMode(text, text.length, editorInfo?.inputType ?: 0) != 0
    }

    /**
     * Learns the word of the last swipe. Carrying on typing shows that it was the right one; until
     * then it may be a wrong guess that should not be remembered.
     */
    private fun acceptSwipe() {
        // The layout may have been switched since.
        lastSwipe?.let { learnCurrentWord(it.word, it.previousWord, it.script) }
        lastSwipe = null
    }

    private fun InputConnection.isPrecededBy(text: String): Boolean =
        getTextBeforeCursor(text.length, 0)?.toString() == text

    fun onBackspaceRepeat() {
        passOverClip()
        lastSwipe = null
        inputConnection?.let { ic ->
            val selectedText = ic.getSelectedText(0)
            if (selectedText != null && selectedText.isNotEmpty()) {
                ic.commitText("", 1)
            } else {
                val textBefore = ic.getTextBeforeCursor(20, 0)?.toString()
                val deleteLength = EmojiUtils.getGraphemeClusterLength(textBefore)
                if (deleteLength > 0) {
                    ic.deleteSurroundingText(deleteLength, 0)
                    // Only update shift state when we've deleted everything
                    val textAfter = ic.getTextBeforeCursor(1, 0)?.toString()
                    if (textAfter.isNullOrEmpty()) {
                        updateShiftForCursor()
                    }
                }
            }
        }
    }

    fun onShiftLongPress() {
        keyboardState = keyboardState.doubleTapShift()
    }

    fun onBackspaceLongPress() {
    }

    fun onSpaceLongPress() {
        onShowInputMethodPicker?.invoke()
    }

    /** The highlight moved to another alternate in the long-press picker — vibrate only, since
     * a key press sound on every crossing would be noisy. */
    fun onAlternateHighlight() {
        feedbackManager?.playKeyPressVibration()
    }

    /**
     * Records text that has just appeared on the system clipboard.
     *
     * The service has already filtered on what it can see of the clip itself (text type, not marked
     * sensitive); what is checked here is the context we are pasting into — a field that opts out
     * of personalised learning, or one that hides the strip, must not leave a trail behind.
     *
     * Not every password manager marks what it copies, so a clip whose first stop is a private
     * field is taken to be a secret and stays out of the history for good. With the keyboard hidden
     * there is no field to judge by: the clip is recorded, and taken back if the keyboard then
     * opens in a private field.
     */
    fun onClipboardChanged(text: String, copiedAt: Long) {
        val isKeyboardOpen = inputConnection != null
        if (isKeyboardOpen && isPrivateField) {
            if (copiedAt == unconfirmedClipTime) forgetClip(copiedAt)
            preferences?.lastCapturedClipTime = copiedAt
            return
        }
        if (!clipboardEnabled || !isSuggestionsAllowed()) return
        val repo = clipboardRepository ?: return
        unconfirmedClipTime = if (isKeyboardOpen) null else copiedAt
        // The system clipboard keeps its content, and we read it each time the keyboard opens.
        // Taking the same copy twice would bring back a clip the user has since deleted.
        val isNew = copiedAt != preferences?.lastCapturedClipTime
        if (isNew) preferences?.lastCapturedClipTime = copiedAt
        viewModelScope.launch {
            if (isNew) withContext(Dispatchers.IO) { repo.capture(text, copiedAt) }
            if (isKeyboardOpen) offerClip(copiedAt)
            // Copying with the panel already open is ordinary — the text being copied is in the
            // field right above it. The panel loads its list when it opens, so without this the new
            // clip only turns up after closing and reopening it.
            if (keyboardState.panel == KeyboardPanel.CLIPBOARD) refreshClips()
        }
    }

    /**
     * Offers the clip copied at [copiedAt] in the strip if that was a moment ago. Only what is in
     * the history is offered, so neither a secret nor a clip the user has deleted comes up.
     */
    private suspend fun offerClip(copiedAt: Long) {
        val repo = clipboardRepository ?: return
        val ic = inputConnection
        if (!clipOfferEnabled || System.currentTimeMillis() - copiedAt !in 0..CLIP_OFFER_MS) return
        val clip = withContext(Dispatchers.IO) { repo.clipCopiedAt(copiedAt) }
        // Another field may have been opened, or something typed, in the meantime.
        if (inputConnection !== ic || copiedAt == passedOverClipTime || copiedAt == pastedClipTime) return
        offeredClip = clip
    }

    private fun passOverClip() {
        passedOverClipTime = offeredClip?.copiedAt ?: return
        offeredClip = null
    }

    fun toggleEmoji() {
        val opening = !keyboardState.isEmojiShown
        keyboardState = keyboardState.togglePanel(KeyboardPanel.EMOJI)
        if (opening) {
            recentEmojis = preferences?.recentEmojis ?: emptyList()
        }
    }

    fun toggleClipboard() {
        val opening = keyboardState.panel != KeyboardPanel.CLIPBOARD
        keyboardState = keyboardState.togglePanel(KeyboardPanel.CLIPBOARD)
        if (opening) viewModelScope.launch { refreshClips() }
    }

    /** Pastes a stored clip at the cursor and closes the panel. */
    fun onClipSelected(clip: ClipItem) {
        val ic = inputConnection ?: return
        // commitText replaces the selection when there is one, matching a normal paste.
        ic.commitText(clip.text, 1)
        feedbackManager?.playKeyPressFeedback()
        // Pasted text is deliberately not fed to the dictionary: the user did not type it, and
        // clips tend to be exactly the addresses and identifiers that would pollute suggestions.
        lastCommittedWord = ""
        lastCommittedChar = clip.text.takeLast(1)
        offeredClip = null
        pastedClipTime = clip.copiedAt
        keyboardState = keyboardState.closePanel()
        updateShiftForCursor()
        updateSuggestions()
    }

    fun onClipPinToggle(clip: ClipItem) {
        val repo = clipboardRepository ?: return
        feedbackManager?.playKeyPressFeedback()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.setPinned(clip.id, !clip.pinned) }
            refreshClips()
        }
    }

    fun onClipDelete(clip: ClipItem) {
        val repo = clipboardRepository ?: return
        if (clip.id == offeredClip?.id) offeredClip = null
        feedbackManager?.playKeyPressFeedback()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.delete(clip.id) }
            refreshClips()
        }
    }

    private fun forgetClip(copiedAt: Long) {
        val repo = clipboardRepository ?: return
        unconfirmedClipTime = null
        viewModelScope.launch(Dispatchers.IO) { repo.forget(copiedAt) }
    }

    private suspend fun refreshClips() {
        val repo = clipboardRepository ?: return
        clips = withContext(Dispatchers.IO) { repo.clips() }
    }

    private fun isSuggestionsAllowed(): Boolean {
        val info = editorInfo ?: return true
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) return false
        if (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return false
        return true
    }

    /**
     * Web and email addresses get suggestions but are not learned from: their pieces, such as "www"
     * and "com", are not words and would only crowd out real ones.
     */
    private fun isLearningAllowed(): Boolean = isSuggestionsAllowed() && !isAddressField()

    /** Whether typed text may be changed. Addresses, user names and the like are meant to the letter. */
    private fun isCorrectionAllowed(): Boolean {
        if (!restoreDiacriticsEnabled || !isSuggestionsAllowed() || isAddressField()) return false
        val inputType = editorInfo?.inputType ?: return false
        return inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS == 0
    }

    private fun isAddressField(): Boolean {
        val inputType = editorInfo?.inputType ?: return false
        return inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            inputType and InputType.TYPE_MASK_VARIATION in ADDRESS_VARIATIONS
    }

    private fun shiftStateForWord(word: String): ShiftState {
        val letters = word.filter { it.isLetter() }
        return when {
            letters.isEmpty() -> keyboardState.shiftState
            letters.length > 1 && letters.all { it.isUpperCase() } -> ShiftState.CAPS_LOCK
            letters.first().isUpperCase() -> ShiftState.ON
            else -> ShiftState.OFF
        }
    }

    private fun getCurrentWord(): String {
        val text = inputConnection?.getTextBeforeCursor(100, 0)?.toString() ?: return ""
        return text.split(WORD_SPLIT_REGEX).lastOrNull() ?: ""
    }

    private fun currentScript(): String? = when (keyboardState.layout) {
        KeyboardLayout.LATIN -> "latin"
        KeyboardLayout.CYRILLIC -> "cyrillic"
        else -> null
    }

    private fun updateSuggestions() {
        // The alternatives to the swiped word are about to leave the strip.
        acceptSwipe()
        // With the strip hidden there is nowhere to show suggestions, so skip the lookups
        // entirely. Word learning stays on (see learnCurrentWord) so the dictionary is still
        // useful if the user turns the strip back on.
        if (!suggestionStripEnabled) {
            suggestionJob?.cancel()
            suggestions = emptyList()
            return
        }
        if (!isSuggestionsAllowed()) { suggestions = emptyList(); return }
        val script = currentScript() ?: run { suggestions = emptyList(); return }

        suggestionJob?.cancel()
        suggestionJob = viewModelScope.launch {
            val word = getCurrentWord()
            currentWordForSuggestions = word
            val results = if (word.isEmpty()) {
                // No prefix being typed — show bigram predictions for last committed word
                val bigrams = withContext(Dispatchers.IO) {
                    repository?.getBigramPredictions(lastCommittedWord, script) ?: emptyList()
                }
                bigrams.ifEmpty {
                    if (script == "latin") DEFAULT_SUGGESTIONS_LATIN else DEFAULT_SUGGESTIONS_CYRILLIC
                }
            } else {
                delay(SUGGESTION_DEBOUNCE_MS.milliseconds)
                withContext(Dispatchers.IO) {
                    repository?.getSuggestions(word, script) ?: emptyList()
                }
            }
            suggestions = results
        }
    }

    private fun learnCurrentWord(
        word: String,
        prev: String = lastCommittedWord,
        script: String? = currentScript(),
    ) {
        if (word.length < 3 || script == null) return
        if (!isLearningAllowed()) return

        viewModelScope.launch(Dispatchers.IO) {
            repository?.learnWord(word, script)
            if (prev.isNotEmpty()) {
                repository?.learnBigram(prev, word, script)
            }
        }
    }

    private fun toggleShift() {
        keyboardState = keyboardState.toggleShift()
    }

    private fun switchLanguage() {
        when (keyboardState.layout) {
            KeyboardLayout.LATIN, KeyboardLayout.CYRILLIC -> {
                keyboardState = keyboardState.switchLanguage()
                preferences?.lastUsedLayout = keyboardState.layout
            }
            KeyboardLayout.NUMERIC, KeyboardLayout.SYMBOLIC -> {
                val currentLanguage = preferences?.lastUsedLayout ?: KeyboardLayout.LATIN
                val newLanguage = when (currentLanguage) {
                    KeyboardLayout.LATIN -> KeyboardLayout.CYRILLIC
                    KeyboardLayout.CYRILLIC -> KeyboardLayout.LATIN
                    else -> KeyboardLayout.CYRILLIC
                }
                preferences?.lastUsedLayout = newLanguage
            }
            KeyboardLayout.NUMBER_PAD, KeyboardLayout.NUMBER_PASSWORD, KeyboardLayout.PHONE -> {
            }
        }
    }

    private fun switchToLayout(layout: KeyboardLayout) {
        keyboardState = keyboardState.switchToLayout(layout)
        if (layout == KeyboardLayout.LATIN || layout == KeyboardLayout.CYRILLIC) {
            preferences?.lastUsedLayout = layout
        }
    }

    private fun switchToLastLanguage() {
        val lastLanguageLayout = preferences?.lastUsedLayout ?: KeyboardLayout.LATIN
        keyboardState = keyboardState.switchToLayout(lastLanguageLayout)
    }

    private fun addRecentEmoji(emoji: String) {
        preferences?.addRecentEmoji(emoji)
    }

    fun getLayoutSwitchButtonText(): String {
        return when (keyboardState.layout) {
            KeyboardLayout.LATIN -> "ҚҚ"
            KeyboardLayout.CYRILLIC -> "QQ"
            else -> {
                val lastLanguage = preferences?.lastUsedLayout ?: KeyboardLayout.LATIN
                when (lastLanguage) {
                    KeyboardLayout.LATIN -> "ҚҚ"
                    else -> "QQ"
                }
            }
        }
    }

    private fun updateShiftForCursor() {
        if (keyboardState.shiftState == ShiftState.CAPS_LOCK) return
        if (!(preferences?.autoCapEnabled ?: true)) {
            keyboardState = keyboardState.resetShift()
            return
        }
        viewModelScope.launch {
            val capsMode = inputConnection?.getCursorCapsMode(editorInfo?.inputType ?: 0) ?: 0
            keyboardState = if (capsMode != 0) {
                keyboardState.enableAutoCapitalization()
            } else {
                keyboardState.resetShift()
            }
        }
    }

    private fun isEmoji(text: String): Boolean {
        if (text.isEmpty()) return false

        val codePoint = text.codePointAt(0)

        return when (codePoint) {
            in 0x1F600..0x1F64F -> true
            in 0x1F300..0x1F5FF -> true
            in 0x1F680..0x1F6FF -> true
            in 0x2600..0x26FF -> true
            in 0x2700..0x27BF -> true
            in 0xFE00..0xFE0F -> true
            in 0x1F900..0x1F9FF -> true
            in 0x1F1E6..0x1F1FF -> true
            in 0x1FA70..0x1FAFF -> true
            else -> {
                text.length > 1 && text.any { char ->
                    val cp = char.code
                    cp in 0x1F600..0x1F64F || cp in 0x1F300..0x1F5FF ||
                        cp in 0x1F680..0x1F6FF || cp in 0x2600..0x26FF
                }
            }
        }
    }
}
