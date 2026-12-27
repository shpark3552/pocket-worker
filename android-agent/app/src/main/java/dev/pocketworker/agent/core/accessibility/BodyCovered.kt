package dev.pocketworker.agent.core.accessibility

import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.pocketworker.agent.R

internal class BodyCovered private constructor(
    private val source: String,
    className: CharSequence?,
    private val bounds: Rect
) : ManualAction(R.string.body_covered) {
    private val blockerClass = className?.toString()?.takeIf { name ->
        name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '.' || it == '$' || it == '_' }
    }?.take(160) ?: "Unknown"

    constructor(node: AccessibilityNodeInfo) : this("node", node.className, node.screenBounds())
    constructor(window: AccessibilityWindowInfo) : this("window(${window.type})", window.root?.className, Rect().also(window::getBoundsInScreen))

    val diagnostic get() = "body_covered source=$source class=$blockerClass bounds=${bounds.toShortString()}"
    val statusDetail get() = "class=${blockerClass.substringAfterLast('.').takeLast(40)} bounds=${bounds.toShortString()}"
}

internal fun AccessibilityWindowInfo.screenRegion(): Region = if (Build.VERSION.SDK_INT >= 30) Region().also(::getRegionInScreen)
    else Region(Rect().also(::getBoundsInScreen))

internal fun AgentAccessibilityService.requireBodyPointVisible(windowId: Int, point: Point) {
    val visibleWindows = currentWindows()
    val target = visibleWindows.firstOrNull { it.id == windowId } ?: throw ScreenChanged()
    if (!Rect().also(target::getBoundsInScreen).contains(point.x, point.y)) throw ManualAction(R.string.pointer_hint)
    val blocker = visibleWindows.asSequence().filter { it.layer > target.layer && it.screenRegion().contains(point.x,point.y) }
        .maxByOrNull { it.layer }
    if (blocker != null) throw BodyCovered(blocker)
    if (!target.screenRegion().contains(point.x, point.y)) throw ManualAction(R.string.pointer_hint)
}
