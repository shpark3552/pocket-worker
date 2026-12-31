package dev.pocketworker.agent.core.accessibility

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import dev.pocketworker.agent.R
import kotlin.math.abs

private data class TapAnchor(val role: String, val resource: String?, val label: String?, val bounds: Rect, val interactive: Boolean) {
    fun samePlace(other: TapAnchor, tolerance: Int): Boolean {
        if (role != other.role || abs(bounds.left - other.bounds.left) > tolerance || abs(bounds.top - other.bounds.top) > tolerance ||
            abs(bounds.right - other.bounds.right) > tolerance || abs(bounds.bottom - other.bounds.bottom) > tolerance) return false
        return when {
            resource != null || other.resource != null -> resource == other.resource
            else -> label == other.label
        }
    }
}

private class TapGuard(
    val bounds: Rect, val role: String, val risk: ControlRisk, val path: String,
    val row: Rect? = null, val source: Rect = bounds, val container: Boolean = false,
    val rewardPrompt: Boolean = false, val offerWarning: Boolean = false,
    val label: String? = null, val draftCandidate: Boolean = false
) {
    val childButtons = mutableListOf<Rect>()
    fun inheritedAt(point: Point) = container || !source.contains(point.x, point.y) ||
        childButtons.any { it.contains(point.x,point.y) }
}

private data class Navigation(val bounds: Rect, val path: String, val dismiss: Boolean)

internal class VerifiedTap(val bounds: Rect, val risk: ControlRisk, val row: RewardRow, val evidence: String)

internal class PointerBlocked(risk: ControlRisk, role: String, bounds: Rect, live: Boolean, ocr: Boolean = false,
                              stopOnLive: Boolean = true) :
    ManualAction(when (risk) {
        ControlRisk.OFFER, ControlRisk.READOUT -> R.string.pointer_readout
        ControlRisk.AMOUNT -> if (ocr) R.string.pointer_ocr_uncertain else R.string.pointer_amount
        ControlRisk.INCOMPLETE -> R.string.pointer_frame_unavailable
        ControlRisk.PROMPT -> R.string.pointer_held
        ControlRisk.PROTECTED -> if (live && stopOnLive) R.string.direct_local_step else R.string.pointer_protected
    }) {
    // A preview rejection happens before dispatch. It can never terminate a session.
    val stopSession = live && risk == ControlRisk.PROTECTED && stopOnLive
    private val source = role.substringAfterLast('.').takeIf { it.matches(Regex("[a-zA-Z][a-zA-Z0-9_$]{0,35}")) } ?: "View"
    val detail = "${if (live) "LIVE" else "PREVIEW"}/${risk.name}${if (ocr) "/OCR" else ""} · $source ${bounds.toShortString()}"
}

internal class PointerLayout private constructor(
    private val anchors: List<TapAnchor>, private val blocked: List<TapGuard>, private val colors: IntArray,
    private val crops: Map<Rect, RewardRow>, private val navigation: List<Navigation>,
    private val window: Rect, private val benefits: Boolean, private val transaction: Boolean
) {
    companion object {
        private const val columns = 18
        private const val rows = 32

        fun read(root: AccessibilityNodeInfo, view: Observation, bitmap: Bitmap, capture: RewardCapture): PointerLayout? {
            val anchors = mutableListOf<TapAnchor>()
            val blocked = mutableListOf<TapGuard>()
            val navigation = mutableListOf<Navigation>()
            val captions = mutableListOf<Pair<Rect, String>>()
            // Every label this raw walk sees, so the draft-cleanup decision never depends on a
            // truncated summary or on the observation summary node budget.
            val rawLabels = ArrayList<String>()
            val window = capture.window
            fun isRow(bounds: Rect) = bounds.width() >= 32 && bounds.height() in 24..(window.height() / 4) &&
                bounds.height() <= window.width() / 2 && window.contains(bounds)
            var visited = 0
            val composer = view.allowsPublishConfirmation()
            val confirm = view.confirmPrompts()
            val finalPublish = view.publishPanelOpen()
            var draftDelete = false
            fun visit(node: AccessibilityNodeInfo, path: String, parentButton: Rect?, parentReward: Boolean, depth: Int, parentRow: Rect?, insideWeb: Boolean): Boolean {
                if (++visited > 2400 || depth > 52 || node.packageName?.toString() != view.pkg) return false
                if (!node.isVisibleToUser) return true
                val bounds = node.screenBounds()
                val role = node.className?.toString().orEmpty()
                // Web page content (Chrome desktop sites and in-app WebViews) is guarded by its own
                // controls, not by the aggregated text of the page block behind them (beta.46).
                val web = insideWeb || role.endsWith("WebView") || isWebBrowserPackage(view.pkg)
                val interactive = node.isClickable || node.isCheckable || node.isInputField() || node.isPlaybackSurface()
                val startsButton = (node.isClickable || node.isCheckable) && !node.isScrollable
                val button = if (startsButton) bounds else parentButton
                val row = if (!node.isScrollable && isRow(bounds) && bounds.width() >= window.width() / 5 &&
                    node.childCount > 0 && (!startsButton || bounds.width() >= window.width()*3/5)) bounds else parentRow
                val reward = if (startsButton) {
                    node.text?.toString()?.let(::isRewardAction) == true ||
                        node.contentDescription?.toString()?.let(::isRewardAction) == true ||
                        view.nodes[path] == node && view.clickControl(path)?.label?.let(::isRewardAction) == true
                } else parentReward
                val resource = node.viewIdResourceName?.substringAfterLast('/')
                val label = (node.contentDescription ?: node.text ?: node.hintText)?.toString()?.trim()?.takeIf(String::isNotEmpty)
                if (rawLabels.size < 4000) {
                    for (s in listOfNotNull(node.text, node.contentDescription, node.hintText)) {
                        if (s.isNotBlank()) rawLabels.add(s.toString())
                    }
                    node.paneTitle?.let { if (it.isNotBlank()) rawLabels.add(it.toString()) }
                }
                if (!bounds.isEmpty && (interactive || resource != null || label != null || node.isScrollable)) {
                    anchors.add(TapAnchor(role, resource, label, bounds, interactive))
                    val ownCaptions = listOfNotNull(node.contentDescription, node.text, node.hintText).map { it.toString().buttonCaption() }
                    val draftCandidate = ownCaptions.any { isDraftDeleteLabel(it) }
                    if (!node.isInputField() && !node.isPassword) {
                        for (s in listOfNotNull(node.text, node.contentDescription, node.hintText)) {
                            if (s.isNotBlank()) captions.add(bounds to s.toString())
                        }
                    }
                    val editable = node.isInputField()
                    val clickAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK in node.actionList
                    // beta.47: dialog context comes from the observation snapshot (paths match the live
                    // walk), so controlRisk does not climb live parent/child IPC inside the layout read.
                    val known = path in view.nodes
                    val promptCtx = if (known) view.confirmPromptAround(path) else null
                    val editCtx = if (known && view.pkg == BLOG_APP_PACKAGE) view.editDialogContextAround(path) else null
                    val risk = node.controlRisk(composer, confirm, reward, draftDelete, view.pkg == BLOG_APP_PACKAGE, finalPublish, promptCtx, editCtx)
                    val bottom = bounds.centerY() >= window.top + window.height() * 4 / 5
                    val name = label ?: if (startsButton) view.clickControl(path)?.label else null
                    val dismiss = ordinaryNavigation(name, resource, bottom = false)
                    val ordinary = startsButton && risk == null && node.isEnabled && !node.isInputField() &&
                        (!node.isCheckable || hidePopup(name.orEmpty())) && bounds.height() <= window.height() / 6 &&
                        (dismiss || bounds.width() <= window.width() * 2 / 5 && ordinaryNavigation(name, resource, bottom))
                    if (ordinary) navigation.add(Navigation(bounds, path, dismiss))
                    if (startsButton && risk == null && name == null && node.isEnabled && !node.isCheckable &&
                        !node.isInputField() && parentButton != null && parentButton != bounds && parentButton.contains(bounds)) {
                        blocked.lastOrNull { it.risk == ControlRisk.PROTECTED && it.bounds == parentButton &&
                            path.startsWith(it.path + ".") }?.childButtons?.add(bounds)
                    }
                    if (risk != null) {
                        val area = if (risk == ControlRisk.READOUT) bounds else button ?: bounds
                        val rewardPrompt = risk == ControlRisk.PROMPT && !node.isCheckable &&
                            !node.isInputField() && node.isEnabled &&
                            listOfNotNull(name,node.text?.toString(),node.hintText?.toString()).any(::canCheckRewardPrompt)
                        val offer = risk == ControlRisk.PROTECTED && !node.isPassword && !node.isInputField() &&
                            !protectedResource(resource.orEmpty()) && offerWarning(name.orEmpty())
                        // A non-interactive container with no clickable ancestor only lays out its
                        // children; its own aggregated description (for example a WebView page
                        // listing the whole NAVER Npay menu) must not block the whole area. Every real
                        // button inside still carries its own guard from its own label.
                        val textLength = maxOf(node.text?.length ?: 0, node.contentDescription?.length ?: 0, node.hintText?.length ?: 0)
                        val contentBlock = isWebContentBlock(web, role, editable, node.isPassword, node.childCount,
                            textLength, bounds.width(), bounds.height(), window.width(), window.height())
                        // Plain non-clickable text with no clickable ancestor is page/article content, not a button.
                        val inertText = isInertText(role, interactive, clickAction, parentButton != null,
                            editable, node.isPassword)
                        val guarded = if (contentBlock || inertText) null else
                            guardedTapRisk(risk, interactive || clickAction, node.childCount, parentButton != null)
                        // beta.47: an AMOUNT guard only belongs to a control that can itself be pressed;
                        // a plain label inside a clickable area (slot number, drop-zone notice) is not a price button.
                        val actionable = if (guarded == ControlRisk.AMOUNT && !interactive && !clickAction) null else guarded
                        if (actionable != null) blocked.add(TapGuard(area,role,actionable,path,row,bounds,!interactive && node.childCount > 0,rewardPrompt,offer,
                            label = (label ?: name)?.take(40), draftCandidate = draftCandidate))
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i)
                    if (child != null && !visit(child, "$path.$i", button, reward, depth + 1, row, web)) return false
                }
                return true
            }
            if (root.windowId != view.window || !visit(root, "r", null, false, 0, null, false)) return null
            // The draft-cleanup allowance is decided again from the raw labels this walk saw plus the
            // labels of the whole observation (all windows of the app), not from the summary.
            val evidence = draftDeleteEvidence(view.pkg, view.rawTexts + rawLabels)
            draftDelete = evidence.allowed
            if (draftDelete) blocked.removeAll { it.draftCandidate }
            val benefits = view.panes.any(::isBenefitSurface) || captions.any { isBenefitSurface(it.second) }
            val crops = mutableMapOf<Rect, RewardRow>()
            // A clickable badge and its action can both request the same row. Count its pixels once.
            val rowsByArea = mutableMapOf<Rect, RewardRow>()
            val transaction = view.panes.any(::isTransactionTitle) || anchors.any {
                !it.interactive && it.bounds.centerY() < window.top + window.height() / 5 &&
                    it.label?.let(::isTransactionTitle) == true
            }
            if (!transaction) for (guard in blocked) {
                val target = guard.bounds
                val popup = benefits && guard.risk == ControlRisk.PROTECTED &&
                    (guard.container || guard.source != target || guard.childButtons.isNotEmpty())
                val prompt = benefits && guard.rewardPrompt
                if (guard.risk != ControlRisk.AMOUNT && !popup && !prompt || !isRow(target) || target in crops) continue
                val row = guard.row?.takeIf { it.contains(target) && it.height() <= target.height() * 3 }
                val band = Rect(window.left, row?.top ?: target.top, window.right, row?.bottom ?: target.bottom)
                val region = row ?: band
                val sibling = anchors.any {
                    val badge = benefits && region.contains(it.bounds) && it.bounds.right <= target.left &&
                        it.bounds.width() <= window.width()/3 && isCoinBadge(it.label)
                    it.interactive && !badge && Rect.intersects(region, it.bounds) &&
                        !it.bounds.contains(target) && !target.contains(it.bounds)
                }
                val area = when {
                    sibling -> target
                    row != null -> row
                    target.width() < target.height() -> target
                    else -> band
                }
                if (blocked.any { it !== guard && it.risk != ControlRisk.AMOUNT &&
                    !(it.rewardPrompt && it.bounds == target) && Rect.intersects(area, it.bounds) }) continue
                val crop = rowsByArea[area] ?: run {
                    val hints = captions.filter { (box, _) -> area.contains(box.centerX(), box.centerY()) &&
                        box.height() <= area.height() }.map { it.second }.distinct()
                    capture.crop(area, hints)?.also { rowsByArea[area] = it }
                }
                if (crop != null) crops[target] = crop
            }
            val thumbnail = Bitmap.createScaledBitmap(bitmap, columns, rows, true)
            val pixels = IntArray(columns * rows)
            try { thumbnail.getPixels(pixels, 0, columns, 0, 0, columns, rows) }
            finally { if (thumbnail !== bitmap) thumbnail.recycle() }
            return PointerLayout(anchors, blocked, pixels, crops, if (transaction) emptyList() else navigation,
                window, benefits, transaction)
        }
    }

    private fun guardAt(point: Point): TapGuard? {
        val hits = blocked.filter { it.bounds.contains(point.x, point.y) }
        val control = navigation.singleOrNull { it.bounds.contains(point.x, point.y) }
        return hits.filterNot { guard ->
            guard.risk == ControlRisk.OFFER && benefits && !transaction ||
            control != null && guard.bounds.contains(control.bounds) &&
                (control.path.startsWith(guard.path + ".") || !Rect.intersects(guard.source, control.bounds)) &&
                (guard.risk == ControlRisk.AMOUNT || control.dismiss && guard.risk in
                    setOf(ControlRisk.READOUT, ControlRisk.PROMPT, ControlRisk.PROTECTED))
        }.maxByOrNull { it.risk }
    }

    private fun blockedAt(guard: TapGuard, point: Point, live: Boolean, ocr: Boolean = false): PointerBlocked {
        dev.pocketworker.agent.core.diag.DiagLog.record("pointer_blocked", "risk" to guard.risk.name,
            "src" to guard.role.substringAfterLast('.'), "bounds" to guard.bounds.toShortString(), "live" to live,
            "label" to (guard.label ?: ""), "layoutOnly" to guard.container)
        return PointerBlocked(guard.risk, guard.role, guard.bounds, live, ocr, stopOnLive =
            transaction || !guard.inheritedAt(point) && !(benefits && guard.offerWarning))
    }

    private fun closeIcon(row: RewardRow, guard: TapGuard, point: Point) =
        !transaction && (guard.risk == ControlRisk.AMOUNT ||
            benefits && guard.risk == ControlRisk.PROTECTED && guard.inheritedAt(point)) &&
            row.closeAt(point, guard.childButtons.firstOrNull { it.contains(point.x,point.y) } ?: guard.bounds, window)

    suspend fun checkPreview(point: Point): VerifiedTap? {
        val guard = guardAt(point) ?: return null
        val row = crops[guard.bounds]
        if (row != null) {
            if (closeIcon(row, guard, point)) return VerifiedTap(guard.bounds,guard.risk,row,"close")
            if (guard.risk == ControlRisk.AMOUNT || benefits && guard.rewardPrompt) {
                row.evidence(point,benefits,guard.rewardPrompt)?.let {
                    return VerifiedTap(guard.bounds,guard.risk,row,it)
                }
            }
        }
        throw blockedAt(guard,point,live=false,ocr=row!=null && guard.risk==ControlRisk.AMOUNT)
    }

    suspend fun checkLive(point: Point, verified: VerifiedTap?, allowReread: Boolean = true): VerifiedTap? {
        val guard = guardAt(point)
        if (guard == null && verified == null) return null
        if (guard == null) throw ScreenChanged()
        if (verified != null && verified.bounds == guard.bounds && verified.risk == guard.risk) {
            val current = crops[guard.bounds]
            if (current != null && verified.row.sameRow(current)) {
                if (verified.evidence == "close") {
                    if (closeIcon(current,guard,point)) return null
                } else if (verified.row.unchanged(current)) return null
                else if (allowReread && current.evidence(point,benefits,guard.rewardPrompt) == verified.evidence) {
                    return VerifiedTap(guard.bounds,guard.risk,current,verified.evidence)
                }
            }
        }
        throw blockedAt(guard,point,live=true)
    }

    fun stillShows(other: PointerLayout, point: Point, display: Rect): Boolean {
        val tolerance = maxOf(6, minOf(display.width(), display.height()) / 50)
        fun hits(list: List<TapAnchor>) = list.filter { it.interactive && it.bounds.contains(point.x, point.y) }
        val before = hits(anchors)
        val after = hits(other.anchors)
        fun sameTarget(a: TapAnchor, b: TapAnchor) = a.samePlace(b, tolerance) &&
            (a.label == null || b.label == null || a.label == b.label || a.role.endsWith("EditText"))
        if (before.isNotEmpty() && after.isNotEmpty() &&
            (before.none { a -> after.any { sameTarget(a, it) } } || after.any { b -> before.none { sameTarget(it, b) } })) return false
        if (before.any { a -> after.none { sameTarget(a, it) } && anchors.count { it.role == a.role && it.label == a.label } == 1 && other.anchors.any { b ->
                b.interactive && !b.bounds.contains(point.x, point.y) && a.role == b.role && a.label != null && a.label == b.label
            } }) return false

        val col = ((point.x - display.left).toLong() * columns / display.width()).toInt().coerceIn(0, columns - 1)
        val row = ((point.y - display.top).toLong() * rows / display.height()).toInt().coerceIn(0, rows - 1)
        var same = 0
        var nearby = 0
        var nearbySame = 0
        for (i in colors.indices) {
            val a = colors[i]
            val b = other.colors[i]
            val alike = (0..16 step 8).all { shift -> abs((a ushr shift and 255) - (b ushr shift and 255)) <= 48 }
            if (alike) same++
            if (abs(i % columns - col) <= 2 && abs(i / columns - row) <= 1) {
                nearby++
                if (alike) nearbySame++
            }
        }
        val localMatch = nearbySame * 3 >= nearby * 2
        val pictureMatch = same * 3 >= colors.size * 2
        val regions = mutableSetOf<Pair<Int, Int>>()
        val positioned = anchors.filter { it.bounds.width() < display.width() * 9 / 10 || it.bounds.height() < display.height() / 2 }
        val current = other.anchors.groupBy { it.role to (it.resource ?: it.label) }
        val matches = positioned.count { a ->
            val found = current[a.role to (a.resource ?: a.label)].orEmpty().any { a.samePlace(it, tolerance) }
            if (found) regions.add(a.bounds.centerX() * 4 / display.width() to a.bounds.centerY() * 8 / display.height())
            found
        }
        val layoutMatch = matches >= 2 && matches * 2 >= positioned.size && regions.size >= 2
        if (!layoutMatch && !pictureMatch) return false
        if (before.isNotEmpty() && after.isNotEmpty()) return true
        return localMatch || (layoutMatch && before.isEmpty() && after.isEmpty())
    }
}
