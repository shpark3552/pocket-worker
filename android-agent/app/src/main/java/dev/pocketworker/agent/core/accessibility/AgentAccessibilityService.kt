package dev.pocketworker.agent.core.accessibility

import dev.pocketworker.agent.R
import dev.pocketworker.agent.core.diag.DiagLog
import dev.pocketworker.agent.tr
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

open class ManualAction(val resource: Int) : Exception(tr(resource))
class StaleApproval : Exception()
data class ApprovalBinding(val rawLabel: String?,val expiresAt: Long,val elapsedDeadline: Long) {
    fun verify(fingerprintMatches: Boolean, label: String?) {
        if (System.currentTimeMillis() >= expiresAt || SystemClock.elapsedRealtime() >= elapsedDeadline || !fingerprintMatches || label != rawLabel) throw StaleApproval()
    }
}
class Locked(val reason: Int = R.string.locked) : Exception(tr(reason))
fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
data class Observation(val id: String, val pkg: String, val window: Int, val body: JSONObject, val fingerprint: String, val nodes: Map<String, AccessibilityNodeInfo>,
                       val rows: Map<String, String> = emptyMap(), val panes: List<String> = emptyList(),
                       val drawingOrder: Map<String,Int> = emptyMap(), val bodyImeAllowed: Boolean = false,
                       val ownerConfirmation: Boolean = true,
                       // Other visible windows of the same app (popup menus, floating editor toolbars) walked
                       // with this observation, and the layer of each walked window keyed by path prefix.
                       val auxiliaryWindows: Set<Int> = emptySet(), val windowOrder: Map<String, Int> = emptyMap(),
                       // Node paths that sit inside a WebView subtree. A click on web content is sent as a
                       // touch at the same spot instead of ACTION_CLICK, which can wait on the page load.
                       val webPaths: Set<String> = emptySet(),
                       // Every label of the raw tree walked for this observation (not cut by the summary
                       // node budget and including other windows of the app). Used by checks that must
                       // not depend on a truncated summary, such as the draft-cleanup allowance.
                       val rawTexts: List<String> = emptyList(),
                       val visitedCount: Int = 0,
                       // True when the walk stopped at its time budget (or the hard limit): the screen is
                       // only a partial snapshot.
                       val timedOut: Boolean = false) {
    internal val bodyAnchor by lazy { findBodyAnchor() }
    internal var previousCursorBody: CursorBody? = null
    internal val cursorBody by lazy { findCursorBody() }
}

interface AgentDevice {
    suspend fun prepareDisplay(commandId: String, deadline: Long) {}
    suspend fun selectApps(commandId: String, ownerText: String, continuation: Boolean): Map<String, String>
    suspend fun selectPhoneApps(commandId: String, operator: Boolean = false): Map<String, String> = emptyMap()
    // beta.49: the scope as it is right now — a picker package adopted at run time (an OEM photo
    // picker whose window was in front) joins it mid-session, so the turn has to read it live.
    fun scopeApps(): Map<String, String> = emptyMap()
    suspend fun openAndConfirm(packageName: String, checkActive: () -> Unit): Boolean
    suspend fun releaseApps(commandId: String)
    fun unlocked()
    suspend fun ensureDisplayReady() = unlocked()
    suspend fun settle()
    fun observe(): Observation
    fun approvalSummary(action: JSONObject, o: Observation): String?
    fun buttonLabel(action: JSONObject,o: Observation): String?
    suspend fun perform(action: JSONObject, o: Observation, approval: ApprovalBinding? = null, beforeTap: () -> Unit = {})
    fun canEnter(o: Observation): Boolean = false
    fun pointerAvailable(o: Observation): Boolean = false
    suspend fun preview(o: Observation, token: String): String? = null
    suspend fun resolvePointer(o: Observation, raw: JSONObject): JSONObject = throw ScreenChanged()
    suspend fun vision(o: Observation): String?
}

class AgentAccessibilityService : AccessibilityService(), AgentDevice {
    companion object {
        @Volatile var current: AgentAccessibilityService? = null; private set
        // Android normally answers dispatchGesture within the gesture duration. When the callback is
        // lost the engine used to wait forever on "확인 중"; after this limit the gesture fails cleanly.
        internal const val GESTURE_RESULT_TIMEOUT_MS = 4_000L
        // takeScreenshot can also stay silent while the display is busy; never wait indefinitely.
        internal const val SCREENSHOT_TIMEOUT_MS = 5_000L
        // AccessibilityNodeInfo.performAction is a synchronous call into the app. A WebView that is
        // loading a page can hold it for minutes; a click waits this long and then reads the screen again.
        internal const val NODE_ACTION_TIMEOUT_MS = 6_000L
    }
    // node actions run here so a call that never returns cannot hold the service main thread
    private val nodeActionExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "pocket-worker-node-action").apply { isDaemon = true }
    }
    internal suspend fun nodeAction(block: () -> Boolean): Boolean? {
        val future = nodeActionExecutor.submit(java.util.concurrent.Callable { block() })
        return withContext(Dispatchers.IO) {
            try { future.get(NODE_ACTION_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
            catch (_: java.util.concurrent.TimeoutException) { future.cancel(true); null }
            catch (_: java.util.concurrent.ExecutionException) { null }
        }
    }
    internal val workerDisplay by lazy { WorkerDisplay(this) }
    private val store by lazy { dev.pocketworker.agent.core.SecureStore(this) }
    // Guards only the small live-state updates of observe(); the walking itself is not locked.
    private val observeLock = Any()
    @Volatile private var lastObservedPkg: String = ""
    @Volatile private var lastObservedWindow: Int = -1
    @Volatile private var lastObservedScreen: Rect? = null
    override suspend fun prepareDisplay(commandId: String, deadline: Long) = workerDisplay.prepare(commandId,deadline)
    @Volatile private var targets: Map<String, String> = emptyMap()
    private var phoneScope = false
    private var phoneOperator = false
    private var scopedCommand: String? = null
    @Volatile private var lastCursorBody: CursorBody? = null
    @Volatile private var rememberedCursorBody: CursorBody? = null
    @Volatile private var observedTarget: Pair<String,String>? = null
    private var previousApp: String? = null
    private var previousAt = 0L
    @Volatile private var lastEvent = 0L
    private data class Navigation(val source: String, val waitUntil: Long)
    @Volatile private var lastNavigation: Navigation? = null
    private val privateControls = Regex("""Delegate Access Token|External AI Bridge|(?:AI|피클) 연결 링크 복사|Copy (?:temporary )?agent link|Copy Pickle connection link|관리자 비밀번호|administrator password|복구 코드|recovery codes?|access token|api key|기기 페어링 코드|pairing code|pwd1\.[A-Za-z0-9_-]{12,}""", RegexOption.IGNORE_CASE)
    private val risky = Regex("결제|송금|이체|구매|주문|탈퇴|삭제|보내기|전송|등록|구독|신청|동의|승인|허용|확정|확인|제출|예약|공유|purchase|buy|pay|send|delete|transfer|confirm|submit|approve|authorize|consent|allow|place order|checkout|withdraw|subscribe|remove account", RegexOption.IGNORE_CASE)
    private val price = Regex("""(?:\d[\d,.]*\s*원|[₩$€£]\s*\d)""")
    private val routineButton = Regex("""(?:검색(?:창|하기)?|닫기|광고\s*(?:닫기|건너뛰기)|건너뛰기|search|close|dismiss|skip(?: ad)?|×|✕)""", RegexOption.IGNORE_CASE)
    private val transaction = Regex("""(?:결제|주문|송금|이체|삭제|탈퇴)\s*(?:[₩\d]|금액|확인|정보|수단|예정|하시|할까요)|받는\s*(?:사람|분|계좌)|총\s*결제|checkout|order summary|payment method|amount due|recipient|are you sure|confirm (?:payment|transfer|deletion)""", RegexOption.IGNORE_CASE)
    @Volatile internal var activeBodyWindow: Pair<String, Int>? = null
    internal var pointerCaptureAt = 0L
    private val previewHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val expirePreview = Runnable { pointerFrame = null }
    @Volatile internal var pointerFrame: AppPreview? = null
        set(value) {
            previewHandler.removeCallbacks(expirePreview)
            field = value
            if (value != null) previewHandler.postDelayed(expirePreview, 90_000L)
        }
    override fun canEnter(o: Observation) = phoneOperator && o.pkg in targets && enterOffered(o)
    override fun pointerAvailable(o: Observation) = Build.VERSION.SDK_INT >= 33 && phoneOperator && o.pkg in targets && o.bodyImeAllowed && (!o.body.optBoolean("truncated") || o.body.optBoolean("previewChecked")) && o.safeEditorChrome()
    override suspend fun preview(o: Observation, token: String): String? {
        if (!pointerAvailable(o) || Build.VERSION.SDK_INT < 33) return null
        pointerFrame = null
        return capturePointer(o, token)?.also { pointerFrame=it }?.jpeg
    }
    override suspend fun resolvePointer(o: Observation, raw: JSONObject): JSONObject {
        if (!pointerAvailable(o) || Build.VERSION.SDK_INT < 33) throw ScreenChanged()
        return resolvePreviewPoint(o, raw)
    }
    private var composingIme = false
    internal fun enableComposerIme(enable: Boolean) {
        if (Build.VERSION.SDK_INT < 33 || composingIme == enable) return
        val info = serviceInfo ?: return
        val flag = AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
        val next = info.apply { flags = if (enable) flags or flag else flags and flag.inv() }
        if (AccessibilityIpc.orNull("set_service_info", 1_500L) { serviceInfo = next; true } == true) composingIme = enable
    }
    override fun onServiceConnected() {
        restoreSoftKeyboardMode(); restrictTo(emptyMap()); current = this
        DiagLog.init(this)
        AccessibilityIpc.onTimeout = { label, ms -> DiagLog.record("ipc_timeout", "label" to label, "ms" to ms) }
        DiagLog.record("a11y_connected", "version" to dev.pocketworker.agent.BuildConfig.VERSION_NAME)
    }
    // Only undo our own temporary HIDDEN mode; never change any other keyboard show mode.
    private fun restoreSoftKeyboardMode() {
        val controller = softKeyboardController ?: return
        if (controller.showMode == AccessibilityService.SHOW_MODE_HIDDEN) runCatching { controller.setShowMode(AccessibilityService.SHOW_MODE_AUTO) }
    }
    private fun restrictTo(apps: Map<String, String>) {
        lastNavigation = null
        activeBodyWindow = null
        pointerFrame = null
        enableComposerIme(false)
        val info = serviceInfo
        if (info == null) {
            targets = emptyMap()
            return
        }
        targets = apps
        // beta.49: keep the interactive-window list (the photo picker bottom sheet is found there)
        // and views the app marked as not important for accessibility.
        info.packageNames = apps.keys.ifEmpty { setOf(packageName) }.toTypedArray()
        info.flags = info.flags or requiredServiceFlags()
        applyServiceInfo(info)
    }
    private fun requiredServiceFlags(): Int = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
    override fun scopeApps(): Map<String, String> = targets
    override suspend fun selectApps(commandId: String, ownerText: String, continuation: Boolean) = withContext(Dispatchers.Main.immediate) {
        if (serviceInfo == null) throw ManualAction(R.string.enable_service)
        val installed = NamedApps.installed(this@AgentAccessibilityService)
        phoneOperator = false
        phoneScope = false
        val previous = previousApp.takeIf { continuation && SystemClock.elapsedRealtime() - previousAt < 600_000 }
        val matches = NamedApps.match(ownerText, installed, previous)
        scopedCommand = commandId
        restrictTo(installed.filterKeys { it in matches })
        targets
    }
    override suspend fun selectPhoneApps(commandId: String, operator: Boolean) = withContext(Dispatchers.Main.immediate) {
        if (serviceInfo == null) throw ManualAction(R.string.enable_service)
        // beta.49: pickers adopted at run time in an earlier session come back with the scope; the
        // listed ones come from the package manager, and the package-name lookups stay guarded.
        val learned = rememberedPickers()
        NamedApps.learned = learned
        val installed = LinkedHashMap(NamedApps.installed(this@AgentAccessibilityService, phone = true))
        for ((pkg, label) in learned) if (pkg !in installed) installed[pkg] = label
        val pickers = installed.filterKeys { NamedApps.isPickerPackage(it) }
        val pickerFields = ArrayList<Pair<String, Any?>>()
        pickerFields.add("count" to pickers.size)
        pickers.keys.take(8).forEachIndexed { index, name -> pickerFields.add("w$index" to name) }
        DiagLog.record("pickers_ready", *pickerFields.toTypedArray())
        if (scopedCommand != commandId) { lastCursorBody = null; rememberedCursorBody = null; pointerFrame = null }
        scopedCommand = commandId
        phoneOperator = operator
        phoneScope = true
        restrictTo(installed)
        targets
    }
    override suspend fun releaseApps(commandId: String) = withContext(Dispatchers.Main.immediate) {
        workerDisplay.clear(commandId)
        if (scopedCommand == commandId) {
            if (phoneScope) previousApp = null
            observedTarget = null
            lastCursorBody = null
            rememberedCursorBody = null
            pointerFrame = null
            phoneOperator = false
            phoneScope = false
            scopedCommand = null
            restrictTo(emptyMap())
        }
    }
    fun endSession() {
        restoreSoftKeyboardMode()
        lastCursorBody = null
        rememberedCursorBody = null
        workerDisplay.clear()
        phoneOperator = false
        phoneScope = false
        scopedCommand = null
        observedTarget = null
        previousApp = null
        restrictTo(emptyMap())
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOWS_CHANGED, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> lastEvent = SystemClock.elapsedRealtime()
        }
    }
    override fun onInterrupt() { lastEvent = SystemClock.elapsedRealtime() }
    override fun onDestroy() {
        pointerFrame = null
        workerDisplay.clear()
        if (current === this) current = null
        super.onDestroy()
    }

    override suspend fun ensureDisplayReady() = workerDisplay.ensureReady()

    override fun unlocked() {
        workerDisplay.requireReady()
    }
    override suspend fun settle() {
        val start = SystemClock.elapsedRealtime()
        val navigation = lastNavigation
        lastNavigation = null
        delay(220)
        // A link may leave the old root active for several frames before Android opens the browser.
        // Only sample after a successful navigation action, never while waiting for a command.
        if (navigation != null) {
            var previous: String? = null
            while (SystemClock.elapsedRealtime() - start < 2000) {
                if (Build.VERSION.SDK_INT >= 33) clearCache()
                val pkg = foregroundPackage()
                if (pkg != null && pkg == previous && (pkg != navigation.source ||
                        SystemClock.elapsedRealtime() >= navigation.waitUntil)) break
                previous = pkg
                delay(85)
            }
        }
        while (SystemClock.elapsedRealtime() - lastEvent < 200 && SystemClock.elapsedRealtime() - start < 1800) delay(100)
    }

    internal fun safePreviewWindow(root: AccessibilityNodeInfo, pkg: String, budget: ObserveBudget? = null, auxiliary: Boolean = false): Boolean {
        var remaining = 2400
        val browser = isWebBrowserPackage(pkg)
        fun check(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (--remaining < 0 || depth > 52 || node.packageName?.toString() != pkg) return false
            if (budget != null && budget.expired()) return false
            if (!node.isVisibleToUser) return true
            val text = listOfNotNull(if (node.isInputField()) null else node.text, node.contentDescription, node.hintText, node.viewIdResourceName, node.paneTitle).joinToString(" ")
            // beta.46: only a password/OTP input or a control with a sensitive label makes the screen
            // sensitive; article text that merely mentions a password or 인증 is page content.
            // beta.49: the same per-node verdict as the walk — a browser popup row (autofill) is
            // skipped, a real password field or credential input still blocks the preview.
            val verdict = sensitiveVerdict(
                password = node.isPassword, inputField = node.isInputField(), clickable = node.isClickable, checkable = node.isCheckable,
                inAuxWindow = auxiliary, inImeWindow = false, web = browser, browser = browser,
                credentialWord = credentialWords.containsMatchIn(text), challengeWord = challengeWords.containsMatchIn(text),
                privateControl = privateControls.containsMatchIn(text))
            if (verdict == SensitiveVerdict.BLOCK) return false
            if (verdict == SensitiveVerdict.SKIP) return true
            if (hasProtectedEditorContext(text)) return false
            return (0 until node.childCount).all { i -> node.getChild(i)?.let { check(it, depth + 1) } == true }
        }
        return check(root, 0)
    }

    // ---- Ring buffers / helpers for hard-timeout accessibility IPC --------------------------------

    internal fun rootNow(timeoutMs: Long = ROOT_TIMEOUT_MS): AccessibilityNodeInfo? =
        AccessibilityIpc.orNull("rootInActiveWindow", timeoutMs) { rootInActiveWindow }

    internal fun currentWindows(timeoutMs: Long = WINDOWS_TIMEOUT_MS): List<AccessibilityWindowInfo> =
        AccessibilityIpc.orNull("windows", timeoutMs) { windows } ?: emptyList()

    internal fun globalNow(action: Int, timeoutMs: Long = GLOBAL_ACTION_TIMEOUT_MS): Boolean? =
        AccessibilityIpc.orNull("global_action", timeoutMs) { performGlobalAction(action) }

    internal fun windowRootNow(window: AccessibilityWindowInfo, timeoutMs: Long = ROOT_TIMEOUT_MS): AccessibilityNodeInfo? =
        AccessibilityIpc.orNull("window_root", timeoutMs) { window.root }

    // ---- beta.49: window scan of the allowed scope, picker adoption, window diagnostics ----------

    private data class PickedWindow(val root: AccessibilityNodeInfo, val pkg: String, val window: AccessibilityWindowInfo, val type: Int)
    private class WindowScan(val windows: List<AccessibilityWindowInfo>, val roots: Map<Int, AccessibilityNodeInfo>, val candidates: List<WindowCandidate>)

    private fun windowKind(type: Int): Int = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> WindowKinds.APPLICATION
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowKinds.INPUT_METHOD
        AccessibilityWindowInfo.TYPE_SYSTEM -> WindowKinds.SYSTEM
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> WindowKinds.ACCESSIBILITY_OVERLAY
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> WindowKinds.SPLIT_SCREEN_DIVIDER
        else -> WindowKinds.OTHER
    }

    private fun scanWindows(windows: List<AccessibilityWindowInfo>): WindowScan {
        val roots = LinkedHashMap<Int, AccessibilityNodeInfo>()
        val candidates = windows.map { w ->
            val r = runCatching { windowRootNow(w) }.getOrNull()
            if (r != null) roots[w.id] = r
            WindowCandidate(w.id, w.type == AccessibilityWindowInfo.TYPE_APPLICATION, w.layer, w.isFocused,
                Rect().also(w::getBoundsInScreen).isEmpty, active = w.isActive, hasRoot = r != null,
                pkg = r?.packageName?.toString().orEmpty(), type = windowKind(w.type))
        }
        return WindowScan(windows, roots, candidates)
    }

    private fun pickAllowedWindow(scan: WindowScan, apps: Map<String, String>): PickedWindow? {
        for (id in fallbackWindowOrder(scan.candidates, apps.keys)) {
            val candidate = scan.candidates.firstOrNull { it.id == id } ?: continue
            val window = scan.windows.firstOrNull { it.id == id } ?: continue
            val r = scan.roots[id] ?: continue
            if (candidate.pkg in apps) return PickedWindow(r, candidate.pkg, window, candidate.type)
        }
        return null
    }

    private fun recordWindows(event: String, candidates: List<WindowCandidate>) {
        val fields = ArrayList<Pair<String, Any?>>()
        fields.add("count" to candidates.size)
        windowDump(candidates).forEachIndexed { index, line -> fields.add("w$index" to line) }
        DiagLog.record(event, *fields.toTypedArray())
    }

    private fun collectLabels(root: AccessibilityNodeInfo): List<String> = AccessibilityIpc.orNull("picker_labels", 1_200L) {
        val out = ArrayList<String>()
        var visited = 0
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (visited >= 60 || depth > 8 || out.size >= 30) return
            visited++
            n.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it.take(80)) }
            n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it.take(80)) }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        runCatching { walk(root, 0) }
        out
    } ?: emptyList()

    private fun pickerPrefs() = getSharedPreferences("pocket_worker_pickers", MODE_PRIVATE)

    private fun rememberedPickers(): Map<String, String> = runCatching {
        pickerPrefs().all.mapNotNull { entry ->
            val key = entry.key ?: return@mapNotNull null
            if (!key.startsWith("pkg:")) return@mapNotNull null
            val label = entry.value as? String ?: return@mapNotNull null
            key.removePrefix("pkg:") to label
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun rememberPicker(pkg: String, label: String) {
        runCatching { pickerPrefs().edit().putString("pkg:$pkg", label).apply() }
    }

    /**
     * beta.49: with packageNames restricted, a window of a package outside the scope cannot be seen
     * at all (rootInActiveWindow is null, getWindows() does not list it). For an instant the
     * restriction is lifted and every window is written to the diagnostic log (package, type, root,
     * focus, active, layer). Then either the front window already belongs to the scope (it was only
     * hidden from the restricted list — its root is returned) or a picker-like window of a package
     * the scope does not know (an OEM photo picker, the GMS backport picker, the system resolver) is
     * in front and its package is adopted into the phone-operator scope. The walk itself still
     * reads only packages in `targets`.
     */
    private class WideLook(val root: AccessibilityNodeInfo?, val pkg: String, val adopted: Map<String, String>?)

    private fun wideLook(apps: Map<String, String>): WideLook? {
        val base = serviceInfo ?: return null
        val narrowed = apps.keys.ifEmpty { setOf(packageName) }.toTypedArray()
        base.packageNames = emptyArray()
        if (!applyServiceInfo(base)) return null
        try {
            val all = AccessibilityIpc.orNull("windows", WINDOWS_TIMEOUT_MS) { windows }.orEmpty()
            val scan = scanWindows(all)
            recordWindows("observe_all_windows", scan.candidates)
            val already = pickAllowedWindow(scan, apps)
            if (already != null) return WideLook(already.root, already.pkg, null)
            val id = adoptableWindowOrder(scan.candidates, apps.keys).firstOrNull() ?: return null
            val window = scan.windows.firstOrNull { it.id == id } ?: return null
            val r = scan.roots[id] ?: return null
            val adoptedPkg = r.packageName?.toString().orEmpty()
            if (adoptedPkg.isEmpty() || adoptedPkg in apps) return null
            val label = pickerLabelFor(adoptedPkg, collectLabels(r))
            val kept = label in PICKER_LABELS
            targets = LinkedHashMap(apps).apply { put(adoptedPkg, label) }
            if (kept) {
                NamedApps.learned = NamedApps.learned + (adoptedPkg to label)
                rememberPicker(adoptedPkg, label)
            }
            restrictTo(targets)
            DiagLog.record("picker_adopted", "pkg" to adoptedPkg, "label" to label, "type" to windowKind(window.type), "kept" to kept)
            return WideLook(null, adoptedPkg, targets)
        } finally {
            // Nothing adopted: put the original narrowed scope back.
            if (targets.keys == apps.keys) {
                serviceInfo?.let { info ->
                    info.packageNames = narrowed
                    info.flags = info.flags or requiredServiceFlags()
                    applyServiceInfo(info)
                }
            }
        }
    }

    private class ObserveState {
        val items = ArrayList<JSONObject>()
        val byId = LinkedHashMap<String, AccessibilityNodeInfo>()
        val rows = LinkedHashMap<String, String>()
        val order = LinkedHashMap<String, Int>()
        val webPaths = LinkedHashSet<String>()
        val panes = ArrayList<String>()
        val rawTexts = ArrayList<String>()
        val windowOrder = LinkedHashMap<String, Int>()
        val auxiliaryWindows = LinkedHashSet<Int>()
        var visited = 0; var counted = 0; var chars = 0
        var extraControls = 0; var extraChars = 0
        var truncated = false; var timedOut = false
    }

    private class PartialObservation(
        val observationId: String, val pkg: String, val window: Int, val screen: Rect, val panes: List<String>,
        val items: List<JSONObject>, val byId: Map<String, AccessibilityNodeInfo>, val rows: Map<String, String>,
        val order: Map<String, Int>, val webPaths: Set<String>, val windowOrder: Map<String, Int>,
        val auxiliaryWindows: Set<Int>, val rawTexts: List<String>, val visited: Int, val truncated: Boolean,
        val timedOut: Boolean, val web: Boolean, val directPhone: Boolean, val apps: Map<String, String>
    )

    private inner class TreeWalk(
        private val pkg: String, private val directPhone: Boolean, private val budget: ObserveBudget,
        private val state: ObserveState, private val publish: () -> Unit,
        // beta.49: an extra window of the same app (a popup, an autofill list) is treated with
        // more leniency by the sensitive guard; a keyboard window is never the page.
        private val auxiliary: Boolean = false, private val imeWindow: Boolean = false
    ) {
        private val browser = isWebBrowserPackage(pkg)
        private var limitVisited = 0; private var limitNodes = 0; private var limitChars = 0; private var limitRaw = 0
        // beta.46: after the summary budget is full, keep collecting real controls (buttons, inputs)
        // -- for example the controls of Chrome's open publish panel -- instead of dropping them.
        private val maxExtraControls = 180
        private val maxExtraChars = 16_000

        fun run(root: AccessibilityNodeInfo, prefix: String, visitedLimit: Int, nodeLimit: Int, charLimit: Int, rawLimit: Int) {
            limitVisited = visitedLimit; limitNodes = nodeLimit; limitChars = charLimit; limitRaw = rawLimit
            walk(root, prefix, 0, null, false)
        }

        private fun walk(n: AccessibilityNodeInfo, path: String, depth: Int, itemRoot: String?, insideWeb: Boolean) {
            publish()
            if (state.visited >= limitVisited || depth > 25) { state.truncated = true; return }
            state.visited++
            if (budget.expired()) { state.truncated = true; state.timedOut = true; return }
            if (Build.VERSION.SDK_INT < 33 && !n.refreshNow()) { state.truncated = true; return }
            if (!n.isVisibleToUser) return
            val className = n.className?.toString().orEmpty()
            val web = insideWeb || className == "android.webkit.WebView" || className.endsWith(".WebView")
            if (web) { budget.enterWeb(); state.webPaths.add(path) }
            if (n.drawingOrder > 0) state.order[path] = n.drawingOrder
            val row = if (n.collectionItemInfo != null) path else itemRoot
            n.paneTitle?.let { state.panes.add(it.toString()) }
            val label = n.text?.toString().orEmpty().take(180)
            val desc = n.contentDescription?.toString().orEmpty().take(120)
            val rid = n.viewIdResourceName.orEmpty().takeLast(96)
            val hint = n.hintText?.toString().orEmpty().take(120)
            val metadata = listOf(desc, rid, hint, n.paneTitle?.toString().orEmpty(), if (n.isInputField()) "" else label).joinToString(" ")
            // beta.49: per-node verdict. BLOCK cancels the observation (a password field, a credential
            // input, an identity-verification or captcha control, a private agent secret); SKIP leaves
            // only that node (and its children) out — a browser's autofill popup row while the
            // keyboard is up is browser UI, not the page, and must not cancel the whole screen.
            if (n.isPassword || n.isInputField() || n.isClickable || n.isCheckable) {
                val credentialHit = credentialWords.containsMatchIn(metadata)
                val challengeHit = challengeWords.containsMatchIn(metadata)
                val privateHit = phoneScope && privateControls.containsMatchIn(metadata)
                val verdict = sensitiveVerdict(n.isPassword, n.isInputField(), n.isClickable, n.isCheckable,
                    inAuxWindow = auxiliary, inImeWindow = imeWindow, web = web, browser = browser,
                    credentialWord = credentialHit, challengeWord = challengeHit, privateControl = privateHit)
                if (verdict != SensitiveVerdict.ALLOW) {
                    val hit = (if (challengeHit) challengeWords else if (credentialHit) credentialWords else privateControls)
                        .find(metadata)?.value?.take(30).orEmpty()
                    val why = when { n.isPassword -> "password"; challengeHit -> "challenge"; credentialHit -> "credential"; else -> "private" }
                    val note = arrayOf<Pair<String, Any?>>(
                        "pkg" to pkg, "why" to why, "hit" to hit,
                        "cls" to className.substringAfterLast('.').take(40), "rid" to rid.substringAfterLast('/').take(48),
                        "flags" to "in=${if (n.isInputField()) 1 else 0},cl=${if (n.isClickable) 1 else 0},ck=${if (n.isCheckable) 1 else 0},aux=${if (auxiliary) 1 else 0},ime=${if (imeWindow) 1 else 0},web=${if (web) 1 else 0}",
                        "depth" to depth, "win" to n.windowId)
                    if (verdict == SensitiveVerdict.SKIP) {
                        DiagLog.record("guard_skip", *note)
                        return
                    }
                    DiagLog.record("guard_sensitive", *note)
                    enableComposerIme(false)
                    throw ManualAction(R.string.sensitive_screen)
                }
            }
            // Every label of the raw tree is kept (up to rawLimit) separate from the summary budget, so
            // a check like the draft-cleanup allowance never depends on a cut-off summary.
            if (state.rawTexts.size < limitRaw) {
                if (label.isNotBlank()) state.rawTexts.add(label)
                if (desc.isNotBlank() && desc != label) state.rawTexts.add(desc)
                if (hint.isNotBlank() && hint != label && hint != desc) state.rawTexts.add(hint)
            }
            val summaryFull = state.counted >= limitNodes || state.chars >= limitChars
            val input = n.isInputField()
            val overflowControl = summaryFull && directPhone && (n.isClickable || input) &&
                state.extraControls < maxExtraControls && state.extraChars < maxExtraChars
            if (summaryFull) state.truncated = true
            if (!summaryFull || overflowControl) {
                val rect = Rect().also(n::getBoundsInScreen)
                if (!rect.isEmpty && (label.isNotBlank() || desc.isNotBlank() || n.isClickable || input || n.isScrollable ||
                        directPhone && (n.isEditorSurface() || n.isPlaybackSurface() || rid.isNotEmpty() && n.isFocusable))) {
                    val item = JSONObject().put("id", path).put("bounds", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
                    if (label.isNotBlank()) item.put("text", label)
                    if (desc.isNotBlank()) item.put("description", desc)
                    if (rid.isNotBlank()) item.put("resourceId", rid)
                    item.put("clickable", n.isClickable)
                    if (input) item.put("editable", true)
                    if (n.isScrollable) item.put("scrollable", true)
                    state.items.add(item)
                    state.byId[path] = n
                    if (row != null) state.rows[path] = row
                    val cost = label.length + desc.length + rid.length
                    if (overflowControl) { state.extraControls++; state.extraChars += cost }
                    else { state.counted++; state.chars += cost }
                }
            }
            val collection = n.collectionInfo != null || className.substringAfterLast('.') in setOf("RecyclerView", "ListView", "GridView")
            for (i in 0 until n.childCount) {
                if (state.visited >= limitVisited || (summaryFull && state.rawTexts.size >= limitRaw) || depth >= 25) { state.truncated = true; break }
                if (budget.expired()) { state.truncated = true; state.timedOut = true; break }
                val childPath = "$path.$i"
                n.getChild(i)?.let { walk(it, childPath, depth + 1, if (collection) childPath else row, web) }
            }
        }
    }

    /**
     * Reads the active screen. The whole walk runs on the accessibility IPC pool with a hard limit
     * ([OBSERVE_HARD_TIMEOUT_MS]) instead of the main thread, and the walk itself stops at
     * [OBSERVE_WALK_BUDGET_MS] (or [OBSERVE_WEB_BUDGET_MS] once a WebView is reached). When the limit
     * is hit the partial snapshot collected so far is returned with truncated/timedOut set, so a busy
     * WebView page can never hold the loop.
     */
    override fun observe(): Observation {
        val started = SystemClock.elapsedRealtime()
        val previousBody = lastCursorBody ?: rememberedCursorBody
        lastCursorBody = null
        val observationId = UUID.randomUUID().toString()
        val apps = targets
        val directPhone = phoneScope && phoneOperator
        val published = java.util.concurrent.atomic.AtomicReference<PartialObservation?>(null)
        var completed: Observation? = null
        var hardTimeout = false
        var failure: Throwable? = null
        try {
            completed = AccessibilityIpc.call("observe", OBSERVE_HARD_TIMEOUT_MS) {
                observeWalk(observationId, previousBody, apps, directPhone) { snapshot -> published.set(snapshot) }
            }
        } catch (e: AccessibilityIpc.HardTimeout) {
            hardTimeout = true
        } catch (e: ManualAction) {
            failure = e
        } catch (e: RuntimeException) {
            failure = e
        }
        if (failure != null) {
            DiagLog.record("observe_error", "exc" to failure.javaClass.simpleName, "msg" to (failure.message ?: ""),
                "ms" to (SystemClock.elapsedRealtime() - started))
            throw failure
        }
        val elapsed = SystemClock.elapsedRealtime() - started
        val result = completed ?: run {
            val snap = published.get()
            if (snap != null) observationFromPartial(snap, directPhone, previousBody)
            else minimalObservation(observationId, directPhone)
        }
        DiagLog.record("observe", "ms" to elapsed, "nodes" to result.nodes.size, "truncated" to result.body.optBoolean("truncated"),
            "timedOut" to (hardTimeout || result.timedOut), "visited" to result.visitedCount, "web" to result.webPaths.isNotEmpty(),
            "hard" to hardTimeout, "pkg" to result.pkg)
        if (result.pkg == BLOG_APP_PACKAGE) {
            val evidence = result.draftDeleteEvidence()
            DiagLog.record("draft_delete", "allowed" to evidence.allowed, "draftReason" to evidence.reason, "texts" to evidence.texts,
                "listCue" to evidence.cue, "primary" to evidence.primary, "prompt" to evidence.prompt, "payment" to evidence.payment)
        }
        return result
    }

    private fun finishObservation(observed: Observation, pkg: String, window: Int, previousBody: CursorBody?, directPhone: Boolean): Observation {
        if (directPhone && pkg.isNotEmpty()) {
            synchronized(observeLock) {
                observed.previousCursorBody = previousBody?.takeIf { it.title.windowId == window && it.title.packageName?.toString() == pkg }
                val cursor = runCatching { observed.cursorBody }.getOrNull()
                lastCursorBody = cursor
                if (cursor != null) rememberedCursorBody = cursor
            }
            enableComposerIme(activeBodyWindow == (pkg to window) || lastCursorBody != null || observed.bodyAnchor != null || observed.focusedEditor?.isInputField() == true)
        }
        return observed
    }

    private fun observeWalk(
        observationId: String, previousBody: CursorBody?, initialApps: Map<String, String>, directPhone: Boolean,
        publish: (PartialObservation) -> Unit
    ): Observation {
        unlocked()
        if (Build.VERSION.SDK_INT >= 33) clearCache()
        var apps = initialApps
        var root: AccessibilityNodeInfo?
        var pkg: String
        var picked: PickedWindow? = null
        // beta.49: a picker's bottom sheet or a system overlay can be the front window while
        // rootInActiveWindow is null or belongs to a package outside the scope. Every visible window
        // of the scope is a candidate (not only TYPE_APPLICATION; system windows too), focused
        // first, then active, then topmost layer. A picker sliding up can take a few frames to show
        // its root, so the look is repeated up to three times 120 ms apart.
        var attempt = 0
        while (true) {
            root = rootInActiveWindow
            pkg = root?.packageName?.toString().orEmpty()
            if (root != null && pkg in apps) break
            root = null; pkg = ""
            val scan = scanWindows(AccessibilityIpc.orNull("windows", WINDOWS_TIMEOUT_MS) { windows }.orEmpty())
            picked = pickAllowedWindow(scan, apps)
            if (picked != null) { root = picked.root; pkg = picked.pkg; break }
            if (!directPhone || attempt >= 2) {
                recordWindows("observe_windows", scan.candidates)
                break
            }
            attempt++
            SystemClock.sleep(120)
        }
        if ((root == null || pkg !in apps) && directPhone && phoneOperator) {
            // beta.49: still nothing readable — look at every window once (packageNames lifted for
            // an instant), write them to the diagnostic log, and adopt a picker window of a package
            // the scope does not know yet (an OEM photo picker, the GMS backport picker).
            val wide = wideLook(apps)
            if (wide?.adopted != null) {
                apps = wide.adopted
                root = null; pkg = ""
                var retry = 0
                while (retry < 3 && (root == null || pkg !in apps)) {
                    if (retry > 0) SystemClock.sleep(70)
                    val again = rootNow()
                    val againPkg = again?.packageName?.toString().orEmpty()
                    if (again != null && againPkg in apps) { root = again; pkg = againPkg } else {
                        val scan = scanWindows(AccessibilityIpc.orNull("windows", WINDOWS_TIMEOUT_MS) { windows }.orEmpty())
                        val second = pickAllowedWindow(scan, apps)
                        if (second != null) { root = second.root; pkg = second.pkg }
                    }
                    retry++
                }
            } else if (wide != null && wide.root != null && wide.pkg in apps) {
                root = wide.root; pkg = wide.pkg
            }
        }
        if (root != null) observedTarget = scopedCommand?.takeIf { pkg in apps }?.let { it to pkg }
        if (pkg !in apps || root == null) {
            enableComposerIme(false)
            val body = JSONObject().put("observationId", observationId).put("allowedApps", JSONObject(apps))
                .put("screen", "APP_SELECTION").put("allowedActions", JSONArray(listOf("LAUNCH_APP", "ASK_USER", "DONE")))
            return Observation(observationId, "", -1, body, "APP_SELECTION", emptyMap())
        }
        val budget = ObserveBudget()
        val state = ObserveState()
        state.panes.add(root.className?.toString().orEmpty())
        val screen = Rect().also(root::getBoundsInScreen)
        val maxVisited = if (directPhone) 2400 else 400
        val maxNodes = if (directPhone) 320 else 100
        val maxChars = if (directPhone) 32_000 else 7500
        val rawLimit = if (directPhone) 1500 else 0
        var lastPublish = 0L
        fun snapshot() = PartialObservation(
            observationId, pkg, root.windowId, Rect(screen), ArrayList(state.panes), ArrayList(state.items),
            LinkedHashMap(state.byId), LinkedHashMap(state.rows), LinkedHashMap(state.order), LinkedHashSet(state.webPaths),
            LinkedHashMap(state.windowOrder), LinkedHashSet(state.auxiliaryWindows), ArrayList(state.rawTexts),
            state.visited, state.truncated, state.timedOut, budget.webSeen, directPhone, apps)
        fun publishNow() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastPublish < 120) return
            lastPublish = now
            runCatching { publish(snapshot()) }
        }
        TreeWalk(pkg, directPhone, budget, state, ::publishNow).run(root, "r", maxVisited, maxNodes, maxChars, rawLimit)
        val allWindows = AccessibilityIpc.orNull("windows", WINDOWS_TIMEOUT_MS) { windows }.orEmpty()
        state.windowOrder["r"] = allWindows.firstOrNull { it.id == root.windowId }?.layer ?: 0
        var auxiliarySafe = true
        if (directPhone && !state.timedOut) {
            // The active window is not the whole screen. A popup menu or a floating editor toolbar
            // (for example the photo '대표' button or the text style menu) can live in another
            // window of the same app. Walk those windows too, with a small budget of their own so a
            // long post body that truncates the main window cannot hide them.
            val extras = allWindows.filter { it.id != root.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                !Rect().also(it::getBoundsInScreen).isEmpty }.sortedBy { it.layer }
            var index = 0
            for (window in extras) {
                if (budget.expired()) { state.timedOut = true; state.truncated = true; break }
                val extraRoot = windowRootNow(window) ?: continue
                if (extraRoot.packageName?.toString() != pkg) continue
                index++
                val prefix = "r~$index"
                if (auxiliarySafe && !safePreviewWindow(extraRoot, pkg, budget, auxiliary = true)) auxiliarySafe = false
                val beforeVisited = state.visited
                TreeWalk(pkg, directPhone, budget, state, ::publishNow, auxiliary = true).run(extraRoot, prefix,
                    beforeVisited + 400, state.counted + 120, state.chars + 8_000, state.rawTexts.size + 400)
                state.auxiliaryWindows.add(window.id)
                state.windowOrder[prefix] = window.layer
            }
        }
        val truncated = state.truncated
        val nodes = JSONArray()
        for (item in state.items) nodes.put(item)
        val body = JSONObject().put("observationId", observationId).put("allowedApps", JSONObject(apps))
            .put("package", pkg).put("window", root.windowId).put("nodes", nodes).put("truncated", truncated)
            .put("screenBounds", JSONArray(listOf(screen.left, screen.top, screen.right, screen.bottom)))
        if (state.timedOut) body.put("timedOut", true)
        if (directPhone && truncated && !state.timedOut && Build.VERSION.SDK_INT >= 33 && auxiliarySafe &&
            safePreviewWindow(root, pkg, budget)) body.put("previewChecked", true)
        val fingerprint = hash(pkg + "|" + root.windowId + "|" + screen.flattenToString() + "|" + state.panes + "|" + nodes + "|" + state.order + "|" + state.windowOrder + "|" + state.auxiliaryWindows.sorted())
        lastObservedPkg = pkg
        lastObservedWindow = root.windowId
        lastObservedScreen = Rect(screen)
        val observed = Observation(observationId, pkg, root.windowId, body, fingerprint, state.byId, state.rows, state.panes, state.order, directPhone,
            ownerConfirmation = !directPhone || store.ownerConfirmation, auxiliaryWindows = state.auxiliaryWindows,
            windowOrder = state.windowOrder, webPaths = state.webPaths, rawTexts = state.rawTexts,
            visitedCount = state.visited, timedOut = state.timedOut)
        return finishObservation(observed, pkg, root.windowId, previousBody, directPhone)
    }

    private fun observationFromPartial(snap: PartialObservation, directPhone: Boolean, previousBody: CursorBody?): Observation {
        val nodes = JSONArray()
        for (item in snap.items) nodes.put(item)
        val body = JSONObject().put("observationId", snap.observationId).put("allowedApps", JSONObject(snap.apps))
            .put("package", snap.pkg).put("window", snap.window).put("nodes", nodes).put("truncated", true)
            .put("screenBounds", JSONArray(listOf(snap.screen.left, snap.screen.top, snap.screen.right, snap.screen.bottom)))
            .put("timedOut", true)
        val fingerprint = hash("partial|" + snap.pkg + "|" + snap.window + "|" + snap.screen.flattenToString() + "|" + snap.panes + "|" + nodes + "|" + snap.order + "|" + snap.windowOrder + "|" + snap.auxiliaryWindows.sorted())
        val observed = Observation(snap.observationId, snap.pkg, snap.window, body, fingerprint, snap.byId, snap.rows, snap.panes, snap.order, directPhone,
            ownerConfirmation = !directPhone || store.ownerConfirmation, auxiliaryWindows = snap.auxiliaryWindows,
            windowOrder = snap.windowOrder, webPaths = snap.webPaths, rawTexts = snap.rawTexts,
            visitedCount = snap.visited, timedOut = true)
        lastObservedPkg = snap.pkg
        lastObservedWindow = snap.window
        lastObservedScreen = Rect(snap.screen)
        return finishObservation(observed, snap.pkg, snap.window, previousBody, directPhone)
    }

    private fun minimalObservation(observationId: String, directPhone: Boolean): Observation {
        val lastPkg = lastObservedPkg.takeIf { it in targets }.orEmpty()
        val lastWindow = if (lastPkg.isEmpty()) -1 else lastObservedWindow
        val screen = lastObservedScreen ?: Rect()
        val body = JSONObject().put("observationId", observationId).put("allowedApps", JSONObject(targets)).put("truncated", true)
            .put("timedOut", true).put("nodes", JSONArray())
            .put("screenBounds", JSONArray(listOf(screen.left, screen.top, screen.right, screen.bottom)))
        if (lastPkg.isNotEmpty()) body.put("package", lastPkg).put("window", lastWindow)
        val observed = Observation(observationId, lastPkg, lastWindow, body, "TIMEOUT|" + observationId,
            emptyMap(), emptyMap(), emptyList(), emptyMap(), directPhone,
            ownerConfirmation = !directPhone || store.ownerConfirmation, timedOut = true)
        return finishObservation(observed, lastPkg, lastWindow, null, directPhone)
    }

    fun target(action: JSONObject, o: Observation): AccessibilityNodeInfo? {
        if (!action.has("nodeId") && action.optString("type") != "CLICK") return null
        val id = intendedNodeId(action, o) ?: throw ManualAction(R.string.unknown_target)
        return o.nodes[id] ?: throw ManualAction(R.string.missing_item)
    }
    override fun buttonLabel(action: JSONObject, o: Observation): String? =
        if (action.optString("type") == "CLICK") intendedNodeId(action, o)?.let { o.clickControl(it)?.label } else null

    override fun approvalSummary(action: JSONObject, o: Observation): String? {
        val type = action.getString("type")
        if (type in setOf("TYPE_AT_POINT","POINTER_TAP","ENTER")) {
            if (!phoneOperator || o.pkg !in targets || o.operatorNeedsOwner(action,null) || type=="ENTER" && !canEnter(o)) throw ScreenChanged()
            return null
        }
        if (type == "TYPE_BODY") {
            if (!phoneOperator || o.cursorBody == null || o.operatorNeedsOwner(action, null)) throw ScreenChanged()
            return null
        }
        if (type in setOf("DELETE_CHARS", "REPLACE_TEXT", "KEY", "MOVE_CURSOR", "SELECT_TEXT", "SELECT_RANGE")) {
            if (!phoneOperator || o.cursorBody == null || o.operatorNeedsOwner(action, null)) throw ScreenChanged()
            return null
        }
        if (type !in setOf("CLICK", "TYPE", "TYPE_KEYS", "BACK", "SCROLL")) return null
        val node = target(action, o)
        val selected = intendedNodeId(action, o)
        val click = if (type == "CLICK") {
            selected?.let(o::clickControl) ?: throw ManualAction(R.string.unlabelled)
        } else null
        val operatorReview = phoneScope && phoneOperator && o.pkg in targets
        if (operatorReview && !o.operatorNeedsOwner(action, click?.label)) return null
        if (!operatorReview && type == "TYPE" && node != null && o.isDraftInput(node)) return null
        val targetId = click?.id ?: selected
        val branch = if (targetId == null) emptyList() else o.nodes.filter { (id,n) ->
            id == targetId || (n.isClickable && targetId.startsWith("$id.")) || (click != null && id.startsWith("$targetId."))
        }.values
        val text = branch.flatMap { listOfNotNull(it.text,it.contentDescription,it.viewIdResourceName?.substringAfterLast('/')) }.joinToString(" ")
        val items = o.body.getJSONArray("nodes")
        val labels = (0 until items.length()).map { items.getJSONObject(it) }
            .flatMap { listOf(it.optString("text"), it.optString("description")) }.filter { it.isNotBlank() }.distinct()
        val context = labels.filter { risky.containsMatchIn(it) || price.containsMatchIn(it) || it.contains("받는") || it.contains("수신") }
        val routine = when (type) {
            "SCROLL" -> true
            "CLICK" -> click != null && (routineButton.matches(click.label.trim()) || isDraftLabel(click.label))
            "TYPE" -> node != null && listOf(node.hintText,node.contentDescription,node.viewIdResourceName?.substringAfterLast('/')).any {
                it?.contains("검색")==true || it?.contains("search",ignoreCase=true)==true
            }
            else -> false
        }
        val reviewContext = labels.any(transaction::containsMatchIn) || (context.isNotEmpty() && !routine)
        val publishing = type == "CLICK" && Regex("발행|게시|포스팅|올리기|publish|\\bpost\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
        if (!operatorReview && !publishing && !reviewContext && !risky.containsMatchIn(text) && !(type == "CLICK" && (text.isBlank() || o.pkg == "com.kakao.talk")) &&
            !(type == "TYPE" && o.pkg == "com.kakao.talk")) return null
        val details = (context + labels.take(5)).distinct().joinToString(" · ").take(320)
        return (targets[o.pkg] + " · " + type + " · " + text.take(100) + "\n" + details +
            if (type == "TYPE") "\n" + tr(R.string.target_text,action.getString("text").take(100)) else "").take(600)
    }

    private fun launchSelected(pkg: String) {
        require(pkg in targets)
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: throw ManualAction(R.string.install_app)
        startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        previousApp = pkg
        previousAt = SystemClock.elapsedRealtime()
    }

    private fun homePackages(): Set<String> {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return packageManager.queryIntentActivities(home,0).map { it.activityInfo.packageName }.toSet()
    }

    internal suspend fun restoreAfterWake(commandId: String, ready: () -> Boolean) {
        val (observedJob,app) = observedTarget ?: return
        if (observedJob!=commandId || scopedCommand!=commandId || app !in targets || !ready()) return
        val homes=homePackages()
        val expected = commandId to app
        val onHome = kotlinx.coroutines.withTimeoutOrNull(2_000) {
            var previous: String? = null
            var since = SystemClock.elapsedRealtime()
            while (ready() && scopedCommand == commandId && observedTarget == expected) {
                val current = foregroundPackage()
                val now = SystemClock.elapsedRealtime()
                if (current != previous) { previous = current; since = now }
                if (current == app || current in homes) {
                    if (now - since >= 420) return@withTimeoutOrNull current in homes
                } else if (current != null && current != packageName && current != "com.android.systemui") {
                    return@withTimeoutOrNull false
                }
                delay(80)
            }
            false
        } == true
        if (!onHome || !ready() || scopedCommand != commandId || observedTarget != expected || foregroundPackage() !in homes) return
        val intent=packageManager.getLaunchIntentForPackage(app) ?: return
        intent.flags=Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION or Intent.FLAG_ACTIVITY_NO_ANIMATION
        try { startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) { return }
        catch (_: SecurityException) { return }
        kotlinx.coroutines.withTimeoutOrNull(2500) {
            while (ready() && foregroundPackage() in homes) delay(100)
        }
    }

    private fun foregroundPackage(): String? {
        // beta.49: rootInActiveWindow can be empty for a moment while a picker bottom sheet or
        // another window of the scope is coming up; fall back to the focused / active / topmost
        // window of the allowed scope from the window list.
        rootNow()?.let { root ->
            return try { root.packageName?.toString() } finally { if (Build.VERSION.SDK_INT < 33) root.recycle() }
        }
        val picked = pickAllowedWindow(scanWindows(currentWindows()), targets) ?: return null
        val root = picked.root
        return try { root.packageName?.toString() } finally { if (Build.VERSION.SDK_INT < 33) root.recycle() }
    }

    // beta.49: the active root is taken from the window being operated on when rootInActiveWindow is
    // briefly empty (a system file/photo picker opening or closing over the app) — any window kind
    // of that id except the keyboard.
    private fun allowedWindowRoot(pkg: String, windowId: Int): AccessibilityNodeInfo? {
        val window = currentWindows().firstOrNull { it.id == windowId && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return null
        val root = windowRootNow(window) ?: return null
        return root.takeIf { it.packageName?.toString() == pkg }
    }

    override suspend fun openAndConfirm(packageName: String, checkActive: () -> Unit): Boolean =
        withContext(Dispatchers.Main.immediate) {
            require(packageName in targets)
            var launched = false
            var retriedFromHome = false
            val start = SystemClock.elapsedRealtime()
            val until = start + 11000
            do {
                checkActive()
                if (Build.VERSION.SDK_INT >= 33) clearCache()
                val foreground = withContext(Dispatchers.IO) { foregroundPackage() }
                checkActive()
                if (current !== this@AgentAccessibilityService || packageName !in targets) return@withContext false
                try { ensureDisplayReady() } catch (locked: Locked) {
                    if (launched) return@withContext false
                    throw locked
                }
                if (foreground == packageName) {
                    if (launched && phoneOperator) {
                        // A splash screen can disappear as the process crashes. Never tap or relaunch it.
                        delay(320)
                        checkActive()
                        if (Build.VERSION.SDK_INT >= 33) clearCache()
                        if (current !== this@AgentAccessibilityService || packageName !in targets ||
                            withContext(Dispatchers.IO) { foregroundPackage() } != packageName) return@withContext false
                    }
                    previousApp = packageName
                    previousAt = SystemClock.elapsedRealtime()
                    return@withContext true
                }
                if (!launched) {
                    launchSelected(packageName)
                    launched = true
                } else if (!phoneOperator && !retriedFromHome && SystemClock.elapsedRealtime()-start>=5500 && foreground in homePackages()) {
                    retriedFromHome = true
                    launchSelected(packageName)
                }
                delay(100)
            } while (SystemClock.elapsedRealtime() < until)
            false
        }

    override suspend fun perform(action: JSONObject, o: Observation, approval: ApprovalBinding?, beforeTap: () -> Unit) = withContext(Dispatchers.Main.immediate) {
        val currentView = if (approval == null) observe() else try { observe() }
            catch (e: ManualAction) { throw StaleApproval() } catch (e: Locked) { throw StaleApproval() }
        val live = if (approval == null) {
            // beta.47: revalidate + approval summary run under a hard limit (VALIDATE_TIMEOUT_MS) off
            // the main thread, so a synchronous node getter that never answers cannot freeze the
            // service main loop; the action is dropped and the screen is read again instead.
            try {
                AccessibilityIpc.call("perform_check", VALIDATE_TIMEOUT_MS) {
                    val checked = revalidateAction(action, o, currentView)
                    if (approvalSummary(checked, currentView) != null) throw ScreenChanged()
                    checked
                }
            } catch (e: AccessibilityIpc.HardTimeout) { throw ScreenChanged("perform check timeout: " + e.label) }
        } else {
            approval.verify(currentView.fingerprint == o.fingerprint, runCatching { buttonLabel(action, currentView) }.getOrNull())
            action
        }
        val type = live.getString("type")
        if (type == "LAUNCH_APP") {
            launchSelected(live.getString("package"))
            return@withContext
        }
        fun changed(reason: String = "Active window or target changed"): Nothing = if (approval == null) throw ScreenChanged(reason) else throw StaleApproval()
        val active = rootNow() ?: allowedWindowRoot(currentView.pkg, currentView.window) ?: changed()
        if (currentView.pkg !in targets || active.windowId != currentView.window || active.packageName?.toString() != currentView.pkg) changed()
        previousApp = currentView.pkg
        previousAt = SystemClock.elapsedRealtime()
        fun liveTarget(view: Observation, id: String): AccessibilityNodeInfo {
            val node = view.nodes[id] ?: changed()
            val expected = node.identity()
            if (!node.refreshNow() || !node.isVisibleToUser || !node.isEnabled) changed("Target unavailable")
            val targetWindow = node.windowId
            if ((targetWindow != view.window && targetWindow !in view.auxiliaryWindows) || node.packageName?.toString() != view.pkg || node.identity() != expected) changed("Target identity changed")
            val area = if (type=="TYPE") view.bodyAnchor?.takeIf { it.id==id }?.area ?: node.screenBounds() else node.screenBounds()
            if (!view.clearPoint(id,area.centerX(),area.centerY())) changed("Another control covers the target")
            if (visiblePoint(targetWindow, area) == null) changed("Another window covers the target")
            return node
        }
        when (type) {
            "HOME" -> {
                check(phoneScope)
                observedTarget = null
                val homes = homePackages()
                val homeOk = globalNow(GLOBAL_ACTION_HOME) ?: throw ManualAction(R.string.action_timed_out)
                check(homeOk)
                val reached = kotlinx.coroutines.withTimeoutOrNull(5000) {
                    while (true) {
                        unlocked()
                        if (Build.VERSION.SDK_INT >= 33) clearCache()
                        if (foregroundPackage() in homes) break
                        delay(100)
                    }
                    true
                }
                if (reached != true) throw ScreenChanged("Home screen not confirmed")
            }
            "BACK" -> {
                val backOk = globalNow(GLOBAL_ACTION_BACK) ?: throw ManualAction(R.string.action_timed_out)
                check(backOk)
            }
            "CLICK" -> {
                val expected = try { AccessibilityIpc.call("button_label", VALIDATE_TIMEOUT_MS) { buttonLabel(live, currentView) } }
                    catch (e: AccessibilityIpc.HardTimeout) { changed("label timeout: " + e.label) } ?: changed()
                fun checkedControl(): Pair<Observation, ClickControl> {
                    val latest = try { observe() } catch (e: Locked) { if (approval != null) throw StaleApproval() else throw e }
                        catch (e: ManualAction) { if (approval != null) throw StaleApproval() else throw e }
                    // beta.47: the re-check reads and revalidates observed nodes; it runs under a hard
                    // limit off the main thread so a stuck getter ends in ScreenChanged (fresh read).
                    fun check(): ClickControl {
                        val click = if (approval == null) revalidateAction(live, currentView, latest) else live
                        val control = intendedNodeId(click, latest)?.let(latest::clickControl) ?: changed()
                        if (control.label != expected) changed("Button label changed")
                        if (approval != null) approval.verify(latest.fingerprint == currentView.fingerprint, control.label)
                        else if (approvalSummary(click, latest) != null) changed()
                        return control
                    }
                    val control = if (approval == null) {
                        try { AccessibilityIpc.call("click_check", VALIDATE_TIMEOUT_MS) { check() } }
                        catch (e: AccessibilityIpc.HardTimeout) { changed("check timeout: " + e.label) }
                    } else check()
                    return latest to control
                }
                val (view, button) = checkedControl()
                val n = liveTarget(view, button.id)
                approval?.verify(true, button.label)
                if (view.inWebView(button.id)) {
                    // A link inside a WebView (NAVER Npay 전체메뉴 etc.) starts a page load, and the app can
                    // leave ACTION_CLICK unanswered while it loads. A touch at the same spot is what a
                    // finger does, returns at once and is bounded by the gesture timeout.
                    val point = visiblePoint(n.windowId, n.screenBounds()) ?: changed()
                    if (!view.clearPoint(button.id, point.x, point.y)) changed()
                    gesture(Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }, 75, beforeTap)
                } else {
                    beforeTap()
                    val answered = nodeAction { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                    if (answered == null) throw ManualAction(R.string.node_action_unanswered)
                    if (!answered) {
                        if (approval != null) throw StaleApproval()
                        val (last, retry) = checkedControl()
                        val target = liveTarget(last, retry.id)
                        if (target != n || last.body.optBoolean("truncated") || !target.isClickable) changed()
                        val point = visiblePoint(last.window, target.screenBounds()) ?: changed()
                        if (!last.clearPoint(retry.id, point.x, point.y)) changed()
                        gesture(Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }, 75, beforeTap)
                    }
                }
            }
            "POINTER_TAP" -> {
                if (Build.VERSION.SDK_INT < 33 || !pointerAvailable(currentView)) changed()
                val point = consumeTapPoint(currentView, live)
                gesture(Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }, 75, beforeTap)
            }
            "ENTER" -> sendEditorEnter(currentView)
            "TYPE_AT_POINT" -> {
                if (Build.VERSION.SDK_INT < 33 || !pointerAvailable(currentView)) changed()
                typeAtPoint(currentView,live)
            }
            "TYPE_BODY" -> {
                if (!phoneOperator || Build.VERSION.SDK_INT < 33 || !currentView.sameCursorComposer(o, true)) changed()
                enterCursorBody(currentView,live.getString("text"),live.takeIf { it.has("previewId") })
                // The keyboard covers half of the editor after a long body was typed. Hide it without
                // BACK or a tap, then put the normal keyboard mode back for the next typing action.
                runCatching { hideSoftKeyboardAfterBody() }
            }
            "DELETE_CHARS" -> {
                if (!phoneOperator || Build.VERSION.SDK_INT < 33 || !currentView.sameCursorComposer(o, true)) changed()
                editCursorBody(currentView, count = live.getInt("count"))
            }
            "REPLACE_TEXT" -> {
                if (!phoneOperator || Build.VERSION.SDK_INT < 33 || !currentView.sameCursorComposer(o, true)) changed()
                editCursorBody(currentView, find = live.getString("find"), replace = live.getString("replace"))
            }
            "KEY" -> {
                if (!phoneOperator || Build.VERSION.SDK_INT < 33 || !currentView.sameCursorComposer(o, true)) changed()
                pressCursorKey(currentView, live.getString("key"))
            }
            "MOVE_CURSOR" -> {
                if (!phoneOperator || Build.VERSION.SDK_INT < 33 || !currentView.sameCursorComposer(o, true)) changed()
                moveCursorToPhrase(currentView, live.getString("find"), live.optBoolean("before"))
            }
            "SELECT_TEXT" -> {
                if (!phoneOperator || Build.VERSION.SDK_INT < 33 || !currentView.sameCursorComposer(o, true)) changed()
                selectBodyPhrase(currentView, live.getString("find"))
            }
            "SELECT_RANGE" -> {
                if (!phoneOperator || Build.VERSION.SDK_INT < 33 || !currentView.sameCursorComposer(o, true)) changed()
                selectBodyRange(currentView, live.getString("from"), live.getString("to"))
            }
            "TYPE" -> {
                val requestedId=intendedNodeId(live,currentView) ?: changed()
                var fieldView=currentView
                var id=requestedId
                var n=liveTarget(fieldView,id)
                fun bindBodyField(): Boolean {
                    if (!phoneOperator || currentView.bodyAnchor?.id!=requestedId) return false
                    val fresh=observe()
                    val child=fresh.hydratedBody(currentView,requestedId) ?: return false
                    if (approvalSummary(JSONObject(live.toString()).put("nodeId",child),fresh)!=null) return false
                    n=liveTarget(fresh,child)
                    id=child
                    fieldView=fresh
                    return true
                }
                val expected = live.getString("text")
                val args=Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,expected) }
                if(n.isPassword) changed()
                suspend fun useBody(verifyOnly: Boolean) {
                    if (Build.VERSION.SDK_INT<33 || !phoneOperator || fieldView.bodyAnchor?.id!=id) throw ManualAction(R.string.no_field)
                    useFocusedBody(fieldView,id,expected,verifyOnly) {
                        val latest=observe()
                        val anchor=latest.bodyAnchor
                        if(anchor==null || latest.pkg!=fieldView.pkg || latest.window!=fieldView.window ||
                            anchor.id!=id || latest.nodes[id]!=n || !latest.safeEditorChrome()) changed()
                        val point=visiblePoint(latest.window,anchor.area) ?: changed()
                        if(point.x!=anchor.area.centerX() || point.y!=anchor.area.centerY() || !latest.clearPoint(id,point.x,point.y)) changed()
                        gesture(Path().apply { moveTo(point.x.toFloat(),point.y.toFloat()) },75)
                    }
                }
                if (!n.supportsSetText() && !bindBodyField()) {
                    try { useBody(verifyOnly=false); return@withContext }
                    catch (pending: ManualAction) {
                        if (!pending.bodyFocusFailed()) throw pending
                        if (!bindBodyField()) {
                            if (Build.VERSION.SDK_INT < 33 || !phoneOperator || currentView.cursorBody == null) throw pending
                            enterCursorBody(currentView, expected)
                            return@withContext
                        }
                    }
                    catch (changed: ScreenChanged) { if (!bindBodyField()) throw changed }
                }
                if (!n.performActionNow(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    useBody(verifyOnly=false)
                    return@withContext
                }
                val limit = SystemClock.elapsedRealtime() + 2200
                do {
                    val root = rootNow()
                    if (root!=null && (root.windowId!=o.window || root.packageName?.toString()!=o.pkg)) throw ManualAction(R.string.text_unconfirmed)
                    if (root!=null && n.refreshNow() && !n.isPassword && n.text?.toString()==expected) return@withContext
                    delay(100)
                } while (SystemClock.elapsedRealtime()<limit)
                try { useBody(verifyOnly=true) }
                catch (_: ScreenChanged) { throw ManualAction(R.string.text_unconfirmed) }
                catch (_: ManualAction) { throw ManualAction(R.string.text_unconfirmed) }
            }
            "SCROLL" -> {
                val d = live.getString("dir")
                val native = when (d) {
                    "LEFT" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
                    "RIGHT" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
                    "UP" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
                    else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
                }
                // beta.47: choosing the scroll container and checking the point reads observed nodes;
                // it runs under a hard limit off the main thread.
                fun line(r: Rect): Path {
                    val x = r.exactCenterX(); val y = r.exactCenterY()
                    val dx = when (d) { "LEFT" -> r.width() * .23f; "RIGHT" -> -r.width() * .23f; else -> 0f }
                    val dy = when (d) { "UP" -> r.height() * .23f; "DOWN" -> -r.height() * .23f; else -> 0f }
                    return Path().apply { moveTo(x - dx, y - dy); cubicTo(x - dx * .4f, y - dy * .5f, x + dx * .4f, y + dy * .5f, x + dx, y + dy) }
                }
                fun plan(view: Observation, area: Rect): Pair<Boolean, Path> = AccessibilityIpc.call("scroll_check", VALIDATE_TIMEOUT_MS) {
                    val id = view.primaryScrollId()
                    val container = id?.let { view.nodes.getValue(it) }
                    if (container != null && (!container.refreshNow() || !container.isVisibleToUser || !container.isEnabled ||
                            !container.isScrollable || !view.clearCenter(id))) changed()
                    val r = container?.screenBounds() ?: area
                    if (visiblePoint(view.window, r) == null) changed()
                    if (container != null && native in container.actionList && container.performActionNow(native.id)) true to Path()
                    else false to line(r)
                }
                fun screenReplaced(view: Observation) = view.pkg != currentView.pkg || view.window != currentView.window || view.fingerprint != currentView.fingerprint
                fun unchangedNow(): Boolean {
                    val after = try { observe() } catch (_: ManualAction) { null } catch (_: Locked) { null } ?: return false
                    return !screenReplaced(after)
                }
                val (scrolled, path) = try { plan(currentView, active.screenBounds()) }
                    catch (e: AccessibilityIpc.HardTimeout) { changed("scroll check timeout: " + e.label) }
                if (!scrolled) gesture(path, 380)
                // beta.48: right after a 저장 tap a toast or saving state can swallow the first scroll —
                // the action answers ok but the screen stays exactly the same. Read the screen once
                // more, and if it is still unchanged after a short wait, scroll one more time before
                // handing the turn back. A screen that already moved (or is animating) is left alone.
                if (!unchangedNow()) return@withContext
                delay(420)
                val fresh = try { observe() } catch (_: ManualAction) { null } catch (_: Locked) { null } ?: return@withContext
                if (screenReplaced(fresh)) return@withContext
                val bounds = fresh.body.optJSONArray("screenBounds")
                val area = if (bounds != null && bounds.length() == 4) Rect(bounds.getInt(0), bounds.getInt(1), bounds.getInt(2), bounds.getInt(3)) else Rect()
                val (retried, again) = try { plan(fresh, area) } catch (_: AccessibilityIpc.HardTimeout) { return@withContext }
                if (!retried) gesture(again, 380)
                return@withContext
            }
            "TYPE_KEYS" -> {
                // beta.47: type through the keyboard connection piece by piece so a chip/tag input
                // receives each separator (comma, space, Enter) as its own input event.
                val fieldId = intendedNodeId(live, currentView) ?: changed()
                typeWithKeys(currentView, live, fieldId)
            }
        }
        if (phoneOperator && type in setOf("CLICK","POINTER_TAP","BACK")) {
            // Give outbound links time to start another activity without delaying routine editor taps.
            val offer = try {
                AccessibilityIpc.call("nav_offer", VALIDATE_TIMEOUT_MS) {
                    currentView.panes.any(::isBenefitSurface) || currentView.nodes.values.any { node ->
                        node.text?.toString()?.let(::isBenefitSurface) == true ||
                            node.contentDescription?.toString()?.let(::isBenefitSurface) == true
                    }
                }
            } catch (e: AccessibilityIpc.HardTimeout) { false }
            val wait = when {
                offer && type != "BACK" -> 1650L
                type == "BACK" -> 650L
                else -> 300L
            }
            lastNavigation = Navigation(currentView.pkg, SystemClock.elapsedRealtime() + wait)
        }
    }

    @androidx.annotation.RequiresApi(33)
    private suspend fun enterCursorBody(source: Observation, text: String, picture: JSONObject? = null) {
        val point = picture?.let { checkedPreviewPoint(source,it) }
        typeCursorBody(source, text, selected=point!=null, locate = {
            val latest = observe()
            if (!phoneOperator || !latest.sameCursorComposer(source, true)) throw ScreenChanged()
            val target = if (point!=null) selectedBodyTarget(latest,point) else detailedBodyTarget(latest) ?: latest.cursorBody?.point?.let { BodyFocusTarget(it) }
            if (target != null) requireBodyPointVisible(latest.window, target.point)
            target
        }, recheckPoint = {
            val current = observe()
            if (picture == null || current.cursorBody?.title?.screenBounds() != source.cursorBody?.title?.screenBounds() ||
                checkedPreviewPoint(current,picture,allowKeyboardCrop = true) != point) throw ManualAction(R.string.pointer_changed)
        }, tap = { target ->
            gesture(Path().apply { moveTo(target.point.x.toFloat(), target.point.y.toFloat()) }, 75)
        })
    }

    @androidx.annotation.RequiresApi(33)
    internal suspend fun tapComposerTitle(source: Observation): Boolean {
        unlocked()
        val fresh = observe()
        if (!fresh.sameCursorComposer(source, true)) throw ScreenChanged()
        val title = fresh.cursorBody?.title ?: return false
        val id = fresh.nodes.entries.singleOrNull { it.value == title }?.key ?: return false
        val bounds = title.screenBounds()
        val point = Point(bounds.centerX(), bounds.centerY())
        if (!title.isVisibleToUser || !title.isEnabled || title.isPassword || !title.titleField() ||
            !fresh.clearPoint(id, point.x, point.y) || !bodyPointVisible(fresh.window, point)) return false
        gesture(Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }, 75)
        return true
    }

    internal fun bodyPointVisible(window: Int, point: Point) =
        visiblePoint(window, Rect(point.x - 1, point.y - 1, point.x + 1, point.y + 1)) == point

    // Hiding the soft keyboard through the accessibility soft keyboard show mode never sends BACK
    // and never taps anything, so it cannot confirm or submit a dialog. The previous mode is
    // restored right after the keyboard hides so the next typing action can open it again.
    internal suspend fun hideSoftKeyboardAfterBody() {
        val controller = softKeyboardController ?: return
        if (currentWindows().none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return
        val previous = controller.showMode
        if (previous == AccessibilityService.SHOW_MODE_HIDDEN) {
            // A previous attempt stopped before restoring: put the normal mode back so typing can open the keyboard.
            runCatching { AccessibilityIpc.orNull("ime_show_mode", 1_500L) { controller.setShowMode(AccessibilityService.SHOW_MODE_AUTO) } }
            return
        }
        val hidden = runCatching { AccessibilityIpc.orNull("ime_show_mode", 1_500L) { controller.setShowMode(AccessibilityService.SHOW_MODE_HIDDEN) } == true }.getOrDefault(false)
        if (!hidden) return
        try {
            withTimeoutOrNull(1_200) {
                while (currentWindows().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) delay(70)
            }
        } finally {
            val restore = if (previous == AccessibilityService.SHOW_MODE_IGNORE_HARD_KEYBOARD) previous else AccessibilityService.SHOW_MODE_AUTO
            runCatching { AccessibilityIpc.orNull("ime_show_mode", 1_500L) { controller.setShowMode(restore) } }
        }
    }

    private fun visiblePoint(windowId: Int, bounds: Rect): Point? {
        val windows = currentWindows()
        val target = windows.firstOrNull { it.id == windowId } ?: return null
        val visible = Region(bounds)
        visible.op(target.screenRegion(), Region.Op.INTERSECT)
        val center = Point(bounds.centerX(), bounds.centerY())
        for (other in windows.filter { it.layer > target.layer }) {
            val cover = other.screenRegion()
            if (other.type != AccessibilityWindowInfo.TYPE_SYSTEM && cover.contains(center.x, center.y)) return null
            visible.op(cover, Region.Op.DIFFERENCE)
        }
        if (visible.contains(center.x, center.y)) return center
        val pieces = RegionIterator(visible)
        val piece = Rect()
        var largest = 0L
        var point: Point? = null
        while (pieces.next(piece)) {
            val area = piece.width().toLong() * piece.height()
            if (area > largest) { largest = area; point = Point(piece.centerX(), piece.centerY()) }
        }
        return point
    }

    // Every gesture waits for Android's result callback, but never without a limit: when the callback
    // is lost (screen capture or window change in progress) the engine used to stay on "확인 중"
    // forever. A missing callback now fails with gesture_timed_out so the current screen is read again.
    internal suspend fun gesture(path: Path, duration: Long, beforeTap: () -> Unit = {}) {
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        val completed = withTimeoutOrNull(GESTURE_RESULT_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { c ->
                if (!c.isActive) return@suspendCancellableCoroutine
                beforeTap()
                val dispatched = try {
                    AccessibilityIpc.call("dispatch_gesture", GESTURE_DISPATCH_TIMEOUT_MS) {
                        dispatchGesture(gesture, object : GestureResultCallback() {
                            override fun onCompleted(g: GestureDescription?) { if (c.isActive) c.resume(true) }
                            override fun onCancelled(g: GestureDescription?) { if (c.isActive) c.resume(false) }
                        }, null)
                    }
                } catch (_: AccessibilityIpc.HardTimeout) { throw ManualAction(R.string.gesture_timed_out) }
                if (!dispatched && c.isActive) c.resume(false)
            }
        } ?: throw ManualAction(R.string.gesture_timed_out)
        if (!completed) throw ManualAction(R.string.gesture_interrupted)
    }

    @androidx.annotation.RequiresApi(30)
    internal suspend fun captureAppWindow(windowId: Int, wholeDisplay: Boolean = false): Bitmap? =
        withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) { captureAppWindowNow(windowId, wholeDisplay) }

    @androidx.annotation.RequiresApi(30)
    private suspend fun captureAppWindowNow(windowId: Int, wholeDisplay: Boolean = false): Bitmap? =
        suspendCancellableCoroutine<Bitmap?> { c ->
            val callback = object : TakeScreenshotCallback {
                override fun onSuccess(s: ScreenshotResult) {
                    val copy = s.hardwareBuffer.use { buffer -> Bitmap.wrapHardwareBuffer(buffer, s.colorSpace)?.let { hw ->
                        try { hw.copy(Bitmap.Config.ARGB_8888, false) } finally { hw.recycle() }
                    } }
                    if (c.isActive) c.resume(copy) else copy?.recycle()
                }
                override fun onFailure(errorCode: Int) {
                    if (!c.isActive) return
                    if (Build.VERSION.SDK_INT >= 34 && errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
                        c.resumeWithException(ManualAction(R.string.secure_window))
                    else c.resume(null)
                }
            }
            if (Build.VERSION.SDK_INT >= 34 && !wholeDisplay) takeScreenshotOfWindow(windowId, mainExecutor, callback)
            else takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, callback)
        }

    override suspend fun vision(o: Observation): String? {
        if (Build.VERSION.SDK_INT < 30 || o.pkg.isEmpty() || o.body.optBoolean("truncated")) return null
        val w = currentWindows().firstOrNull { it.id == o.window } ?: return null
        val crop = Rect().also(w::getBoundsInScreen)
        suspend fun unobstructed() = withContext(Dispatchers.Main.immediate) {
            val visible = currentWindows()
            val target = visible.firstOrNull { it.id == w.id } ?: return@withContext false
            if (Rect().also(target::getBoundsInScreen) != crop) return@withContext false
            visible.none { other ->
                other.layer > target.layer && (Build.VERSION.SDK_INT < 34 || other.type != AccessibilityWindowInfo.TYPE_SYSTEM) &&
                    Rect.intersects(crop, Rect().also(other::getBoundsInScreen))
            }
        }
        if (!unobstructed()) return null
        val raw = captureAppWindow(w.id) ?: return null
        try {
            if (observe().fingerprint != o.fingerprint) return null
            if (!unobstructed()) return null
            val image = if (Build.VERSION.SDK_INT >= 34) raw else {
                if (!crop.intersect(0, 0, raw.width, raw.height)) return null
                Bitmap.createBitmap(raw, crop.left, crop.top, crop.width(), crop.height())
            }
            val scale = minOf(1f, 640f / maxOf(image.width, image.height))
            val small = Bitmap.createScaledBitmap(image, maxOf(1,(image.width * scale).toInt()), maxOf(1,(image.height * scale).toInt()), true)
            return try { ByteArrayOutputStream().use { out ->
                small.compress(Bitmap.CompressFormat.JPEG, 68, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } } finally { if (small !== image) small.recycle(); if (image !== raw) image.recycle() }
        } finally { raw.recycle() }
    }
}
