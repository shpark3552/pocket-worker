package dev.pocketworker.agent.core.accessibility

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import dev.pocketworker.agent.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.abs

private val captureWarning = Regex(
    """디버깅\s*(?:모드|감지|설정|사용|활성)|개발자\s*(?:모드|옵션).{0,24}(?:감지|해제|종료|켜져|활성)|보안\s*(?:경고|알림|정책|위험)|(?:캡처|캡쳐|화면\s*녹화).{0,18}(?:차단|금지|제한|불가|할 수 없)|(?:usb\s+)?debugging\s+(?:mode|detected|is enabled)|security\s+(?:warning|alert|policy)|(?:screen\s*shot|screen\s*capture).{0,20}(?:blocked|disabled|restricted|not allowed)""",
    RegexOption.IGNORE_CASE
)

internal fun Observation.hasCaptureWarning(): Boolean {
    if (panes.any(captureWarning::containsMatchIn)) return true
    val items = body.optJSONArray("nodes") ?: return false
    return (0 until items.length()).any { i ->
        val node = items.getJSONObject(i)
        !node.optBoolean("editable") && (captureWarning.containsMatchIn(node.optString("text")) ||
            captureWarning.containsMatchIn(node.optString("description")))
    }
}

internal data class PreviewControl(val id: String, val identity: ControlIdentity, val label: String?, val bounds: Rect, val row: List<String>?)
internal data class AppPreview(val token: String, val turn: String, val pkg: String, val window: Int,
    val area: Rect, val windowBounds: Rect, val rotation: Int, val panes: List<String>, val jpeg: String,
    val takenAt: Long, val controls: List<PreviewControl>, val layout: PointerLayout?) {
    // Claim before the first suspension. A second tap invalidates both checks.
    private val claimed = java.util.concurrent.atomic.AtomicBoolean()
    fun claimTap() = claimed.compareAndSet(false, true)
}

internal fun android.view.accessibility.AccessibilityNodeInfo.isPlaybackSurface(): Boolean {
    val role=className?.toString()?.substringAfterLast('.')
    return role=="VideoView" || role in setOf("SurfaceView","TextureView","PlayerView") &&
        (role=="PlayerView" || listOf(viewIdResourceName,contentDescription).any { label ->
            label?.toString()?.contains("video",true)==true || label?.toString()?.contains("player",true)==true })
}

private fun Observation.previewControls() = nodes.mapNotNull { (id,n) ->
    if (!n.isEnabled || n.isPassword || !n.isVisibleToUser) return@mapNotNull null
    val label = if (n.isClickable) clickControl(id)?.label else null
    if (label==null && !n.isInputField() && !n.isPlaybackSurface()) return@mapNotNull null
    PreviewControl(id,n.identity(),label,n.screenBounds(),rowLabels(id))
}

private fun AppPreview.controlAt(p: Point): PreviewControl? {
    val hits = controls.filter { it.bounds.contains(p.x,p.y) }
    return hits.singleOrNull { host -> hits.none { it.id.startsWith(host.id + ".") } }
}

@RequiresApi(33)
private data class PreviewGeometry(val display: Rect, val window: Rect, val visible: Region, val wholeDisplay: Boolean, val rotation: Int) {
    fun matches(other: PreviewGeometry?) = other!=null && display==other.display && window==other.window &&
        rotation==other.rotation && wholeDisplay==other.wholeDisplay && !Region(visible).op(other.visible,Region.Op.XOR)
}

@Suppress("DEPRECATION")
@RequiresApi(33)
private fun AgentAccessibilityService.pointerGeometry(o: Observation): PreviewGeometry? {
    val root = rootNow() ?: return null
    val all = currentWindows()
    val app = all.singleOrNull { it.id == o.window && it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return null
    if (root.windowId != o.window || root.packageName?.toString() != o.pkg || app.displayId != android.view.Display.DEFAULT_DISPLAY) return null
    val display = getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(app.displayId) ?: return null
    val size = Point().also(display::getRealSize)
    val screen = Rect(0,0,size.x,size.y)
    val window = Rect().also(app::getBoundsInScreen)
    val layers=all.filter { it.displayId==app.displayId }.sortedBy { it.layer }
    // Another window of the same app drawn above this one (a popup menu or a floating editor
    // toolbar) belongs in the picture too, so its buttons are visible and can be tapped.
    val related=layers.filter { it.type==AccessibilityWindowInfo.TYPE_APPLICATION && it.id!=app.id &&
        windowRootNow(it)?.packageName?.toString()==o.pkg && !Rect().also(it::getBoundsInScreen).isEmpty }
    val whole=Build.VERSION.SDK_INT==33 || related.isNotEmpty()
    val visible=Region(window)
    if (whole) {
        visible.setEmpty()
        for (layer in layers) {
            val region=Region().also(layer::getRegionInScreen)
            val safe=layer.id==app.id || layer in related && windowRootNow(layer)?.let { safePreviewWindow(it,o.pkg) }==true
            visible.op(region,if(safe) Region.Op.UNION else Region.Op.DIFFERENCE)
        }
    }
    visible.op(screen,Region.Op.INTERSECT)
    return if (visible.isEmpty) null else PreviewGeometry(screen,window,visible,whole,display.rotation)
}

@RequiresApi(33)
private fun AgentAccessibilityService.boundedGeometry(o: Observation): PreviewGeometry? =
    AccessibilityIpc.orNull("pointer_geometry", 2_000L) { pointerGeometry(o) }

internal enum class PointerCapture { PREVIEW, VERIFY_TAP, VERIFY_TEXT }

// The picture is sent as base64 inside one POINTER_FRAME. 1280px on the long side keeps small body
// text readable; the relay accepts up to PREVIEW_BASE64_LIMIT characters, so the JPEG bytes must
// stay under PREVIEW_BYTES (base64 is about 4/3 of the bytes).
internal const val PREVIEW_BYTES = 190_000
internal const val PREVIEW_BASE64_LIMIT = 260_000

@RequiresApi(33)
internal suspend fun AgentAccessibilityService.capturePointer(o: Observation, token: String, mode: PointerCapture = PointerCapture.PREVIEW): AppPreview? = withContext(Dispatchers.IO) {
    if (!pointerAvailable(o)) return@withContext null
    kotlinx.coroutines.delay((550 - (SystemClock.elapsedRealtime()-pointerCaptureAt)).coerceAtLeast(0))
    val latest = observe()
    if (latest.pkg != o.pkg || latest.window != o.window || latest.panes != o.panes || !pointerAvailable(latest)) return@withContext null
    val geometry = boundedGeometry(o) ?: return@withContext null
    pointerCaptureAt = SystemClock.elapsedRealtime()
    val raw = captureAppWindow(o.window,geometry.wholeDisplay) ?: return@withContext null
    try {
        val (screen, window, visible) = geometry
        val after = observe()
        if (after.pkg != o.pkg || after.window != o.window || after.panes != latest.panes || !pointerAvailable(after) || !geometry.matches(boundedGeometry(o))) return@withContext null
        val destination = when {
            !geometry.wholeDisplay && raw.width == window.width() && raw.height == window.height() -> window
            raw.width == screen.width() && raw.height == screen.height() -> screen
            else -> return@withContext null
        }
        var longest = minOf(1280, maxOf(screen.width(),screen.height()))
        while (longest >= 240) {
            val scale = longest.toFloat()/maxOf(screen.width(),screen.height())
            val small = Bitmap.createBitmap(maxOf(1,(screen.width()*scale).toInt()),maxOf(1,(screen.height()*scale).toInt()),Bitmap.Config.ARGB_8888)
            try {
                val canvas = android.graphics.Canvas(small)
                canvas.drawColor(android.graphics.Color.BLACK)
                canvas.scale(small.width.toFloat()/screen.width(),small.height.toFloat()/screen.height())
                canvas.clipPath(visible.boundaryPath)
                canvas.drawBitmap(raw,null,destination,android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                if (geometry.wholeDisplay && small.isBlackFrame()) return@withContext null
                fun frame(jpeg: String): AppPreview {
                    val layout = if (mode == PointerCapture.VERIFY_TEXT) null else rootNow()?.let { root ->
                        AccessibilityIpc.orNull("pointer_layout", POINTER_LAYOUT_TIMEOUT_MS) {
                            PointerLayout.read(root, after, small, RewardCapture(raw, destination, window, visible))
                        }
                    }
                    return AppPreview(token, o.id, o.pkg, o.window, screen, window, geometry.rotation, after.panes, jpeg,
                        SystemClock.elapsedRealtime(), if (mode == PointerCapture.VERIFY_TAP) emptyList() else after.previewControls(), layout)
                }
                if (mode == PointerCapture.VERIFY_TAP) return@withContext frame("")
                val out = ByteArrayOutputStream()
                for (quality in if (longest >= 1200) intArrayOf(62, 50, 40) else intArrayOf(65, 42)) {
                    out.reset()
                    small.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    if (out.size() <= PREVIEW_BYTES) return@withContext frame(Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                }
            } finally { small.recycle() }
            longest = longest * 3 / 4
        }
        null
    } finally { raw.recycle() }
}

private fun Bitmap.isBlackFrame(): Boolean {
    val row = IntArray(width)
    for (y in 0 until height) {
        getPixels(row, 0, width, 0, y, width, 1)
        if (row.any { color -> (color and 0x00ffffff) != 0 }) return false
    }
    return true
}

private fun pixel(jpeg: String): Bitmap {
    val bytes = Base64.decode(jpeg,Base64.NO_WRAP)
    return BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: throw ScreenChanged()
}

private fun nearPointUnchanged(old: AppPreview, current: AppPreview, x: Int, y: Int): Boolean {
    val a = pixel(old.jpeg)
    try {
        val b = pixel(current.jpeg)
        try {
            val cx = x*(a.width-1)/9999; val cy = y*(a.height-1)/9999
            var changed = 0; var samples = 0
            for (dy in -24..24 step 2) for (dx in -24..24 step 2) {
                val px=cx+dx; val py=cy+dy
                if (px !in 0 until a.width || py !in 0 until a.height) continue
                val bx = px*(b.width-1)/maxOf(1,a.width-1)
                val by = py*(b.height-1)/maxOf(1,a.height-1)
                if (bx !in 0 until b.width || by !in 0 until b.height) return false
                val first=a.getPixel(px,py); val second=b.getPixel(bx,by)
                val difference = listOf(0,8,16).maxOf { shift -> abs((first ushr shift and 255) - (second ushr shift and 255)) }
                if (difference > 26) changed++
                samples++
            }
            return samples>0 && changed*100 <= samples*2
        } finally { b.recycle() }
    } finally { a.recycle() }
}

@RequiresApi(33)
internal suspend fun AgentAccessibilityService.checkedPreviewPoint(source: Observation, raw: JSONObject, allowKeyboardCrop: Boolean = false): Point {
    val old = pointerFrame ?: throw ManualAction(R.string.pointer_changed)
    val x=raw.getInt("x"); val y=raw.getInt("y")
    if (old.token != raw.getString("previewId") || x !in 0..9999 || y !in 0..9999 ||
        old.pkg != source.pkg || old.window != source.window || SystemClock.elapsedRealtime()-old.takenAt > 90000) throw ManualAction(R.string.pointer_changed)
    var captured = capturePointer(source,old.token,PointerCapture.VERIFY_TEXT)
    if (allowKeyboardCrop && captured == null) {
        repeat(2) {
            if (captured == null && pointerFrame === old) {
                kotlinx.coroutines.delay(120)
                captured = capturePointer(source,old.token,PointerCapture.VERIFY_TEXT)
            }
        }
    }
    val frame = captured ?: throw ManualAction(R.string.pointer_changed)
    if (pointerFrame !== old || SystemClock.elapsedRealtime()-old.takenAt > 90000) throw ManualAction(R.string.pointer_changed)
    if (old.area != frame.area) throw ManualAction(R.string.pointer_changed)
    val point=Point(old.area.left+x*(old.area.width()-1)/9999,old.area.top+y*(old.area.height()-1)/9999)
    val previous = old.controlAt(point)
    val current = frame.controlAt(point)
    if (previous != current || previous == null && !nearPointUnchanged(old,frame,x,y)) throw ManualAction(R.string.pointer_changed)
    requireBodyPointVisible(source.window,point)
    return point
}

@RequiresApi(33)
internal suspend fun AgentAccessibilityService.resolvePreviewPoint(view: Observation, raw: JSONObject): JSONObject {
    val receiptError = if (raw.optString("type") == "POINTER_TAP") R.string.pointer_frame_expired else R.string.pointer_changed
    val frame = pointerFrame ?: throw ManualAction(receiptError)
    if (frame.turn != view.id || frame.token != raw.getString("previewId")) throw ManualAction(receiptError)
    when (raw.getString("type")) {
        "POINTER_TAP" -> return JSONObject(raw.toString())
        "TYPE_AT_POINT" -> checkTextPoint(view,checkedPreviewPoint(view, raw))
        "TYPE_BODY" -> selectedBodyTarget(view, checkedPreviewPoint(view, raw))
        else -> throw ManualAction(R.string.pointer_changed)
    }
    return JSONObject(raw.toString())
}

@RequiresApi(33)
internal suspend fun AgentAccessibilityService.consumeTapPoint(source: Observation, action: JSONObject): Point {
    fun changed(): Nothing = throw ManualAction(R.string.pointer_changed)
    fun expired(): Nothing = throw ManualAction(R.string.pointer_frame_expired)
    val old = pointerFrame ?: expired()
    val x = action.getInt("x")
    val y = action.getInt("y")
    if (old.token != action.getString("previewId") || SystemClock.elapsedRealtime() - old.takenAt > 90_000) expired()
    if (!old.claimTap()) {
        if (pointerFrame === old) pointerFrame = null
        expired()
    }
    if (x !in 0..9999 || y !in 0..9999 || old.pkg != source.pkg || old.window != source.window || old.panes != source.panes) changed()
    val point = Point(old.area.left + (x.toLong() * (old.area.width() - 1) / 9999).toInt(),
        old.area.top + (y.toLong() * (old.area.height() - 1) / 9999).toInt())
    val before = old.layout ?: throw ManualAction(R.string.pointer_frame_unavailable)
    if (!old.windowBounds.contains(point.x, point.y)) changed()
    fun requireCurrent() {
        if (pointerFrame !== old || SystemClock.elapsedRealtime() - old.takenAt > 90_000) expired()
    }
    suspend fun currentLayout(): PointerLayout {
        requireCurrent()
        val fresh = capturePointer(source, old.token, PointerCapture.VERIFY_TAP)
            ?: throw ManualAction(R.string.pointer_frame_unavailable)
        requireCurrent()
        if (fresh.area != old.area || fresh.windowBounds != old.windowBounds || fresh.rotation != old.rotation ||
            fresh.panes != old.panes) changed()
        return fresh.layout ?: throw ManualAction(R.string.pointer_frame_unavailable)
    }
    try {
        val verified = before.checkPreview(point)
        val after = currentLayout()
        val reread = after.checkLive(point, verified)
        if (!before.stillShows(after, point, old.area)) changed()
        if (reread != null) {
            val final = currentLayout()
            final.checkLive(point, reread, allowReread = false)
            if (!before.stillShows(final,point,old.area)) changed()
        }
        requireCurrent()
        val geometry = boundedGeometry(source) ?: changed()
        if (geometry.display != old.area || geometry.window != old.windowBounds || geometry.rotation != old.rotation) changed()
        requireBodyPointVisible(source.window, point)
        unlocked()
        return point
    } finally {
        if (pointerFrame === old) pointerFrame = null
    }
}
