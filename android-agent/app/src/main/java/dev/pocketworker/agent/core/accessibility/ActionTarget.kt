package dev.pocketworker.agent.core.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

internal class ScreenChanged(reason: String = "Target could not be matched on the current screen") : Exception(reason)

internal fun AccessibilityNodeInfo.screenBounds() = Rect().also(::getBoundsInScreen)

private fun String.containsNode(other: String) = other == this || other.startsWith("$this.")

internal fun intendedNodeId(action: JSONObject, view: Observation): String? {
    action.optString("nodeId").takeIf { it.isNotEmpty() }?.let { return it }
    if (action.optString("type") != "CLICK" || !action.has("x") || !action.has("y")) return null
    val hits = view.nodes.filterValues { it.isClickable && it.screenBounds().contains(action.getInt("x"), action.getInt("y")) }
    val innermost = hits.keys.filter { id -> hits.keys.none { other -> id != other && id.containsNode(other) } }
    return innermost.singleOrNull()
}

internal data class ClickControl(val id: String, val label: String)

private val buttonSuffix = Regex("""\s+(?:버튼|button)$""", RegexOption.IGNORE_CASE)
private val draftLabel = Regex("""(?:임시\s*저장(?:하기)?|save(?: as)? draft)""", RegexOption.IGNORE_CASE)
private fun labelKey(value: String) = value.trim().replace(buttonSuffix, "").lowercase()
internal fun isDraftLabel(value: String) = draftLabel.matches(labelKey(value))

private fun AccessibilityNodeInfo.labels() =
    listOfNotNull(text?.toString(), contentDescription?.toString()).filter { it.isNotBlank() }

internal fun Observation.clickControl(id: String): ClickControl? {
    if (id !in nodes) return null
    var hostId = id
    while (hostId.isNotEmpty()) {
        val node = nodes[hostId]
        if (node != null) {
            if (!node.isEnabled || !node.isVisibleToUser || node.isPassword) return null
            if (node.isClickable || AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK in node.actionList) break
            if (node.isEditable || node.isScrollable) return null
        }
        hostId = hostId.substringBeforeLast('.', "")
    }
    val host = nodes[hostId] ?: return null
    host.labels().firstOrNull()?.let { return ClickControl(hostId, it) }
    if (host.isEditable || host.isScrollable || body.optBoolean("truncated") || !clearCenter(hostId)) return null
    val bounds = host.screenBounds()
    val labels = linkedSetOf<String>()
    for ((childId, child) in nodes) {
        if (!childId.startsWith("$hostId.")) continue
        if (child.isClickable || child.isEditable || child.isScrollable || child.isPassword ||
            AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK in child.actionList) return null
        val raw = child.labels()
        if (raw.isEmpty()) continue
        if (!child.isEnabled || !child.isVisibleToUser || !bounds.contains(child.screenBounds()) || !clearCenter(childId)) return null
        labels.addAll(raw)
    }
    val first = labels.firstOrNull() ?: return null
    if (labels.all { labelKey(it) == labelKey(first) }) return ClickControl(hostId, first)
    val combined = labels.joinToString(" ")
    if (isRewardAction(combined)) return ClickControl(hostId, combined)
    val draft = labels.firstOrNull(::isDraftLabel) ?: return null
    if (!labels.all { isDraftLabel(it) || labelKey(it) in setOf("저장", "save") }) return null
    return ClickControl(hostId, draft)
}

internal data class ControlIdentity(
    val resource: String?, val role: String?, val text: String?, val description: String?, val hint: String?,
    val clickable: Boolean, val editable: Boolean, val scrollable: Boolean,
    val checkable: Boolean, val checked: Boolean, val selected: Boolean
)

internal fun AccessibilityNodeInfo.identity() = ControlIdentity(
    viewIdResourceName, className?.toString(), text?.toString(), contentDescription?.toString(), hintText?.toString(),
    isClickable, isEditable, isScrollable, isCheckable, isChecked, isSelected
)

internal fun Observation.rowLabels(id: String): List<String>? {
    val root = rows[id] ?: return null
    return nodes.filterKeys { root.containsNode(it) }.values.flatMap { node ->
        listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
    }
}

private fun Observation.equivalentIds(id: String, source: Observation): List<String> {
    val original = source.nodes[id] ?: throw ScreenChanged()
    val identity = original.identity()
    val row = source.rowLabels(id)
    val inherited = original.isClickable && original.labels().isEmpty()
    val label = if (inherited) source.clickControl(id)?.label else null
    return nodes.filter { (key, node) ->
        node.identity() == identity && rowLabels(key) == row && (!inherited || clickControl(key)?.label == label)
    }.keys.toList()
}

internal fun Observation.clearCenter(id: String): Boolean {
    val rect = nodes[id]?.screenBounds() ?: return false
    if (rect.isEmpty) return false
    return clearPoint(id, rect.centerX(), rect.centerY())
}

// Paths start with the window prefix: "r" for the active window and "r~N" for another window
// of the same app that was walked with the observation. A window with a higher layer draws above.
private fun windowPrefix(path: String) = path.substringBefore('.')

// True when the node or one of its ancestors is a WebView node of the walked tree.
internal fun Observation.inWebView(id: String): Boolean {
    if (webPaths.isEmpty()) return false
    var cut = id
    while (true) {
        if (cut in webPaths) return true
        val dot = cut.lastIndexOf('.')
        if (dot < 0) return false
        cut = cut.substring(0, dot)
    }
}

private fun Observation.drawsAbove(id: String, other: String): Boolean {
    val here = windowPrefix(id)
    val there = windowPrefix(other)
    if (here != there) {
        val front = windowOrder[here] ?: return false
        val back = windowOrder[there] ?: return false
        return front > back
    }
    var index=0
    while (index<id.length && index<other.length && id[index]==other[index]) index++
    val parentEnd=id.lastIndexOf('.',index-1)
    val start=parentEnd+1
    fun sibling(path: String): Int {
        val next=path.indexOf('.',start)
        return drawingOrder[if (next<0) path else path.substring(0,next)] ?: 0
    }
    val front=sibling(id)
    val back=sibling(other)
    return front>0 && back>0 && front>back
}

internal fun Observation.clearPoint(id: String, x: Int, y: Int) = nodes.none { (other, node) ->
    !other.containsNode(id) && !id.containsNode(other) && node.screenBounds().contains(x, y) && !drawsAbove(id,other)
}

internal fun Observation.primaryScrollId(): String? {
    val bounds = body.optJSONArray("screenBounds") ?: return null
    val x = (bounds.getInt(0) + bounds.getInt(2)) / 2
    val y = (bounds.getInt(1) + bounds.getInt(3)) / 2
    val candidates = nodes.filterValues { it.isScrollable && it.isEnabled && it.screenBounds().contains(x, y) }.keys
    return candidates.singleOrNull()
}

private fun Observation.navigationControls() = nodes.values.filter {
    it.isClickable || it.isEditable || it.isScrollable
}.map { it.identity() to it.screenBounds() }

internal fun revalidateAction(action: JSONObject, before: Observation, now: Observation): JSONObject {
    val type = action.getString("type")
    if (type == "LAUNCH_APP") return action
    if (before.pkg.isEmpty() || before.pkg != now.pkg || before.window != now.window) throw ScreenChanged()
    if (type in setOf("TYPE_BODY", "DELETE_CHARS", "REPLACE_TEXT", "KEY", "MOVE_CURSOR", "SELECT_TEXT", "SELECT_RANGE")) {
        if (now.cursorBody == null || !now.sameCursorComposer(before, true)) throw ScreenChanged()
        return action
    }
    if (type in setOf("TYPE_AT_POINT","POINTER_TAP","ENTER")) {
        if (before.panes != now.panes || now.operatorNeedsOwner(action,null)) throw ScreenChanged()
        if (type=="ENTER") {
            val old = before.focusedEditor ?: before.enterField()
            val current = now.focusedEditor ?: now.enterField()
            if (old != current) throw ScreenChanged()
        }
        return action
    }
    if (before.fingerprint == now.fingerprint) return action
    if (before.panes != now.panes || before.body.optJSONArray("screenBounds")?.toString() != now.body.optJSONArray("screenBounds")?.toString()) throw ScreenChanged()
    if (type in setOf("SCROLL", "BACK", "HOME")) {
        if (type == "SCROLL") {
            val oldId = before.primaryScrollId()
            val newId = now.primaryScrollId()
            if (oldId != null && newId != null) {
                val old = before.nodes.getValue(oldId)
                val current = now.nodes.getValue(newId)
                if (old == current && old.identity() == current.identity() && old.screenBounds() == current.screenBounds() &&
                    before.clearCenter(oldId) && now.clearCenter(newId)) return action
            }
        }
        val controls = before.navigationControls()
        if (before.body.optBoolean("truncated") || now.body.optBoolean("truncated") || controls.isEmpty() || controls != now.navigationControls()) throw ScreenChanged()
        return action
    }
    if (type != "CLICK" && type != "TYPE" && type != "TYPE_KEYS") throw ScreenChanged()
    val oldId = intendedNodeId(action, before) ?: throw ScreenChanged()
    val original = before.nodes[oldId] ?: throw ScreenChanged()
    if (!original.isEnabled) throw ScreenChanged()
    if (type=="TYPE" && before.bodyAnchor?.id==oldId) {
        now.hydratedBody(before,oldId)?.let { body -> return JSONObject(action.toString()).put("nodeId",body) }
        if (now.bodyAnchor?.id==oldId && now.nodes[oldId]==original) return action
    }
    if (before.equivalentIds(oldId, before).size!=1) throw ScreenChanged()
    val newId = now.equivalentIds(oldId, before).singleOrNull() ?: throw ScreenChanged()
    if (type == "CLICK" && before.clickControl(oldId)?.label != now.clickControl(newId)?.label) throw ScreenChanged()
    val current = now.nodes.getValue(newId)
    val anchor = if (type=="TYPE" && before.bodyAnchor?.id==oldId) now.bodyAnchor?.takeIf { it.id==newId } else null
    if (!current.isEnabled || !current.isVisibleToUser || (anchor==null && !now.clearCenter(newId))) throw ScreenChanged()
    if (original != current && (original.viewIdResourceName.isNullOrBlank() ||
            before.body.optBoolean("truncated") || now.body.optBoolean("truncated"))) throw ScreenChanged()
    if (type == "TYPE" && (current.isPassword || (!current.isInputField() && !(oldId==before.bodyAnchor?.id && newId==now.bodyAnchor?.id)))) throw ScreenChanged()
    if (type == "TYPE_KEYS" && (current.isPassword || !current.isInputField())) throw ScreenChanged()
    return JSONObject(action.toString()).apply {
        remove("x")
        remove("y")
        put("nodeId", newId)
    }
}
