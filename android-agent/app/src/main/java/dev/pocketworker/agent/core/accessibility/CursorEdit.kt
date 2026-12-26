package dev.pocketworker.agent.core.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.InputMethod
import android.content.ClipData
import android.content.ClipboardManager
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.SurroundingText
import androidx.annotation.RequiresApi
import dev.pocketworker.agent.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal data class CursorConnection(val editor: EditorInfo, val connection: InputMethod.AccessibilityInputConnection)

/**
 * Runs [block] with the active keyboard connection of the post body editor.
 *
 * The caret must already be inside the body (for example after tapping the text on the phone
 * screen). No gesture is sent here, so a keyboard window covering the body does not block it.
 * Nothing is changed unless the keyboard's editor is an ordinary body field.
 */
@RequiresApi(33)
internal suspend fun AgentAccessibilityService.withCursorConnection(
    source: Observation, block: suspend (CursorConnection) -> Unit
) {
    val composer = source.cursorBody ?: throw ScreenChanged()
    val flag = AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
    val info = serviceInfo ?: throw ManualAction(R.string.enable_service)
    val added = info.flags and flag == 0
    if (added) serviceInfo = info.apply { flags = flags or flag }
    val previousWindow = activeBodyWindow
    activeBodyWindow = source.pkg to source.window
    try {
        val ready = awaitCursorConnection(source, composer) ?: throw ManualAction(R.string.selected_cursor_missing)
        block(ready)
    } finally {
        activeBodyWindow = previousWindow
        if (added) serviceInfo?.let { current -> serviceInfo = current.apply { flags = flags and flag.inv() } }
    }
}

@RequiresApi(33)
private suspend fun AgentAccessibilityService.awaitCursorConnection(source: Observation, composer: CursorBody): CursorConnection? {
    val resources = packageManager.getResourcesForApplication(source.pkg)
    // The title field may have been scrolled out of the accessibility tree after the body was
    // tapped. Only treat the composer anchor as a title field when it really is one on screen.
    val titleOnScreen = composer.titleVisible && source.nodes.values.any { it == composer.title }
    val anchor = composer.title.takeIf { titleOnScreen }
    val titleId = anchor?.viewIdResourceName

    fun binding(beforeWrite: Boolean): CursorConnection? {
        unlocked()
        if (beforeWrite) clearCache()
        val root = rootInActiveWindow ?: return null
        if (root.windowId != source.window || root.packageName?.toString() != source.pkg) throw ScreenChanged()
        val method = inputMethod ?: return null
        val editor = method.currentInputEditorInfo ?: return null
        if (editor.packageName != source.pkg) return null
        if (editor.inputType != InputType.TYPE_NULL && !ordinaryTextType(editor.inputType)) return null
        val fieldName = if (editor.fieldId > 0) runCatching { resources.getResourceName(editor.fieldId) }.getOrNull() else null
        if (titleId != null && fieldName == titleId) return null
        if (!ordinaryBodyMetadata(fieldName?.substringAfterLast('/')) || !ordinaryBodyMetadata(editor.fieldName) ||
            !ordinaryBodyMetadata(editor.hintText)) return null
        val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focus?.isPassword == true || focus?.titleField() == true) return null
        if (anchor != null && focus == anchor) return null
        if (focus != null && focus.isInputField() && !focus.ordinaryBodyField()) return null
        val marked = focus != null && (focus.ordinaryBodyField() || focus.hasBodyLabel())
        // With the title gone the composer anchor is the focused body field itself (or the same
        // writing chrome; the keyboard metadata above already ruled out title, password and
        // search/comment fields).
        if (!marked && !multilineTextType(editor.inputType) && !namedBodyEditor(editor.hintText, fieldName) && titleOnScreen) return null
        return method.currentInputConnection?.let { CursorConnection(editor, it) }
    }

    return withTimeoutOrNull(1600) {
        var ready = binding(beforeWrite = true)
        while (ready == null) {
            delay(80)
            ready = binding(beforeWrite = true)
        }
        ready
    }
}

/**
 * Deletes characters immediately before the caret, or replaces a phrase that sits immediately
 * before the caret, through the active keyboard connection of the post body editor.
 *
 * The caret must already be inside the body (for example after tapping the text on the phone
 * screen). No gesture is sent here, so a keyboard window covering the body does not block it.
 * Nothing is changed unless the keyboard's editor is an ordinary body field and the editor
 * reports back the expected result.
 */
@RequiresApi(33)
internal suspend fun AgentAccessibilityService.editCursorBody(
    source: Observation, count: Int = 0, find: String? = null, replace: String? = null
) {
    val composer = source.cursorBody ?: throw ScreenChanged()
    withCursorConnection(source) { ready ->
        val (editor, connection) = ready
        if (!source.safeEditorChrome()) throw ScreenChanged()
        val titleOnScreen = composer.titleVisible && source.nodes.values.any { it == composer.title }

        val findText = find
        val deleteCount = if (findText != null) findText.length else count
        if (findText != null && (findText.isEmpty() || findText.length > 200)) throw ManualAction(R.string.no_field)
        if (deleteCount < 1 || deleteCount > 200) throw ManualAction(R.string.no_field)

        val window = (deleteCount + 24).coerceAtMost(600)
        fun caretOf(sample: SurroundingText): Int? {
            if (sample.selectionStart != sample.selectionEnd || sample.selectionStart !in 0..sample.text.length) return null
            return sample.selectionStart
        }

        val before = connection.getSurroundingText(window, 0, 0) ?: throw ManualAction(R.string.body_unverified)
        val caret = caretOf(before) ?: throw ManualAction(R.string.selected_cursor_missing)
        if (caret < deleteCount) throw ManualAction(if (findText != null) R.string.edit_not_found else R.string.body_unverified)
        if (findText != null && before.text.substring(caret - deleteCount, caret).toString() != findText)
            throw ManualAction(R.string.edit_not_found)
        val beforeAbs = before.offset + caret
        val expectedPrefix = before.text.substring(0, caret - deleteCount)
        val prefixTail = expectedPrefix.takeLast(24)

        fun deletionSeen(): Boolean {
            val sample = connection.getSurroundingText(window, 0, 0) ?: return false
            val now = caretOf(sample) ?: return false
            if (sample.offset + now != beforeAbs - deleteCount) return false
            if (prefixTail.isEmpty()) return true
            if (now < prefixTail.length) return false
            return sample.text.substring(now - prefixTail.length, now).toString() == prefixTail
        }
        fun textMoved(): Boolean {
            val sample = connection.getSurroundingText(window, 0, 0) ?: return true
            val now = caretOf(sample)
            return now == null || sample.offset + now != beforeAbs || sample.text.toString() != before.text.toString()
        }
        suspend fun awaitDeletion(timeout: Long): Boolean = withTimeoutOrNull(timeout) {
            var seen = deletionSeen()
            while (!seen) {
                delay(90)
                seen = deletionSeen()
            }
            true
        } == true

        unlocked()
        val root = rootInActiveWindow ?: throw ScreenChanged()
        if (root.windowId != source.window || root.packageName?.toString() != source.pkg ||
            inputMethod?.currentInputEditorInfo !== editor) throw ScreenChanged()
        if (titleOnScreen && root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.titleField() == true) throw ScreenChanged()
        connection.deleteSurroundingText(deleteCount, 0)
        var deleted = awaitDeletion(900)
        if (!deleted && !textMoved()) {
            repeat(deleteCount) {
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                delay(35)
            }
            deleted = awaitDeletion(1600)
        }
        if (!deleted) throw ManualAction(R.string.body_unverified)

        if (findText != null && !replace.isNullOrEmpty()) {
            val insertion = replace
            val tail = insertion.takeLast(96)
            val expectedAbs = beforeAbs - deleteCount + insertion.length
            connection.commitText(insertion, 1, null)
            val inserted = withTimeoutOrNull(1800) {
                var ok = false
                while (!ok) {
                    delay(90)
                    if (inputMethod?.currentInputEditorInfo !== editor) return@withTimeoutOrNull false
                    val sample = connection.getSurroundingText(window.coerceAtLeast(96), 0, 0)
                    val now = if (sample == null) null else caretOf(sample)
                    if (sample == null || now == null || sample.offset + now != expectedAbs) continue
                    if (tail.isNotEmpty() && (now < tail.length || sample.text.substring(now - tail.length, now).toString() != tail)) continue
                    ok = true
                }
                true
            } == true
            if (!inserted) {
                // Some smart editors ignore commitText but paste the same text from the clipboard.
                // Only paste when the editor still sits exactly where the deletion left the caret.
                val state = connection.getSurroundingText(8, 8, 0)
                val caretNow = state?.takeIf { it.selectionStart == it.selectionEnd && it.selectionStart in 0..it.text.length }
                    ?.let { it.offset + it.selectionStart }
                if (caretNow != beforeAbs - deleteCount) throw ManualAction(R.string.body_unverified)
                if (!pasteAtCursor(editor, connection, source.pkg, insertion, expectedAbs, tail)) throw ManualAction(R.string.body_unverified)
            }
        }
    }
}

/** Writes [insertion] through the editor clipboard and verifies the same caret tail as commitText. */
@RequiresApi(33)
internal suspend fun AgentAccessibilityService.pasteAtCursor(
    editor: EditorInfo, connection: InputMethod.AccessibilityInputConnection, pkg: String,
    insertion: String, expectedAbs: Int, tail: String
): Boolean {
    val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
    runCatching { clipboard.setPrimaryClip(ClipData.newPlainText("pocket-worker", insertion)) }.getOrNull() ?: return false
    delay(120)
    connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PASTE))
    connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PASTE))
    return withTimeoutOrNull(1800) {
        var ok = false
        while (!ok) {
            delay(90)
            if (inputMethod?.currentInputEditorInfo !== editor) return@withTimeoutOrNull false
            val sample = connection.getSurroundingText((insertion.length + 8).coerceAtMost(3000), 0, 0)
            val caret = sample?.takeIf { it.selectionStart == it.selectionEnd && it.selectionStart in 0..it.text.length }?.selectionStart
            if (sample != null && caret != null && sample.offset + caret == expectedAbs &&
                (tail.isEmpty() || (caret >= tail.length && sample.text.substring(caret - tail.length, caret).toString() == tail))) ok = true
        }
        ok
    } == true
}
