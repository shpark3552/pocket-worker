package dev.pocketworker.agent.core.accessibility

import android.accessibilityservice.InputMethod
import android.view.KeyEvent
import android.view.inputmethod.SurroundingText
import androidx.annotation.RequiresApi
import dev.pocketworker.agent.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal val CURSOR_KEYS = setOf("ENTER", "BACKSPACE", "DELETE", "LEFT", "RIGHT", "UP", "DOWN")

private fun keyCodeOf(key: String): Int? = when (key) {
    "ENTER" -> KeyEvent.KEYCODE_ENTER
    "BACKSPACE" -> KeyEvent.KEYCODE_DEL
    "DELETE" -> KeyEvent.KEYCODE_FORWARD_DEL
    "LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
    "RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
    "UP" -> KeyEvent.KEYCODE_DPAD_UP
    "DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
    else -> null
}

@RequiresApi(33)
private fun InputMethod.AccessibilityInputConnection.sample(before: Int = 64, after: Int = 64): SurroundingText? {
    val s = getSurroundingText(before, after, 0) ?: return null
    if (s.offset < 0 || s.selectionStart < 0 || s.selectionEnd < 0) return null
    if (s.selectionStart > s.text.length || s.selectionEnd > s.text.length) return null
    return s
}

private fun SurroundingText.caretAbs(): Int? {
    if (offset < 0 || selectionStart < 0 || selectionEnd < 0) return null
    if (selectionStart > text.length || selectionEnd > text.length) return null
    return offset + selectionEnd
}

@RequiresApi(33)
private fun InputMethod.AccessibilityInputConnection.pressKey(code: Int) {
    sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
    sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
}

/** True once the editor text or selection differs from [before]. */
@RequiresApi(33)
private suspend fun InputMethod.AccessibilityInputConnection.awaitChange(before: SurroundingText, timeout: Long): Boolean =
    withTimeoutOrNull(timeout) {
        var changed = false
        while (!changed) {
            delay(70)
            val now = sample()
            changed = now != null && (now.text.toString() != before.text.toString() ||
                now.offset != before.offset || now.selectionStart != before.selectionStart ||
                now.selectionEnd != before.selectionEnd || now.caretAbs() != before.caretAbs())
        }
        true
    } == true

/**
 * Presses one precise key at the body cursor through the editor's keyboard connection.
 *
 * ENTER inserts a line break (key event first, then commitText as a fallback), BACKSPACE/DELETE
 * remove one character, and the arrow keys move the caret. Nothing is sent when the keyboard is
 * not bound to an ordinary body field, and the editor must report the change back.
 */
@RequiresApi(33)
internal suspend fun AgentAccessibilityService.pressCursorKey(source: Observation, key: String) {
    val code = keyCodeOf(key) ?: throw ManualAction(R.string.no_field)
    withCursorConnection(source) { ready ->
        val editor = ready.editor
        val connection = ready.connection
        if (!source.safeEditorChrome()) throw ScreenChanged()
        val before = connection.sample() ?: throw ManualAction(R.string.body_unverified)
        val beforeCaret = before.caretAbs() ?: throw ManualAction(R.string.selected_cursor_missing)
        val selected = before.selectionStart != before.selectionEnd
        unlocked()
        val root = rootInActiveWindow ?: throw ScreenChanged()
        if (root.windowId != source.window || root.packageName?.toString() != source.pkg ||
            inputMethod?.currentInputEditorInfo !== editor) throw ScreenChanged()

        when (key) {
            "ENTER" -> {
                connection.pressKey(code)
                var ok = connection.awaitChange(before, 700)
                if (!ok) {
                    connection.commitText("\n", 1, null)
                    ok = connection.awaitChange(before, 900)
                }
                if (!ok) throw ManualAction(R.string.body_unverified)
            }
            "BACKSPACE" -> {
                if (selected) {
                    // A key event removes the selected text itself.
                    connection.pressKey(code)
                    if (!connection.awaitChange(before, 900)) throw ManualAction(R.string.body_unverified)
                } else {
                    connection.deleteSurroundingText(1, 0)
                    var ok = connection.awaitChange(before, 700)
                    if (!ok) {
                        connection.pressKey(code)
                        ok = connection.awaitChange(before, 900)
                    }
                    if (!ok) throw ManualAction(R.string.body_unverified)
                }
            }
            "DELETE" -> {
                connection.deleteSurroundingText(0, 1)
                var ok = connection.awaitChange(before, 700)
                if (!ok) {
                    connection.pressKey(code)
                    ok = connection.awaitChange(before, 900)
                }
                if (!ok) throw ManualAction(R.string.body_unverified)
            }
            "LEFT", "RIGHT", "UP", "DOWN" -> {
                fun moved(now: SurroundingText) = now.caretAbs() != beforeCaret ||
                    now.selectionStart != before.selectionStart || now.selectionEnd != before.selectionEnd
                var ok = false
                var attempt = 0
                while (!ok && attempt < 3) {
                    connection.pressKey(code)
                    ok = withTimeoutOrNull(650) {
                        var movedNow = false
                        while (!movedNow) {
                            delay(70)
                            val now = connection.sample()
                            movedNow = now != null && moved(now)
                        }
                        true
                    } == true
                    attempt++
                    if (!ok) delay(120)
                }
                if (!ok) throw ManualAction(R.string.body_unverified)
            }
            else -> throw ManualAction(R.string.no_field)
        }
    }
}

/**
 * Moves the caret next to [find] inside the visible body text and verifies the new selection.
 * Used to fix text in the middle of a long post without tapping precisely on the screen.
 */
@RequiresApi(33)
internal suspend fun AgentAccessibilityService.moveCursorToPhrase(source: Observation, find: String, before: Boolean) {
    if (find.isEmpty() || find.length > 200) throw ManualAction(R.string.edit_not_found)
    withCursorConnection(source) { ready ->
        val editor = ready.editor
        val connection = ready.connection
        if (!source.safeEditorChrome()) throw ScreenChanged()
        val window = connection.getSurroundingText(4000, 4000, 0) ?: throw ManualAction(R.string.body_unverified)
        if (window.offset < 0) throw ManualAction(R.string.body_unverified)
        val index = window.text.toString().indexOf(find)
        if (index < 0) throw ManualAction(R.string.edit_not_found)
        val startAbs = window.offset + index
        val targetAbs = if (before) startAbs else startAbs + find.length
        val currentCaret = window.caretAbs() ?: throw ManualAction(R.string.selected_cursor_missing)
        unlocked()
        val root = rootInActiveWindow ?: throw ScreenChanged()
        if (root.windowId != source.window || root.packageName?.toString() != source.pkg ||
            inputMethod?.currentInputEditorInfo !== editor) throw ScreenChanged()
        connection.setSelection(targetAbs, targetAbs)
        var moved = withTimeoutOrNull(900) {
            var placed = false
            while (!placed) {
                delay(70)
                val now = connection.sample()
                placed = now != null && now.selectionStart == now.selectionEnd && now.caretAbs() == targetAbs
            }
            true
        } == true
        if (!moved) moved = moveByArrows(connection, targetAbs - currentCaret, targetAbs)
        if (!moved) throw ManualAction(R.string.body_unverified)
    }
}

@RequiresApi(33)
private suspend fun moveByArrows(connection: InputMethod.AccessibilityInputConnection, delta: Int, targetAbs: Int): Boolean {
    if (delta == 0) return true
    if (kotlin.math.abs(delta) > 120) return false
    val code = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
    repeat(kotlin.math.abs(delta)) {
        connection.pressKey(code)
        delay(18)
    }
    return withTimeoutOrNull(1200) {
        var placed = false
        while (!placed) {
            delay(70)
            val now = connection.sample()
            placed = now != null && now.selectionStart == now.selectionEnd && now.caretAbs() == targetAbs
        }
        true
    } == true
}

/** Selects [find] in the body so a toolbar format (quote, bold, size) applies to exactly that text. */
@RequiresApi(33)
internal suspend fun AgentAccessibilityService.selectBodyPhrase(source: Observation, find: String) {
    if (find.isEmpty() || find.length > SELECT_TEXT_LIMIT) throw ManualAction(R.string.edit_not_found)
    withCursorConnection(source) { ready ->
        val editor = ready.editor
        val connection = ready.connection
        if (!source.safeEditorChrome()) throw ScreenChanged()
        val window = connection.getSurroundingText(4000, 4000, 0) ?: throw ManualAction(R.string.body_unverified)
        if (window.offset < 0) throw ManualAction(R.string.body_unverified)
        val index = window.text.toString().indexOf(find)
        if (index < 0) throw ManualAction(R.string.edit_not_found)
        selectBodyRangeAbs(source, editor, connection, window.offset + index, window.offset + index + find.length)
    }
}

/** Up to 2,000 characters, including line breaks, so several paragraphs can be formatted together. */
internal const val SELECT_TEXT_LIMIT = 2000

/**
 * Selects everything from [from] through [to] in the body, across paragraph and line breaks,
 * so a toolbar format (for example 인용구) applies to all of those lines at once.
 */
@RequiresApi(33)
internal suspend fun AgentAccessibilityService.selectBodyRange(source: Observation, from: String, to: String) {
    if (from.isEmpty() || to.isEmpty() || from.length > 200 || to.length > 200) throw ManualAction(R.string.edit_not_found)
    withCursorConnection(source) { ready ->
        val editor = ready.editor
        val connection = ready.connection
        if (!source.safeEditorChrome()) throw ScreenChanged()
        val window = connection.getSurroundingText(4000, 4000, 0) ?: throw ManualAction(R.string.body_unverified)
        if (window.offset < 0) throw ManualAction(R.string.body_unverified)
        val text = window.text.toString()
        val startIndex = text.indexOf(from)
        if (startIndex < 0) throw ManualAction(R.string.edit_not_found)
        val endIndex = text.indexOf(to, startIndex + from.length)
        if (endIndex < 0) throw ManualAction(R.string.edit_not_found)
        selectBodyRangeAbs(source, editor, connection, window.offset + startIndex, window.offset + endIndex + to.length)
    }
}

@RequiresApi(33)
private suspend fun AgentAccessibilityService.selectBodyRangeAbs(
    source: Observation, editor: android.view.inputmethod.EditorInfo,
    connection: InputMethod.AccessibilityInputConnection, startAbs: Int, endAbs: Int
) {
    unlocked()
    val root = rootInActiveWindow ?: throw ScreenChanged()
    if (root.windowId != source.window || root.packageName?.toString() != source.pkg ||
        inputMethod?.currentInputEditorInfo !== editor) throw ScreenChanged()
    connection.setSelection(startAbs, endAbs)
    val ok = withTimeoutOrNull(1200) {
        var selected = false
        while (!selected) {
            delay(70)
            val now = connection.sample(256, 256)
            if (now != null) {
                val start = now.offset + minOf(now.selectionStart, now.selectionEnd)
                val end = now.offset + maxOf(now.selectionStart, now.selectionEnd)
                selected = start == startAbs && end == endAbs
            }
        }
        true
    } == true
    if (!ok) throw ManualAction(R.string.body_unverified)
}
