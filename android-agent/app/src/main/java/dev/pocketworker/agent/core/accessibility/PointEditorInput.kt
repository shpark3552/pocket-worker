package dev.pocketworker.agent.core.accessibility

import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import dev.pocketworker.agent.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal val Observation.focusedEditor get() = nodes.values.singleOrNull { it.isFocused && it.isEnabled && !it.isPassword }

private fun safeNavigationType(type: Int) = ordinaryTextType(type) || type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
    type and InputType.TYPE_MASK_VARIATION == InputType.TYPE_TEXT_VARIATION_URI

private fun navigationVariation(type: Int) = type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
    type and InputType.TYPE_MASK_VARIATION in setOf(InputType.TYPE_TEXT_VARIATION_URI, InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT)

private val navigationActions = setOf(EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_SEARCH, EditorInfo.IME_ACTION_DONE, EditorInfo.IME_ACTION_NEXT)
private val plainEnter = setOf(EditorInfo.IME_ACTION_NONE, EditorInfo.IME_ACTION_UNSPECIFIED)
private const val PLAIN_ENTER = 0

// The enter action a bound keyboard editor accepts, or null when it is not a navigation field.
private fun enterAction(info: EditorInfo): Int? {
    if (!safeNavigationType(info.inputType) || !info.actionLabel.isNullOrBlank()) return null
    val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
    return when {
        action in navigationActions -> action
        action in plainEnter && (multilineTextType(info.inputType) || navigationVariation(info.inputType)) -> PLAIN_ENTER
        else -> null
    }
}

private val enterActionLabel = Regex("go|search|done|next|enter|send|이동|검색|완료|보내기|다음", RegexOption.IGNORE_CASE)
private fun nodeEnterAction(field: AccessibilityNodeInfo): AccessibilityNodeInfo.AccessibilityAction? =
    field.actionList.singleOrNull { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id }
        ?.takeIf { enterActionLabel.matches(it.label?.toString().orEmpty()) }

private val navigationCues = Regex("""url|urlbar|omnibox|location|address|query|search|검색|주소|찾기""", RegexOption.IGNORE_CASE)
private fun navigationCue(field: AccessibilityNodeInfo): Boolean {
    val values = listOf(field.viewIdResourceName?.substringAfterLast('/'), field.hintText?.toString(),
        field.contentDescription?.toString(), field.text?.takeIf { field.isShowingHintText }?.toString())
    return values.any { value -> value != null && navigationCues.containsMatchIn(value.replace(Regex("[_\\-]"), "")) }
}

// The focused editable field, or the single URL/search box on screen (for example Chrome's omnibox
// after text was set on it, when the keyboard is not bound yet).
internal fun Observation.enterField(): AccessibilityNodeInfo? {
    val focused = nodes.values.singleOrNull { it.isFocused && it.isEnabled && !it.isPassword && it.isInputField() }
    if (focused != null) return focused.takeIf { it.inputType == InputType.TYPE_NULL || safeNavigationType(it.inputType) }
    return nodes.values.filter { node ->
        node.isEnabled && node.isVisibleToUser && !node.isPassword && node.isInputField() &&
            (safeNavigationType(node.inputType) || node.inputType == InputType.TYPE_NULL) &&
            (navigationVariation(node.inputType) || navigationCue(node))
    }.singleOrNull()
}

internal fun AgentAccessibilityService.enterOffered(view: Observation): Boolean {
    if (Build.VERSION.SDK_INT < 30 || view.operatorNeedsOwner(JSONObject().put("type","ENTER"),null)) return false
    if (Build.VERSION.SDK_INT >= 33) {
        val editor = inputMethod?.currentInputEditorInfo?.takeIf { it.packageName == view.pkg }
        if (editor != null && enterAction(editor) != null) return true
    }
    val field = view.enterField() ?: return false
    if (nodeEnterAction(field) != null) return true
    if (Build.VERSION.SDK_INT < 33) return false
    // A URL/search box can be focused (or tapped) to bind the keyboard and then submit.
    return navigationVariation(field.inputType) || navigationCue(field) || multilineTextType(field.inputType)
}

internal suspend fun AgentAccessibilityService.sendEditorEnter(source: Observation) {
    val fresh = observe()
    if (Build.VERSION.SDK_INT < 30 || !enterOffered(fresh) || fresh.pkg != source.pkg || fresh.window != source.window) throw ManualAction(R.string.no_field)
    val active = rootNow() ?: throw ScreenChanged()
    if (active.windowId != fresh.window || active.packageName?.toString() != fresh.pkg) throw ScreenChanged()
    if (Build.VERSION.SDK_INT < 33) {
        val field = fresh.enterField() ?: throw ManualAction(R.string.no_field)
        val enter = nodeEnterAction(field) ?: throw ManualAction(R.string.no_field)
        if (!field.performActionNow(enter.id)) throw ManualAction(R.string.no_field)
        return
    }
    enableComposerIme(true)
    suspend fun submitBound(timeout: Long): Boolean {
        var chosen = -1
        val bound = withTimeoutOrNull(timeout) {
            while (true) {
                val method = inputMethod
                val info = method?.currentInputEditorInfo?.takeIf { it.packageName == fresh.pkg }
                val action = info?.let(::enterAction) ?: -1
                if (action >= 0 && method?.currentInputConnection != null) { chosen = action; break }
                delay(80)
            }
            true
        } == true
        if (!bound || chosen < 0) return false
        val connection = inputMethod?.currentInputConnection ?: return false
        if (chosen == PLAIN_ENTER) {
            connection.sendKeyIpc(KeyEvent.KEYCODE_ENTER)
        } else connection.performEditorActionIpc(chosen)
        return true
    }
    if (submitBound(1)) return
    val field = fresh.enterField() ?: throw ManualAction(R.string.no_field)
    val id = fresh.nodes.entries.firstOrNull { it.value == field }?.key
    field.performActionNow(AccessibilityNodeInfo.ACTION_FOCUS)
    if (submitBound(600)) return
    val enter = nodeEnterAction(field)
    if (enter != null && field.refreshNow() && field.performActionNow(enter.id)) return
    if (id != null) {
        val bounds = field.screenBounds()
        val point = Point(bounds.centerX(), bounds.centerY())
        if (!bounds.isEmpty && fresh.clearPoint(id, point.x, point.y) && bodyPointVisible(fresh.window, point)) {
            gesture(Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }, 75)
            if (submitBound(2000)) return
            if (field.refreshNow() && nodeEnterAction(field)?.let { field.performActionNow(it.id) } == true) return
        }
    }
    throw ManualAction(R.string.no_field)
}

@RequiresApi(33)
internal suspend fun AgentAccessibilityService.typeAtPoint(source: Observation, action: JSONObject) {
    val previous = activeBodyWindow
    activeBodyWindow = source.pkg to source.window
    try {
        enableComposerIme(true)
        val point = checkedPreviewPoint(source,action)
        val fresh = observe()
        if (fresh.pkg != source.pkg || fresh.window != source.window || fresh.operatorNeedsOwner(action,null)) throw ScreenChanged()
        checkTextPoint(fresh,point)
        requireBodyPointVisible(source.window,point)
        val previousEditor = inputMethod?.currentInputEditorInfo
        gesture(Path().apply { moveTo(point.x.toFloat(),point.y.toFloat()) },75)
        val binding = withTimeoutOrNull(2600) {
            var selected: EditorInfo? = null
            while (selected == null) {
                delay(80)
                val current = observe()
                if (current.pkg != source.pkg || current.window != source.window || current.operatorNeedsOwner(action,null)) throw ScreenChanged()
                val root = rootNow() ?: throw ScreenChanged()
                val editor = inputMethod?.currentInputEditorInfo ?: continue
                val focus = root.focusInputNow()
                if (focus?.isPassword == true || focus?.titleField() == true || editor.packageName != source.pkg ||
                    !ordinaryTextType(editor.inputType) || !ordinaryBodyMetadata(editor.hintText) || !ordinaryBodyMetadata(editor.fieldName)) continue
                val resource=if (editor.fieldId>0) runCatching { packageManager.getResourcesForApplication(source.pkg).getResourceName(editor.fieldId) }.getOrNull() else null
                if (resource!=null && (!ordinaryBodyMetadata(resource.substringAfterLast('/')) ||
                    current.nodes.values.any { it.viewIdResourceName==resource && !it.screenBounds().contains(point.x,point.y) })) continue
                val newParagraph=editor !== previousEditor && multilineTextType(editor.inputType)
                val matches=if (focus!=null) {
                    focus.windowId==source.window && focus.packageName?.toString()==source.pkg && focus.isEnabled &&
                        focus.screenBounds().contains(point.x,point.y) &&
                        (focus.ordinaryBodyField() || !focus.isInputField() && (newParagraph || focus.isEditorSurface() && multilineTextType(editor.inputType)))
                } else newParagraph && current.nodes.values.none { it.isFocused && it.isInputField() }
                if (matches) selected=editor
            }
            selected
        } ?: throw ManualAction(R.string.selected_cursor_missing)
        val method = inputMethod ?: throw ManualAction(R.string.selected_cursor_missing)
        val connection = method.currentInputConnection ?: throw ManualAction(R.string.selected_cursor_missing)
        val root = rootNow() ?: throw ScreenChanged()
        if (root.windowId != source.window || root.packageName?.toString()!=source.pkg || method.currentInputEditorInfo !== binding) throw ScreenChanged()
        val text = action.getString("text")
        val tail = text.takeLast(96)
        val prior = connection.surroundingIpc(tail.length, 0)
        val expected = prior?.takeIf { it.offset>=0 && it.selectionStart>=0 && it.selectionEnd>=0 }?.let { it.offset+minOf(it.selectionStart,it.selectionEnd)+text.length }
        if (method.currentInputEditorInfo !== binding) throw ScreenChanged()
        connection.commitTextIpc(text, 1)
        val verified = withTimeoutOrNull(1800) {
            while (true) {
                delay(90)
                if (method.currentInputEditorInfo !== binding) return@withTimeoutOrNull false
                val sample = connection.surroundingIpc(tail.length, 0) ?: continue
                val caret = sample.selectionEnd
                if (caret in tail.length..sample.text.length && sample.selectionStart == caret &&
                    sample.text.subSequence(caret-tail.length,caret).toString()==tail && (expected==null || sample.offset<0 || sample.offset+caret==expected)) break
            }
            true
        }
        if (verified!=true) throw ManualAction(R.string.body_unverified)
    } finally { activeBodyWindow=previous }
}

/**
 * beta.47: types into an ordinary input field through the keyboard connection, piece by piece, so a
 * chip/tag input gets each separator (comma, space, Enter) as its own input event and turns every
 * tag into a chip. ACTION_SET_TEXT was seen to merge "태그1,태그2,…" into one string on chip inputs
 * and Enter through the IME action button submitted the form instead of making a chip.
 * Nothing is sent unless the keyboard is bound to this package's field, and the text is verified to
 * be no longer sitting in the field as one unseparated string.
 */
@RequiresApi(33)
internal suspend fun AgentAccessibilityService.typeWithKeys(source: Observation, action: JSONObject, fieldId: String) {
    val text = action.getString("text")
    if (text.isEmpty() || text.length > 4000) throw ManualAction(R.string.no_field)
    val node = source.nodes[fieldId] ?: throw ScreenChanged()
    if (source.pkg.isEmpty() || node.isPassword || !node.isInputField()) throw ScreenChanged()
    enableComposerIme(true)
    fun bound(): Boolean {
        val info = inputMethod?.currentInputEditorInfo ?: return false
        return info.packageName == source.pkg && inputMethod?.currentInputConnection != null
    }
    suspend fun awaitBinding(timeout: Long): Boolean = withTimeoutOrNull(timeout) {
        while (!bound()) { unlocked(); delay(80) }
        true
    } == true
    var ready = awaitBinding(250)
    if (!ready) {
        node.performActionNow(AccessibilityNodeInfo.ACTION_FOCUS)
        ready = awaitBinding(700)
    }
    if (!ready) {
        val bounds = node.screenBounds()
        val point = Point(bounds.centerX(), bounds.centerY())
        if (bounds.isEmpty || !source.clearPoint(fieldId, point.x, point.y) || !bodyPointVisible(source.window, point)) throw ScreenChanged()
        gesture(Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }, 75)
        ready = awaitBinding(2200)
    }
    if (!ready) throw ManualAction(R.string.no_field)
    val connection = inputMethod?.currentInputConnection ?: throw ManualAction(R.string.no_field)
    val pieces = ArrayList<String>()
    val buffer = StringBuilder()
    for (ch in text) {
        if (ch == ',' || ch == ' ' || ch == '\n') {
            if (buffer.isNotEmpty()) { pieces.add(buffer.toString()); buffer.setLength(0) }
            pieces.add(ch.toString())
        } else buffer.append(ch)
    }
    if (buffer.isNotEmpty()) pieces.add(buffer.toString())
    if (pieces.size > 400) throw ManualAction(R.string.text_unconfirmed)
    for (piece in pieces) {
        val ok = if (piece == "\n") connection.sendKeyIpc(KeyEvent.KEYCODE_ENTER) else connection.commitTextIpc(piece, 1)
        if (!ok) throw ManualAction(R.string.text_unconfirmed)
        delay(if (piece == " " || piece == "," || piece == "\n") 110 else 45)
    }
    delay(220)
    if (node.refreshNow()) {
        val after = node.text?.toString().orEmpty()
        if (after.isNotEmpty() && after == text.trim() && (text.contains(',') || text.contains(' ') || text.contains('\n')))
            throw ManualAction(R.string.text_unconfirmed)
    }
}
