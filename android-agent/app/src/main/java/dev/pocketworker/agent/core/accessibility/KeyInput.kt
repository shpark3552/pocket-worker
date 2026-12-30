package dev.pocketworker.agent.core.accessibility

import android.accessibilityservice.InputMethod
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.SurroundingText
import androidx.annotation.RequiresApi
import dev.pocketworker.agent.R
import dev.pocketworker.agent.core.diag.DiagLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** A range/phrase selection the editor refused or failed: the reason code goes to the client. */
internal class EditRangeFailed(val reason: String, val detail: String) : ManualAction(R.string.edit_range_failed)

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
    val s = surroundingIpc(before, after) ?: return null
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
    sendKeyIpc(code)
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
        val root = rootNow() ?: throw ScreenChanged()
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
        val window = connection.surroundingIpc(4000, 4000) ?: throw ManualAction(R.string.body_unverified)
        if (window.offset < 0) throw ManualAction(R.string.body_unverified)
        val index = window.text.toString().indexOf(find)
        if (index < 0) throw ManualAction(R.string.edit_not_found)
        val startAbs = window.offset + index
        val targetAbs = if (before) startAbs else startAbs + find.length
        val currentCaret = window.caretAbs() ?: throw ManualAction(R.string.selected_cursor_missing)
        unlocked()
        val root = rootNow() ?: throw ScreenChanged()
        if (root.windowId != source.window || root.packageName?.toString() != source.pkg ||
            inputMethod?.currentInputEditorInfo !== editor) throw ScreenChanged()
        if (!connection.setSelectionIpc(targetAbs, targetAbs)) throw ManualAction(R.string.body_unverified)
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
        if (!source.safeEditorChrome()) throw ScreenChanged()
        val started = SystemClock.elapsedRealtime()
        val outcome = runSelection(ready.connection) { window -> planPhraseSelection(window, find) }
        val ms = SystemClock.elapsedRealtime() - started
        DiagLog.record("select_text", "ok" to outcome.ok, "reason" to outcome.reason, "fromLen" to find.length,
            "startAbs" to outcome.startAbs, "endAbs" to outcome.endAbs, "reads" to outcome.reads, "ms" to ms)
        if (outcome.ok) return@withCursorConnection
        if (outcome.reason == "phrase_not_found" || outcome.reason == "phrase_empty") throw ManualAction(R.string.edit_not_found)
        throw EditRangeFailed(outcome.reason, outcome.detail + ",ms=$ms")
    }
}

/** Up to 2,000 characters, including line breaks, so several paragraphs can be formatted together. */
internal const val SELECT_TEXT_LIMIT = 2000

/**
 * Selects everything from [from] through [to] in the body, across paragraph and line breaks,
 * so a toolbar format (for example 인용구) applies to all of those lines at once.
 *
 * The selection runs on the accessibility IPC pool with a hard limit, and every call into the
 * editor is guarded. Phrases are matched with line breaks folded (\n, \r\n and U+2028 all match),
 * a reversed or missing phrase comes back as edit_range_failed:<reason> with the window length,
 * caret and indexes, and a rejected selection leaves the text unchanged and keeps the session.
 */
@RequiresApi(33)
internal suspend fun AgentAccessibilityService.selectBodyRange(source: Observation, from: String, to: String) {
    val f = from.trim()
    val t = to.trim()
    if (f.isEmpty() || t.isEmpty() || f.length > 200 || t.length > 200) {
        throw EditRangeFailed("invalid_phrase", "fromLen=${from.length},toLen=${to.length}")
    }
    withCursorConnection(source) { ready ->
        if (!source.safeEditorChrome()) throw ScreenChanged()
        val started = SystemClock.elapsedRealtime()
        var outcome = runSelection(ready.connection) { window -> planRangeSelection(window, f, t) }
        var how = "ime"
        if (!outcome.ok && outcome.reason in setOf("from_not_found", "to_not_found", "to_after_from_not_found", "to_before_from")) {
            // beta.46: when the keyboard window only covers the current paragraph block but the focused
            // editor node holds the whole text, select the same range on the node itself and verify it.
            val byNode = selectRangeOnEditorNode(f, t)
            if (byNode != null) { outcome = byNode; how = "node" }
            else if (outcome.reason in setOf("from_not_found", "to_not_found") && phraseElsewhere(source, f, t))
                outcome = RangeOutcome(false, outcome.startAbs, outcome.endAbs, "block_boundary", outcome.detail + ",block=1", outcome.reads)
        }
        val ms = SystemClock.elapsedRealtime() - started
        DiagLog.record("select_range", "ok" to outcome.ok, "reason" to outcome.reason, "how" to how, "fromLen" to f.length, "toLen" to t.length,
            "startAbs" to outcome.startAbs, "endAbs" to outcome.endAbs, "reads" to outcome.reads, "ms" to ms)
        if (!outcome.ok) throw EditRangeFailed(outcome.reason, outcome.detail + ",ms=$ms")
    }
}

// True when the missing phrase is visible on the screen but not in the keyboard's text window
// (the editor limits the window to the current paragraph block).
private fun phraseElsewhere(source: Observation, from: String, to: String): Boolean {
    val texts = source.nodes.values.mapNotNull { it.text?.toString() } + source.panes
    return texts.any { it.contains(from) } || texts.any { it.contains(to) }
}

/**
 * Selects [from]..[to] on the focused editor node's own text with ACTION_SET_SELECTION. Used only
 * when the keyboard's surrounding-text window cannot see both phrases. The selection is accepted
 * only if the editor reports exactly the requested start and end back; nothing is typed or deleted.
 */
@RequiresApi(33)
private suspend fun AgentAccessibilityService.selectRangeOnEditorNode(from: String, to: String): RangeOutcome? {
    val candidates = AccessibilityIpc.orNull("range_nodes", 2_000L) {
        val root = rootNow() ?: return@orNull null
        val found = ArrayList<AccessibilityNodeInfo>()
        var visited = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (visited >= 1600 || depth > 40) return
            visited++
            if (node.isEnabled && node.isVisibleToUser && !node.isPassword && node.isInputField() && (node.text?.length ?: 0) >= 2) found.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        found
    } ?: return null
    for (node in candidates) {
        val text = node.text?.toString() ?: continue
        val plan = planRangeSelectionInText(text, from, to) as? TextMatchPlan.Ready ?: continue
        val args = android.os.Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, plan.startAbs)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, plan.endAbs)
        }
        if (!node.performActionNow(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)) continue
        val verified = withTimeoutOrNull(900) {
            while (true) {
                delay(70)
                if (node.refreshNow() && node.textSelectionStart == plan.startAbs && node.textSelectionEnd == plan.endAbs) break
            }
            true
        } == true
        if (verified) return RangeOutcome(true, plan.startAbs, plan.endAbs, "ok_node", plan.detail, 1)
    }
    return null
}

/** Runs one phrase/range selection on the IPC pool (blocking editor calls happen off the main thread). */
@RequiresApi(33)
private fun AgentAccessibilityService.runSelection(
    connection: InputMethod.AccessibilityInputConnection, plan: (TextWindow) -> TextMatchPlan
): RangeOutcome {
    val io = object : RangeSelectionIo {
        override fun window(): TextWindow? {
            val s = connection.surroundingIpc(4000, 4000) ?: return null
            return TextWindow(s.text.toString(), s.offset, s.selectionStart, s.selectionEnd)
        }
        override fun select(startAbs: Int, endAbs: Int) {
            AccessibilityIpc.call("ime_set_selection", IME_TIMEOUT_MS) { connection.setSelection(startAbs, endAbs) }
        }
        override fun sample(): TextWindow? {
            val s = connection.surroundingIpc(256, 256) ?: return null
            return TextWindow(s.text.toString(), s.offset, s.selectionStart, s.selectionEnd)
        }
        override fun pause() { Thread.sleep(70) }
    }
    return try {
        AccessibilityIpc.call("select_range", RANGE_SELECTION_TIMEOUT_MS) { executeSelection(io, plan = plan) }
    } catch (e: AccessibilityIpc.HardTimeout) {
        RangeOutcome(false, -1, -1, "timeout_" + e.timeoutMs, "", 0)
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Throwable) { RangeOutcome(false, -1, -1, "exception:" + e.javaClass.simpleName, e.message?.take(80) ?: "", 0) }
}
