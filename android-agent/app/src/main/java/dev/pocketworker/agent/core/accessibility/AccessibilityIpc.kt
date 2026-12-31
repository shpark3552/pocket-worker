package dev.pocketworker.agent.core.accessibility

import android.accessibilityservice.InputMethod
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.SurroundingText
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Every call into the accessibility framework (rootInActiveWindow, windows, getChild, refresh,
 * performAction, findFocus, performGlobalAction, screenshot and the keyboard connection) is a
 * synchronous IPC into the app that is being read. A busy WebView page (for example NAVER Npay's
 * 전체메뉴) can hold such a call for minutes. Before beta.45 the engine made these calls on the main
 * thread, so the coroutine watchdog (`withTimeoutOrNull`) could never stop them and the session
 * looked frozen.
 *
 * These helpers run each call on a dedicated background pool and wait no longer than a hard limit.
 * A call that does not answer in time is abandoned on its own worker thread and the caller gets a
 * timeout instead of waiting, so the main thread and the loop always come back.
 */
internal object AccessibilityIpc {
    class HardTimeout(val label: String, val timeoutMs: Long) : Exception("ipc_timeout:$label")

    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "pocket-worker-a11y-ipc").apply { isDaemon = true }
    }

    /** Called whenever a hard limit is reached, for the remote diagnostic log. */
    @Volatile internal var onTimeout: ((String, Long) -> Unit)? = null

    fun <T> call(label: String, timeoutMs: Long, block: () -> T): T {
        val task = FutureTask(Callable { block() })
        pool.execute(task)
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            task.cancel(true)
            runCatching { onTimeout?.invoke(label, timeoutMs) }
            throw HardTimeout(label, timeoutMs)
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        }
    }

    fun <T> orNull(label: String, timeoutMs: Long, block: () -> T): T? =
        try { call(label, timeoutMs, block) } catch (_: HardTimeout) { null }
}

// Hard limits in milliseconds. Every one of them is far below the 25 s whole-action watchdog.
internal const val ROOT_TIMEOUT_MS = 1_500L
internal const val WINDOWS_TIMEOUT_MS = 1_500L
internal const val REFRESH_TIMEOUT_MS = 1_200L
internal const val FOCUS_TIMEOUT_MS = 1_200L
internal const val NODE_ACTION_TIMEOUT_MS = 6_000L
internal const val GLOBAL_ACTION_TIMEOUT_MS = 2_500L
internal const val IME_TIMEOUT_MS = 2_000L
internal const val GESTURE_DISPATCH_TIMEOUT_MS = 1_500L
internal const val POINTER_LAYOUT_TIMEOUT_MS = 2_500L
internal const val RANGE_SELECTION_TIMEOUT_MS = 4_000L
// beta.47: checks that read or validate the observed nodes (revalidateAction, approvalSummary,
// button guard, dialog context, click-block) run as one guarded call with this hard limit, so a
// synchronous accessibility getter that never answers can only cost one retry, never the session.
internal const val VALIDATE_TIMEOUT_MS = 2_500L
internal const val TURN_TIMEOUT_MS = 4_000L
internal const val EDITOR_DETAILS_TIMEOUT_MS = 4_500L
// observe(): a whole read is abandoned after this hard limit; inside it, the walk stops itself earlier
// (a WebView subtree gets its own, shorter budget).
internal const val OBSERVE_HARD_TIMEOUT_MS = 4_000L
internal const val OBSERVE_WALK_BUDGET_MS = 3_000L
internal const val OBSERVE_WEB_BUDGET_MS = 1_800L

internal fun AgentAccessibilityService.applyServiceInfo(next: android.accessibilityservice.AccessibilityServiceInfo, timeoutMs: Long = 1_500L): Boolean =
    AccessibilityIpc.orNull("set_service_info", timeoutMs) { serviceInfo = next; true } ?: false

internal fun AccessibilityNodeInfo.refreshNow(timeoutMs: Long = REFRESH_TIMEOUT_MS): Boolean =
    AccessibilityIpc.orNull("node_refresh", timeoutMs) { refresh() } ?: false

internal fun AccessibilityNodeInfo.performActionNow(action: Int, args: Bundle? = null, timeoutMs: Long = NODE_ACTION_TIMEOUT_MS): Boolean =
    AccessibilityIpc.orNull("perform_action", timeoutMs) {
        if (args == null) performAction(action) else performAction(action, args)
    } ?: false

internal fun AccessibilityNodeInfo.focusInputNow(timeoutMs: Long = FOCUS_TIMEOUT_MS): AccessibilityNodeInfo? =
    AccessibilityIpc.orNull("find_focus", timeoutMs) { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }

internal fun AccessibilityNodeInfo.findByViewIdNow(id: String, timeoutMs: Long = FOCUS_TIMEOUT_MS): List<AccessibilityNodeInfo> =
    AccessibilityIpc.orNull("find_by_view_id", timeoutMs) { findAccessibilityNodeInfosByViewId(id) } ?: emptyList()

internal fun InputMethod.AccessibilityInputConnection.surroundingIpc(before: Int, after: Int, flags: Int = 0, timeoutMs: Long = IME_TIMEOUT_MS): SurroundingText? =
    AccessibilityIpc.orNull("ime_surrounding", timeoutMs) { getSurroundingText(before, after, flags) }

internal fun InputMethod.AccessibilityInputConnection.setSelectionIpc(start: Int, end: Int, timeoutMs: Long = IME_TIMEOUT_MS): Boolean =
    AccessibilityIpc.orNull("ime_set_selection", timeoutMs) { setSelection(start, end); true } ?: false

internal fun InputMethod.AccessibilityInputConnection.sendKeyEventIpc(event: KeyEvent, timeoutMs: Long = IME_TIMEOUT_MS): Boolean =
    AccessibilityIpc.orNull("ime_send_key", timeoutMs) { sendKeyEvent(event); true } ?: false

internal fun InputMethod.AccessibilityInputConnection.sendKeyIpc(code: Int, timeoutMs: Long = IME_TIMEOUT_MS): Boolean =
    sendKeyEventIpc(KeyEvent(KeyEvent.ACTION_DOWN, code), timeoutMs) && sendKeyEventIpc(KeyEvent(KeyEvent.ACTION_UP, code), timeoutMs)

internal fun InputMethod.AccessibilityInputConnection.commitTextIpc(text: CharSequence, newCursorPosition: Int = 1, timeoutMs: Long = IME_TIMEOUT_MS): Boolean =
    AccessibilityIpc.orNull("ime_commit", timeoutMs) { commitText(text, newCursorPosition, null); true } ?: false

internal fun InputMethod.AccessibilityInputConnection.deleteSurroundingIpc(before: Int, after: Int, timeoutMs: Long = IME_TIMEOUT_MS): Boolean =
    AccessibilityIpc.orNull("ime_delete", timeoutMs) { deleteSurroundingText(before, after); true } ?: false

internal fun InputMethod.AccessibilityInputConnection.performEditorActionIpc(action: Int, timeoutMs: Long = IME_TIMEOUT_MS): Boolean =
    AccessibilityIpc.orNull("ime_editor_action", timeoutMs) { performEditorAction(action); true } ?: false

/**
 * Time budget of one tree walk. A screen with a WebView gets the short budget from the moment the
 * first WebView node is reached, so a slow page can only cost a partial snapshot.
 */
internal class ObserveBudget(
    private val generalMs: Long = OBSERVE_WALK_BUDGET_MS,
    private val webMs: Long = OBSERVE_WEB_BUDGET_MS,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val start = clock()
    private var webStart: Long? = null
    var webSeen: Boolean = false; private set

    fun enterWeb() {
        webSeen = true
        if (webStart == null) webStart = clock()
    }

    fun expired(): Boolean {
        val now = clock()
        if (now - start >= generalMs) return true
        val web = webStart ?: return false
        return now - web >= webMs
    }

    fun elapsed(): Long = clock() - start
}
