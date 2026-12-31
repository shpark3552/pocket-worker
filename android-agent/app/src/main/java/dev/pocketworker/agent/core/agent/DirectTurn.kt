package dev.pocketworker.agent.core.agent

import dev.pocketworker.agent.core.accessibility.CURSOR_KEYS
import dev.pocketworker.agent.core.accessibility.NamedApps
import dev.pocketworker.agent.R
import dev.pocketworker.agent.core.accessibility.Observation
import dev.pocketworker.agent.core.accessibility.clearCenter
import dev.pocketworker.agent.core.accessibility.clickControl
import dev.pocketworker.agent.core.accessibility.isDraftLabel
import dev.pocketworker.agent.core.accessibility.isDraftDeleteLabel
import dev.pocketworker.agent.core.accessibility.isPublishLabel
import dev.pocketworker.agent.core.accessibility.draftDeleteScreen
import dev.pocketworker.agent.core.accessibility.writingLabel
import dev.pocketworker.agent.tr
import org.json.JSONArray
import org.json.JSONObject

internal class DirectTurn(private val view: Observation, private val app: String?, private val phoneApps: Map<String, String>? = null,
    pointAtBody: Boolean = false) {
    private val controls = linkedMapOf<String, Pair<String, String>>()
    private val text = linkedSetOf<String>()
    private val inApp = if (phoneApps == null) view.pkg == app else view.pkg in phoneApps
    private val draftDelete = view.draftDeleteScreen()
    private val approvalButton = Regex("승인(?:하고 계속)?|approve(?: and continue)?",RegexOption.IGNORE_CASE)

    init {
        val nodes = view.body.optJSONArray("nodes") ?: JSONArray()
        val items = (0 until nodes.length()).map(nodes::getJSONObject)
        val clickable = items.filter { it.optBoolean("clickable") }.map { it.getString("id") }.toSet()
        val editors = items.filter { it.optBoolean("editable") }.map { it.getString("id") }.toSet()
        val bodyId = view.bodyAnchor?.id
        val candidates = linkedMapOf<String, Pair<String,String>>()
        if (inApp) for (item in items) {
            val id = item.getString("id")
            if ((id != bodyId && !view.clearCenter(id)) || view.nodes[id]?.isEnabled==false) continue
            val field = id == bodyId || id in editors
            if (id!=bodyId && (if (field) editors.any { it.startsWith("$id.") } else editors.any { id.startsWith("$it.") })) continue
            val label = if (field) {
                val n=view.nodes[id]
                n?.hintText?.toString().orEmpty().ifBlank { n?.labeledBy?.text?.toString().orEmpty() }
                    .ifBlank { if(id==bodyId) tr(R.string.post_body) else n?.let(::writingLabel).orEmpty() }
                    .ifBlank { item.optString("description").takeUnless { it == item.optString("text") }.orEmpty() }.ifBlank {
                    item.optString("resourceId").substringAfterLast('/').ifBlank { "Text field" }
                }
            } else if (id in clickable) {
                view.clickControl(id)?.label ?: continue
            } else {
                if (clickable.any { id.startsWith("$it.") }) continue
                item.optString("text").ifBlank { item.optString("description") }
            }
            if (label.isBlank() || approvalButton.matches(label.trim())) continue
            if (field || id in clickable) {
                candidates[id]=(if (field) "field" else "tap") to label.take(80)
            } else if (text.size<8) text.add(label.take(100))
        }
        // beta.46: 32 was too small for Chrome's desktop editor (toolbar + page + publish panel).
        // Fields and controls of an overlay window (popup/dialog) come first, then publish/draft
        // buttons, then the rest in tree order.
        fun priority(entry: Map.Entry<String, Pair<String, String>>): Int {
            val (id, value) = entry
            val (kind, label) = value
            return when {
                kind == "field" -> 0
                '~' in id.substringBefore('.') -> 1
                isDraftLabel(label) || isPublishLabel(label) || (draftDelete && isDraftDeleteLabel(label)) -> 2
                else -> 3
            }
        }
        val offered = if (candidates.size <= MAX_DIRECT_CONTROLS) candidates.entries.toList() else candidates.entries.sortedBy(::priority).take(MAX_DIRECT_CONTROLS)
        for ((id,control) in offered) controls[id]=control
    }

    companion object {
        internal const val MAX_DIRECT_CONTROLS = 96
    }

    private val bodyField = view.bodyAnchor?.id?.takeIf { controls[it]?.first == "field" }
    private val visualBody = pointAtBody && inApp && phoneApps != null && view.cursorBody != null
    // Typing through the title field needs the composer's title node. Cursor edits (delete/replace)
    // still work when the title was scrolled away and the focused body is the anchor.
    private val cursorBodyOffered = inApp && phoneApps != null && view.cursorBody?.titleVisible == true && (bodyField == null || visualBody)
    private val cursorEditOffered = inApp && phoneApps != null && view.cursorBody != null

    fun packet() = JSONObject().put("turnId",view.id).put("inApp",inApp).put("text",JSONArray(text.toList()))
        .put("controls",JSONArray(controls.filterKeys { !visualBody || it != bodyField }.map { (id, value) ->
            JSONObject().put("id",id).put("kind",value.first).put("label",value.second)
        })).apply {
            if (cursorBodyOffered) put("bodyInput", true)
            if (cursorEditOffered) put("editText", true)
            if (phoneApps != null && inApp) put("currentApp", phoneApps.getValue(view.pkg))
            if (phoneApps != null && !inApp) put("apps", JSONArray(NamedApps.chooser(phoneApps)))
        }

    fun action(raw: JSONObject, localized: (Int) -> String): JSONObject {
        val out = JSONObject()
        val type = raw.getString("type")
        val status = when (type) {
            "OPEN" -> { require(phoneApps == null && !inApp); out.put("type","LAUNCH_APP").put("package",requireNotNull(app)); R.string.direct_open }
            "OPEN_APP" -> {
                val pkg = NamedApps.resolveExact(raw.getString("name"), requireNotNull(phoneApps))
                if (pkg == null) {
                    out.put("type","WAIT").put("ms",100)
                    R.string.direct_app_unavailable
                } else {
                    out.put("type","LAUNCH_APP").put("package",pkg)
                    R.string.direct_open
                }
            }
            "HOME" -> { require(phoneApps != null && inApp); out.put("type",type); R.string.direct_home }
            "TYPE_BODY" -> {
                require(cursorBodyOffered)
                if (bodyField == null) out.put("type", type) else out.put("type","TYPE").put("nodeId",bodyField)
                out.put("text",raw.getString("text"))
                R.string.direct_body
            }
            "DELETE_CHARS" -> {
                require(cursorEditOffered)
                out.put("type", type).put("count", raw.getInt("count"))
                R.string.direct_delete
            }
            "REPLACE_TEXT" -> {
                require(cursorEditOffered)
                out.put("type", type).put("find", raw.getString("find")).put("replace", raw.getString("replace"))
                R.string.direct_replace
            }
            "KEY" -> {
                require(cursorEditOffered && raw.optString("key") in CURSOR_KEYS)
                out.put("type", type).put("key", raw.getString("key"))
                R.string.direct_key
            }
            "MOVE_CURSOR" -> {
                require(cursorEditOffered && raw.optString("find").isNotEmpty())
                out.put("type", type).put("find", raw.getString("find"))
                if (raw.optBoolean("before")) out.put("before", true)
                R.string.direct_move
            }
            "SELECT_TEXT" -> {
                require(cursorEditOffered && raw.optString("find").isNotEmpty())
                out.put("type", type).put("find", raw.getString("find"))
                R.string.direct_select
            }
            "SELECT_RANGE" -> {
                require(cursorEditOffered && raw.optString("from").isNotEmpty() && raw.optString("to").isNotEmpty())
                out.put("type", type).put("from", raw.getString("from")).put("to", raw.getString("to"))
                R.string.direct_select_range
            }
            "CLICK", "TYPE" -> {
                val id = raw.getString("nodeId")
                require(inApp && controls[id]?.first == if (type=="TYPE") "field" else "tap")
                out.put("type",type).put("nodeId",id)
                if (type=="TYPE") out.put("text",raw.getString("text"))
                if (type=="TYPE") R.string.direct_type else R.string.direct_click
            }
            "TYPE_KEYS" -> {
                // beta.47: keyboard-typed field text (chip/tag separators).
                val id = raw.getString("nodeId")
                require(phoneApps != null && inApp && controls[id]?.first == "field")
                out.put("type","TYPE_KEYS").put("nodeId",id).put("text",raw.getString("text"))
                R.string.direct_type_keys
            }
            "SCROLL" -> { require(inApp); out.put("type",type).put("dir",raw.getString("dir")); R.string.direct_scroll }
            "BACK" -> { require(inApp); out.put("type",type); R.string.direct_back }
            "REFRESH" -> { out.put("type","WAIT").put("ms",100); R.string.direct_refresh }
            "DONE" -> { out.put("type",type).put("result",raw.getString("result")); R.string.direct_done }
            else -> throw IllegalArgumentException("Invalid direct action")
        }
        return out.put("display_status",localized(status))
    }
}
