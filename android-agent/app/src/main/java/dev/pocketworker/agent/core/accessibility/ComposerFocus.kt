package dev.pocketworker.agent.core.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.res.Resources
import android.graphics.Point
import android.graphics.Rect
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import dev.pocketworker.agent.R

internal data class BodyFocusTarget(val point: Point, val field: AccessibilityNodeInfo? = null, val named: Boolean = false, val surface: AccessibilityNodeInfo? = null,
    val otherFields: List<AccessibilityNodeInfo> = emptyList()) {
    val otherFieldVisible get() = otherFields.isNotEmpty()
}

private data class VisibleNode(val path: String, val node: AccessibilityNodeInfo, val area: Rect)
private fun AccessibilityNodeInfo.buttonRole() = className.toString().endsWith("Button")

private fun VisibleNode.wrapsEditor(targets: List<VisibleNode>) = targets.any { target ->
    target.path.startsWith(path + ".") && !node.isPassword && !node.isCheckable && !node.titleField() &&
        (!node.isInputField() || node.ordinaryBodyField()) &&
        (!node.buttonRole() || target.node.ordinaryBodyField() || target.node.isEditorSurface())
}

private val otherField = Regex("""검색|댓글|태그|캡션|주소|링크|search|comment|caption|tags?|url|link""", RegexOption.IGNORE_CASE)

internal fun ordinaryBodyMetadata(value: CharSequence?) =
    value == null || bodyEditorInfo(value,null) && !otherField.containsMatchIn(value)

internal fun AccessibilityNodeInfo.ordinaryBodyField(): Boolean {
    val type = inputType
    val metadata = listOf(hintText, viewIdResourceName?.substringAfterLast('/'), contentDescription?.takeUnless { it == text })
    return isEnabled && isInputField() && !titleField() && (type == InputType.TYPE_NULL || ordinaryTextType(type)) &&
        metadata.all(::ordinaryBodyMetadata)
}

internal fun ordinaryTextType(input: Int) = input and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
    input and InputType.TYPE_MASK_VARIATION in setOf(InputType.TYPE_TEXT_VARIATION_NORMAL, InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT,
        InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE, InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE)

internal fun multilineTextType(input: Int) = input and (InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0

private fun localBodyTarget(view: Observation, root: AccessibilityNodeInfo): BodyFocusTarget? {
    val composer = view.cursorBody ?: return null
    if (view.nodes.values.none { it == composer.title }) return null
    val title = composer.title.screenBounds()
    val frame = root.screenBounds()
    val entries = ArrayList<VisibleNode>()
    var visited = 0
    fun collect(node: AccessibilityNodeInfo, path: String, depth: Int) {
        if (++visited > 900 || depth > 36 || !node.isVisibleToUser || node.packageName?.toString() != view.pkg) return
        val area = node.screenBounds()
        if (area.intersect(frame) && area.centerY() > title.bottom && node != composer.title && node.isEnabled) {
            entries.add(VisibleNode(path, node, area))
        }
        for (i in 0 until node.childCount) {
            if (visited > 900) break
            node.getChild(i)?.let { collect(it, "$path.$i", depth + 1) }
        }
    }
    collect(root, "r", 0)
    if (visited > 900) throw ManualAction(R.string.body_field_unconfirmed)
    val fields = entries.filter { !it.area.contains(title.centerX(), title.centerY()) && (it.node.isInputField() || it.node.isPassword) }
    val eligible = fields.filter { it.node.ordinaryBodyField() }
    fun deepest(items: List<VisibleNode>) = items.filter { item -> items.none { it.path.startsWith(item.path+".") && Rect.intersects(it.area,item.area) } }
    val editors = deepest(eligible)
    val labels = entries.filter { entry ->
        val n = entry.node
        n.hasBodyLabel() && !n.isPassword && !n.isCheckable && !n.className.toString().endsWith("Button") &&
            entry.area.top >= title.bottom && (!n.isInputField() || n.ordinaryBodyField())
    }
    val namedFields = editors.filter { it in labels }
    val prompts = deepest(labels.filter { !it.node.isInputField() && !it.node.isEditorSurface() })
    val choice = when {
        namedFields.size == 1 -> namedFields.single()
        namedFields.size > 1 || prompts.size > 1 -> throw ManualAction(R.string.body_field_unconfirmed)
        prompts.size == 1 -> prompts.single()
        editors.size == 1 && multilineTextType(editors.single().node.inputType) -> editors.single()
        fields.isNotEmpty() -> throw ManualAction(R.string.body_field_unconfirmed)
        else -> return null
    }
    val inset = minOf(choice.area.height() / 2, maxOf(4, title.height() / 3))
    val point = Point(choice.area.centerX(), choice.area.top + inset)
    if (point.y <= title.bottom) return null
    val underPrompt = editors.filter { it.area.contains(point.x, point.y) }
    val field = if (choice in editors) choice else underPrompt.singleOrNull()
    if (underPrompt.size > 1) throw ManualAction(R.string.body_field_unconfirmed)
    val targets = listOfNotNull(choice, field)
    val blocker = entries.asReversed().firstOrNull { hit ->
        val n = hit.node
        hit.path != choice.path && hit.path != field?.path && hit.area.contains(point.x, point.y) &&
            (n.isClickable || n.isCheckable || n.isInputField() || n.isPassword || n.buttonRole()) && !hit.wrapsEditor(targets)
    }
    if (blocker != null) throw BodyCovered(blocker.node)
    return BodyFocusTarget(point, field?.node, choice in labels)
}

@RequiresApi(33)
private fun <T> AgentAccessibilityService.withEditorDetails(view: Observation, read: (AccessibilityNodeInfo) -> T): T = synchronized(this) {
    val info = serviceInfo ?: throw ManualAction(R.string.enable_service)
    val flag = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
    val added = info.flags and flag == 0
    try {
        // beta.47: the whole editor tree read (getChild walk, focus lookups) runs on the IPC pool
        // with a hard limit, so a busy editor can never block the caller indefinitely.
        AccessibilityIpc.call("editor_details", EDITOR_DETAILS_TIMEOUT_MS) {
            if (added) applyServiceInfo(info.apply { flags = flags or flag })
            clearCache()
            unlocked()
            val root = rootNow() ?: throw ScreenChanged()
            if (root.windowId != view.window || root.packageName?.toString() != view.pkg) throw ScreenChanged()
            read(root)
        }
    } catch (e: AccessibilityIpc.HardTimeout) { throw ScreenChanged("editor details timeout: " + e.label) }
    finally {
        if (added) serviceInfo?.let { current -> applyServiceInfo(current.apply { flags = flags and flag.inv() }) }
        clearCache()
    }
}

private fun Rect.tinyEditor() = minOf(width(),height()) <= 4 * Resources.getSystem().displayMetrics.density

private data class BodyHits(val nodes: List<VisibleNode>, val otherFields: List<AccessibilityNodeInfo>)

private fun collectBodyHits(view: Observation, root: AccessibilityNodeInfo, point: Point): BodyHits {
    val screen = root.screenBounds()
    val title = view.cursorBody?.title
    val hits = ArrayList<VisibleNode>()
    val otherFields = ArrayList<AccessibilityNodeInfo>()
    var visited = 0
    fun walk(node: AccessibilityNodeInfo, path: String, depth: Int) {
        if (++visited > 900 || depth > 36) throw ManualAction(R.string.pointer_changed)
        if (node.packageName?.toString()!=view.pkg || !node.isVisibleToUser) return
        val area=node.screenBounds()
        if (area.contains(point.x,point.y)) hits.add(VisibleNode(path,node,area))
        else if (node != title && !area.tinyEditor() && Rect.intersects(area,screen) && (node.isInputField() || node.isPassword)) otherFields.add(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it,"$path.$i",depth+1) }
    }
    walk(root,"r",0)
    return BodyHits(hits, otherFields)
}

private fun webContentCover(view: Observation, hit: VisibleNode): Boolean {
    val n = hit.node
    val screen = view.body.optJSONArray("screenBounds") ?: return false
    val sw = screen.getInt(2) - screen.getInt(0)
    val sh = screen.getInt(3) - screen.getInt(1)
    val role = n.className?.toString().orEmpty()
    val web = view.inWebView(hit.path) || isWebBrowserPackage(view.pkg) || role.endsWith("WebView")
    val textLength = maxOf(n.text?.length ?: 0, n.contentDescription?.length ?: 0, n.hintText?.length ?: 0)
    return isWebContentBlock(web, role, n.isInputField(), n.isPassword, n.childCount, textLength,
        hit.area.width(), hit.area.height(), sw, sh)
}

private fun checkPointCover(view: Observation, hits: List<VisibleNode>, title: AccessibilityNodeInfo?, allowAnonymousHost: Boolean) {
    val fields = hits.filter { it.node.ordinaryBodyField() }
    val targets = fields.ifEmpty { hits.filter { it.node.isEnabled && it.node.isEditorSurface() } }
        .ifEmpty { hits.filter { it.node.isEnabled && it.node.hasBodyLabel() && !it.node.buttonRole() } }
    val blocker = hits.asReversed().firstOrNull { hit ->
        val n = hit.node
        when {
            n == title || n.titleField() || n.isPassword || n.isCheckable || n.isInputField() && !n.ordinaryBodyField() -> true
            hit.wrapsEditor(targets) -> false
            n.buttonRole() -> true
            !n.isClickable || n.isInputField() || n.isEditorSurface() || n.isScrollable || n.hasBodyLabel() -> false
            else -> !(allowAnonymousHost && (targets.isEmpty() && n.isFocusable && n.text.isNullOrBlank() && n.contentDescription.isNullOrBlank() ||
                webContentCover(view, hit)))
        }
    }
    if (blocker != null) throw BodyCovered(blocker.node)
    if (fields.count { field -> fields.none { it.path.startsWith(field.path + ".") } } > 1) throw ManualAction(R.string.body_field_unconfirmed)
}

@RequiresApi(33)
internal fun AgentAccessibilityService.checkTextPoint(view: Observation, point: Point) =
    withEditorDetails(view) { root -> checkPointCover(view, collectBodyHits(view, root, point).nodes, view.cursorBody?.title, allowAnonymousHost = true) }

private fun selectedTarget(view: Observation, root: AccessibilityNodeInfo, point: Point): BodyFocusTarget {
    val title = view.cursorBody?.title ?: throw ScreenChanged()
    val screen = root.screenBounds()
    if (!screen.contains(point.x,point.y) || point.y <= title.screenBounds().bottom) throw ManualAction(R.string.pointer_hint)
    val (hits, otherFields) = collectBodyHits(view, root, point)
    checkPointCover(view, hits, title, allowAnonymousHost = false)
    val fields = hits.filter { it.node.isInputField() }
    fun deepest(items: List<VisibleNode>): AccessibilityNodeInfo? {
        val leaves=items.filter { item -> items.none { it.path.startsWith(item.path+".") } }
        if (leaves.size>1) throw ManualAction(R.string.pointer_hint)
        return leaves.singleOrNull()?.node
    }
    val field=deepest(fields)
    val surface=deepest(hits.filter { it.node.isEditorSurface() })
    if (field==null && surface==null && hits.any { it.node.text?.isNotBlank()==true && !it.node.hasBodyLabel() }) throw ManualAction(R.string.pointer_hint)
    return BodyFocusTarget(point,field,hits.any { it.node.hasBodyLabel() },surface,otherFields)
}

@RequiresApi(33)
internal fun AgentAccessibilityService.selectedBodyTarget(view: Observation, point: Point): BodyFocusTarget =
    withEditorDetails(view) { selectedTarget(view,it,point) }

private fun AccessibilityNodeInfo.under(parent: AccessibilityNodeInfo) =
    generateSequence(this) { it.parent }.take(40).any { it == parent }

private fun liveBodyTarget(view: Observation, root: AccessibilityNodeInfo, target: BodyFocusTarget) =
    try { selectedTarget(view,root,target.point) } catch (e: BodyCovered) { throw e } catch (_: ManualAction) { null }

private fun fieldAtCursor(view: Observation, root: AccessibilityNodeInfo, target: BodyFocusTarget, editorId: String? = null,
    hit: () -> BodyFocusTarget? = { liveBodyTarget(view,root,target) }): AccessibilityNodeInfo? {
    val focus = root.focusInputNow()
    if (focus?.isPassword == true || focus?.titleField() == true || focus?.isInputField() == true && !focus.ordinaryBodyField()) return null
    val original = target.field
    if (original != null && focus != null && focus.ordinaryBodyField() && focus.under(original)) return focus
    val live = hit()
    val atPoint = live?.field
    val boundAtPoint = editorId != null && atPoint?.viewIdResourceName == editorId &&
        root.findByViewIdNow(editorId).filter { it.isVisibleToUser && it.isInputField() }.singleOrNull() == atPoint
    if (atPoint != null && (atPoint.isFocused || boundAtPoint) && (focus == null || atPoint.under(focus))) {
        if (original == null || atPoint.under(original) || !original.refreshNow() || !original.isVisibleToUser || original.screenBounds().isEmpty) return atPoint
    }
    if (focus == null || original != null) return null
    if (target.surface != null && focus.under(target.surface) &&
        (focus == target.surface || focus.screenBounds().contains(target.point.x,target.point.y))) return focus
    return focus.takeIf { it.ordinaryBodyField() && it.screenBounds().contains(target.point.x,target.point.y) && live != null && atPoint == it }
}

@RequiresApi(33)
internal fun AgentAccessibilityService.pointFocus(view: Observation, target: BodyFocusTarget, editorId: String?): PointFocus =
    withEditorDetails(view) { root ->
        val live by lazy(LazyThreadSafetyMode.NONE) { liveBodyTarget(view,root,target) }
        val candidate = fieldAtCursor(view,root,target,editorId) { live }
        val peers = target.otherFields + live?.otherFields.orEmpty()
        val focus = root.focusInputNow()
        if (peers.any { it.isFocused || focus?.under(it) == true ||
                editorId != null && it.viewIdResourceName == editorId && candidate?.viewIdResourceName != editorId }) {
            return@withEditorDetails PointFocus.OTHER_FIELD
        }
        if (candidate != null && (candidate != target.surface || peers.none { it.under(candidate) })) return@withEditorDetails PointFocus.FIELD
        if (live == null) {
            val p = target.point
            val resizedForIme = !root.screenBounds().contains(p.x,p.y) && currentWindows().any { win ->
                win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && Rect().also(win::getBoundsInScreen).contains(p.x,p.y)
            }
            if (!resizedForIme) return@withEditorDetails PointFocus.CONFLICT
        }
        if (focus == null) return@withEditorDetails if (peers.isEmpty()) PointFocus.HOST else PointFocus.CONFLICT
        if (focus == view.cursorBody?.title) return@withEditorDetails if (peers.isEmpty()) PointFocus.TITLE else PointFocus.CONFLICT
        if (focus.titleField() || focus.isPassword || focus.isCheckable ||
            !ordinaryBodyMetadata(focus.hintText) || !ordinaryBodyMetadata(focus.viewIdResourceName?.substringAfterLast('/'))) return@withEditorDetails PointFocus.CONFLICT
        val bounds = focus.screenBounds()
        val hidden = !focus.isVisibleToUser || bounds.tinyEditor() || !Rect.intersects(bounds,root.screenBounds())
        if (focus.isInputField() && (!focus.ordinaryBodyField() || !hidden)) return@withEditorDetails PointFocus.CONFLICT
        val surface = target.surface
        if (hidden && surface != null && live?.surface == surface && focus != surface && focus.under(surface) && peers.none { it.under(surface) }) {
            return@withEditorDetails PointFocus.EDITOR_PROXY
        }
        if (peers.isEmpty() && (focus == root || hidden || !focus.isInputField() && bounds.contains(target.point.x,target.point.y))) PointFocus.HOST else PointFocus.CONFLICT
    }

internal enum class PointFocus { FIELD, EDITOR_PROXY, HOST, TITLE, OTHER_FIELD, CONFLICT }

@RequiresApi(33)
internal fun AgentAccessibilityService.confirmSelectedBody(view: Observation, target: BodyFocusTarget, text: String, keyboardVerified: Boolean): Boolean {
    if (!observe().sameCursorComposer(view, requireTitle = false)) return false
    return withEditorDetails(view) { root ->
        val field = fieldAtCursor(view,root,target) ?: root.focusInputNow()?.takeIf {
            keyboardVerified && it.ordinaryBodyField() && (!it.isVisibleToUser || it.screenBounds().tinyEditor() || !Rect.intersects(it.screenBounds(),root.screenBounds()))
        } ?: return@withEditorDetails false
        if (!field.ordinaryBodyField() || field.isShowingHintText) return@withEditorDetails false
        val value = field.text?.toString() ?: return@withEditorDetails false
        val end = field.textSelectionEnd
        value == text || end in text.length..value.length && value.regionMatches(end-text.length,text,0,text.length)
    }
}

@RequiresApi(33)
internal fun AgentAccessibilityService.detailedBodyTarget(view: Observation): BodyFocusTarget? =
    withEditorDetails(view) { localBodyTarget(view, it) }

@RequiresApi(33)
internal fun AgentAccessibilityService.focusNextBody(source: Observation, target: BodyFocusTarget?): Boolean {
    val expected = target?.field ?: return false
    return withEditorDetails(source) { root ->
        val title = source.cursorBody?.title ?: return@withEditorDetails false
        if (root.focusInputNow() != title) return@withEditorDetails false
        val next = localBodyTarget(source, root) ?: return@withEditorDetails false
        val field = next.field ?: return@withEditorDetails false
        val focus = AccessibilityNodeInfo.AccessibilityAction.ACTION_FOCUS
        field == expected && field.ordinaryBodyField() && field.isFocusable && focus in field.actionList &&
            bodyPointVisible(source.window, next.point) && field.performActionNow(focus.id)
    }
}

@RequiresApi(33)
internal suspend fun AgentAccessibilityService.fillFocusedEmptyBody(source: Observation, target: BodyFocusTarget?, text: String, selected: Boolean = false): Boolean {
    target ?: return false
    val fresh = observe()
    if (!fresh.sameCursorComposer(source, requireTitle = false)) throw ScreenChanged()
    val field = withEditorDetails(source) { root ->
        val candidate = if (selected) fieldAtCursor(source,root,target) else {
            localBodyTarget(source, root)?.field?.takeIf { it == target.field && root.focusInputNow() == it }
        } ?: return@withEditorDetails null
        if (!candidate.refreshNow() || !candidate.isFocused || !candidate.ordinaryBodyField() || !candidate.supportsSetText() ||
            !ordinaryTextType(candidate.inputType) && !(selected && candidate.inputType == InputType.TYPE_NULL && candidate.hasBodyLabel()) ||
            !candidate.isShowingHintText && !candidate.text.isNullOrEmpty() || !bodyPointVisible(source.window,target.point)) return@withEditorDetails null
        val keyboard = inputMethod?.currentInputEditorInfo
        if (keyboard?.packageName == source.pkg && keyboard.inputType != InputType.TYPE_NULL && !ordinaryTextType(keyboard.inputType)) return@withEditorDetails null
        val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        candidate.performActionNow(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        candidate
    } ?: return false
    val confirmed = kotlinx.coroutines.withTimeoutOrNull(1800) {
        while (true) {
            val matches = try { withEditorDetails(source) {
                field.refreshNow() && field.isVisibleToUser && field.ordinaryBodyField() && field.text?.toString() == text
            } } catch (_: ScreenChanged) { throw ManualAction(R.string.body_unverified) }
            if (matches) break
            kotlinx.coroutines.delay(90)
        }
        true
    }
    if (confirmed != true) throw ManualAction(R.string.body_unverified)
    return true
}
