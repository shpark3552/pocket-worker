package dev.pocketworker.agent.core.agent

import dev.pocketworker.agent.R
import dev.pocketworker.agent.tr
import dev.pocketworker.agent.AppLanguage
import dev.pocketworker.agent.core.SecureStore
import dev.pocketworker.agent.core.accessibility.*
import dev.pocketworker.agent.core.diag.DiagLog
import dev.pocketworker.agent.core.llm.*
import dev.pocketworker.agent.core.network.HttpFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

private class Stopped : Exception()
class AgentEngine(private val store: SecureStore, private val command: JSONObject, private val send: (String) -> Boolean,
                  private val log: (String) -> Unit,
                  private val device: () -> AgentDevice? = { AgentAccessibilityService.current },
                  private val provider: LLMProvider? = null,
                  private val progress: (JSONObject) -> Unit = {}) {
    companion object {
        // Whole-action watchdog. Every built-in wait is shorter (gesture 4s, screenshot 5s, text check
        // 2.2s), so only a genuinely stuck action reaches this limit and the session recovers instead
        // of staying on "확인 중" until the session expires.
        internal const val ACTION_TIMEOUT_MS = 25_000L
        // A direct session turn belongs to a remote operator who reads the picture before acting, so
        // it stays valid for 10 minutes (still capped by the session deadline) instead of 3 minutes.
        internal const val DIRECT_TURN_WAIT_MS = 10 * 60_000L
    }
    val id = command.getString("commandId")
    private val sequence = java.util.concurrent.atomic.AtomicInteger(command.optInt("seq"))
    private var step = command.optInt("step")
    private val language = command.optString("language", AppLanguage.active()).let { if(it=="ko") "ko" else "en" }
    private fun t(id: Int, vararg args: Any) = AppLanguage.inLanguage(language,id,*args)
    private val inbox = Channel<JSONObject>(32)
    private val held = mutableListOf<JSONObject>()
    @Volatile private var cancelled = false
    @Volatile private var takingAction = false
    // Set when the socket dropped while this engine was stuck in a blocking action and the service
    // stopped waiting for it. A late exit must not release the apps of the resumed session.
    @Volatile var abandoned = false
    private val directApp = command.optString("directApp").takeIf { it.isNotBlank() }
    private val phoneControl = command.optString("controlScope") == "phone"
    private val phoneOperator = phoneControl && command.optBoolean("operator")
    private val isDirect = phoneControl || directApp != null
    private val stepLimit = command.optInt("stepLimit").let { if (isDirect && it in setOf(20, 50, 200, 2000)) it else 20 }
    private val directSession = isDirect && command.optBoolean("directSession")
    val persistentDirect = directSession && phoneOperator && command.optBoolean("persistentDirect")
    // A personal direct session with no time limit ends on 완료 (DONE) as well as 직접 제어 중지.
    private val finishOnDone = persistentDirect && command.optBoolean("finishOnDone")
    private val end: Long? = if (persistentDirect && command.has("deadline") && command.isNull("deadline")) null
        else Instant.parse(command.getString("deadline")).toEpochMilli()
    // How long the phone should stay awake for this job: a direct session runs for an hour, not 15 minutes.
    val wakeLockMillis: Long get() = if (persistentDirect) 0L else
        (end ?: 0L).let { it - System.currentTimeMillis() }.coerceIn(60_000L, 65 * 60_000L)
    private val automaticApps = !isDirect && command.optString("appSelection") == "automatic"
    private val usesPhoneApps = phoneControl || automaticApps
    private val answers = ArrayDeque<String>()
    private var directRetryHint: String? = null
    private var pictureTap = false
    private var tapSubmitted = false
    private var lastBodyTurn: String? = null
    private var inspectBodyTurn: String? = null

    fun receive(message: JSONObject) {
        if (message.optString("type") == "CANCEL" || message.optString("decision") == "DENY") cancelled = true
        inbox.trySend(message)
    }
    fun stopFromWorker() {
        cancelled = true
        store.put("relay.localStop",id)
        val state = if (takingAction) "OUTCOME_UNKNOWN" else "CANCELLED"
        val frame = packet("REPORT").put("seq",sequence.incrementAndGet()).put("step",step).put("state",state)
            .put("summary",t(R.string.stopped)).put("display_status",t(R.string.stopped))
        send(frame.toString())
        inbox.trySend(JSONObject().put("type","CANCEL"))
    }

    private fun guard() {
        if (cancelled) throw Stopped()
        check(end == null || System.currentTimeMillis() < end) { t(R.string.job_timeout) }
    }

    private suspend fun waitFor(type: String, max: Long?, screenCheck: (suspend () -> Unit)? = null, onPreview: (suspend (JSONObject) -> Unit)? = null, match: (JSONObject) -> Boolean): JSONObject {
        suspend fun receive(): JSONObject {
            guard()
            if (onPreview != null) {
                val queued = held.filter { it.optString("type")=="PREVIEW_REQUEST" }
                held.removeAll(queued.toSet())
                for (request in queued) onPreview(request)
            }
            val index = held.indexOfFirst { it.optString("type") == type && match(it) }
            if (index >= 0) return held.removeAt(index)
            var result: JSONObject? = null
            while (result == null) {
                guard()
                screenCheck?.invoke()
                val v = if (screenCheck == null) inbox.receive() else kotlinx.coroutines.withTimeoutOrNull(1000) { inbox.receive() } ?: continue
                guard()
                require(v.optString("type") != "ERROR") { v.optString("code",t(R.string.relay_error)) }
                if (v.optString("type") == type && match(v)) result = v
                else if (v.optString("type")=="PREVIEW_REQUEST" && onPreview!=null) onPreview(v)
                else if (v.optString("type") in listOf("APPROVAL_DECISION","INPUT_ANSWER","DIRECT_ACTION","PREVIEW_REQUEST") && held.size < 4) held.add(v)
            }
            return result
        }
        val timeout = listOfNotNull(max, end?.let { (it - System.currentTimeMillis()).coerceAtLeast(1) }).minOrNull()
        return if (timeout == null) receive() else withTimeout(timeout) { receive() }
    }

    private fun packet(type: String) = JSONObject().put("type",type).put("commandId",id)
    private suspend fun report(state: String, summary: String, pending: JSONObject? = null, result: String? = null, ack: Boolean = true, directTurn: JSONObject? = null) {
        val seq = sequence.incrementAndGet()
        val frame = packet("REPORT").put("seq",seq).put("state",state).put("step",step).put("summary",summary.take(1000)).put("display_status",summary.take(180))
        pending?.let { frame.put("pending",it) }; result?.let { frame.put("result",it) }
        directTurn?.let { frame.put("directTurn",it) }
        progress(frame)
        check(send(frame.toString())) { t(R.string.relay_lost) }
        log("[$step] $state · " + summary.take(120))
        if (ack) waitFor("ACK",12_000) { it.optInt("seq") == seq }
    }

    private suspend fun nextDirect(service: AgentDevice, view: Observation, apps: Map<String, String>): JSONObject {
        // beta.49: a picker package adopted at run time (an OEM photo picker in front) is in the
        // service's scope now, though the session started with the map read before it.
        val liveApps = service.scopeApps().ifEmpty { apps }
        // beta.47: building the turn reads the observed nodes (anchors, editor controls, pointer
        // availability). It runs as one guarded call so a stuck node getter ends the turn with a
        // fresh observation instead of freezing the session.
        val canPoint = directSession && phoneOperator && command.optBoolean("supportsPointer") &&
            (try { AccessibilityIpc.call("pointer_ready", TURN_TIMEOUT_MS) { service.pointerAvailable(view) } }
             catch (e: AccessibilityIpc.HardTimeout) { false })
        val turn = try {
            AccessibilityIpc.call("turn", TURN_TIMEOUT_MS) { DirectTurn(view, if (phoneControl) null else apps.keys.single(), liveApps.takeIf { phoneControl }, pointAtBody = canPoint) }
        } catch (e: AccessibilityIpc.HardTimeout) { throw ScreenChanged("turn timeout: " + e.label) }
        val until = if (persistentDirect) null else android.os.SystemClock.elapsedRealtime() +
            (if (directSession) DIRECT_TURN_WAIT_MS else 180_000L)
        val status = directRetryHint ?: t(R.string.direct_ready,directApp ?: liveApps[view.pkg] ?: t(R.string.direct_phone))
        val screen = try { AccessibilityIpc.call("turn_packet", TURN_TIMEOUT_MS) { turn.packet() } }
            catch (e: AccessibilityIpc.HardTimeout) { throw ScreenChanged("turn_packet timeout: " + e.label) }
        val pointer = canPoint && screen.optBoolean("inApp")
        if (pointer) screen.put("pointer",true)
        if (directSession && phoneOperator && command.optBoolean("supportsEditorTools") && screen.optBoolean("inApp")) {
            if (pointer && !screen.optBoolean("bodyInput")) screen.put("pointText",true)
            if (screen.optBoolean("bodyInput") || screen.optBoolean("editText")) screen.put("editText",true)
            val enterOk = try { AccessibilityIpc.call("can_enter", TURN_TIMEOUT_MS) { service.canEnter(view) } }
                catch (e: AccessibilityIpc.HardTimeout) { false }
            if (enterOk) screen.put("enterKey",true)
        }
        if (directRetryHint != null && command.optBoolean("supportsBodyRetry") && screen.optBoolean("bodyInput")) {
            lastBodyTurn?.let { screen.put("retryBodyTurnId", it) }
        }
        inspectBodyTurn?.let {
            if (!pointer) throw ManualAction(R.string.body_unverified)
            screen.put("inspectBodyTurnId",it)
            inspectBodyTurn = null
        }
        directRetryHint = null
        var blockedPreview: String? = null
        report("RUNNING",status,directTurn=screen)
        val choice = waitFor("DIRECT_ACTION", until?.let { (it-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1) },
            screenCheck=if (persistentDirect) null else service::ensureDisplayReady, onPreview={ request ->
            if (pointer && request.optString("turnId")==view.id && request.optString("commandId")==id) {
                val token = UUID.fromString(request.getString("requestId")).toString()
                val jpeg = try {
                    service.ensureDisplayReady()
                    if (blockedPreview == null) service.preview(view,token) else null
                } catch (e:CancellationException) { throw e }
                catch (e: ManualAction) {
                    if (e.resource == R.string.secure_window || e.resource == R.string.sensitive_screen)
                        blockedPreview = "SECURE_WINDOW"
                    null
                } catch (_:Exception) { null }
                var appChanged = false
                if (jpeg == null && blockedPreview == null) {
                    val warned = view.hasCaptureWarning() || try {
                        val current = service.observe()
                        appChanged = current.pkg.isNotEmpty() && current.pkg != view.pkg
                        current.hasCaptureWarning()
                    } catch (e: ManualAction) {
                        e.resource == R.string.secure_window || e.resource == R.string.sensitive_screen
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                    if (warned) blockedPreview = "SECURITY_WARNING"
                }
                guard()
                send(packet("POINTER_FRAME").put("requestId",token).put("turnId",view.id).apply {
                    when {
                        jpeg != null -> put("jpeg",jpeg)
                        blockedPreview != null -> put("blocked",blockedPreview)
                        appChanged -> put("appChanged",true)
                    }
                }.toString())
                if (appChanged && blockedPreview == null) throw ScreenChanged("Foreground app changed during preview")
            }
        }) { it.optString("turnId")==view.id }
        guard()
        service.ensureDisplayReady()
        check(until == null || android.os.SystemClock.elapsedRealtime() < until) { t(R.string.wait_expired) }
        val raw = choice.getJSONObject("action")
        if (blockedPreview != null && raw.optString("type") !in setOf("REFRESH","DONE")) throw ScreenChanged()
        pictureTap = raw.optString("type") == "POINTER_TAP"
        lastBodyTurn = view.id.takeIf { raw.optString("type") in setOf("TYPE_BODY","TYPE_AT_POINT","DELETE_CHARS","REPLACE_TEXT","KEY","MOVE_CURSOR","SELECT_TEXT","SELECT_RANGE") }
        if (raw.optString("type")=="ENTER") {
            require(screen.optBoolean("enterKey"))
            return JSONObject().put("type","ENTER").put("display_status",t(R.string.direct_enter))
        }
        if (raw.optString("type")=="TYPE_AT_POINT") require(screen.optBoolean("pointText") && raw.has("previewId"))
        if (!raw.has("previewId")) {
            val action = turn.action(raw) { t(it) }
            if (raw.optString("type") == "OPEN_APP" && action.optString("type") == "WAIT")
                directRetryHint = action.getString("display_status")
            return action
        }
        require(pointer)
        val resolved = service.resolvePointer(view,raw)
        if (resolved.getString("type")=="POINTER_TAP") return resolved.put("display_status",t(R.string.direct_click))
        if (resolved.getString("type")=="TYPE_AT_POINT") return resolved.put("display_status",t(R.string.direct_body))
        if (!screen.optBoolean("bodyInput")) throw ManualAction(R.string.pointer_hint)
        return resolved.put("display_status", t(R.string.direct_body))
    }

    private suspend fun countCall() {
        guard()
        val call = UUID.randomUUID().toString()
        check(send(packet("MODEL_CALL").put("callId",call).toString()))
        waitFor("MODEL_CALL_ACK",12_000) { it.optString("callId") == call }
    }

    private suspend fun ask(text: String, operatorMayAnswer: Boolean = false): String {
        val q = UUID.randomUUID().toString()
        val pending = JSONObject().put("questionId",q).put("prompt",text.take(500))
        if (phoneOperator && operatorMayAnswer) pending.put("operatorMayAnswer",true)
        report("PENDING_INPUT",text,pending)
        val reply = waitFor("INPUT_ANSWER",300_000) { it.optString("questionId") == q }
        answers.addLast(reply.getString("answer").take(500))
        if (answers.size > 5) answers.removeFirst()
        return answers.last()
    }

    private fun validate(a: JSONObject, screen: JSONObject): String {
        val type = a.getString("type")
        val keys = a.keys().asSequence().toSet() - "display_status"
        fun text(key: String, max: Int) = a.opt(key) is String && a.getString(key).isNotBlank() && a.getString(key).length <= max
        fun integer(k: String, range: IntRange) = (a.opt(k) is Int || a.opt(k) is Long) && a.getLong(k) in range.first.toLong()..range.last.toLong()
        val point = directSession && phoneOperator && text("previewId",36) && integer("x",0..9999) && integer("y",0..9999)
        val valid = when (type) {
            "LAUNCH_APP" -> keys == setOf("type","package") && screen.optJSONObject("allowedApps")?.has(a.optString("package")) == true
            "CLICK" -> (keys == setOf("type","nodeId") && text("nodeId",160)) || (keys == setOf("type","x","y") && integer("x",0..32000) && integer("y",0..32000))
            "ENTER" -> directSession && phoneOperator && keys==setOf("type")
            "TYPE_AT_POINT" -> point && text("text",4000) && keys==setOf("type","text","x","y","previewId")
            "TYPE_BODY" -> isDirect && phoneOperator && text("text",4000) && (keys==setOf("type","text") || point && keys==setOf("type","text","x","y","previewId"))
            "DELETE_CHARS" -> isDirect && phoneOperator && keys == setOf("type", "count") && integer("count", 1..200)
            "REPLACE_TEXT" -> isDirect && phoneOperator && keys == setOf("type", "find", "replace") && text("find", 200) &&
                a.opt("replace") is String && a.getString("replace").length <= 2000
            "KEY" -> isDirect && phoneOperator && keys == setOf("type", "key") && a.optString("key") in CURSOR_KEYS
            "MOVE_CURSOR" -> isDirect && phoneOperator && text("find", 200) &&
                (keys == setOf("type", "find") || keys == setOf("type", "find", "before") && a.opt("before") == true)
            "SELECT_TEXT" -> isDirect && phoneOperator && keys == setOf("type", "find") && text("find", 2000)
            "SELECT_RANGE" -> isDirect && phoneOperator && keys == setOf("type", "from", "to") && text("from", 200) && text("to", 200)
            "POINTER_TAP" -> point && keys==setOf("type","x","y","previewId")
            "TYPE" -> keys == setOf("type","text","nodeId") && text("text",8000) && text("nodeId",160)
            // beta.47: a field typed through the keyboard connection (commitText per piece and a key/character
            // event for each separator) so tag chip inputs turn each tag into a chip.
            "TYPE_KEYS" -> isDirect && phoneOperator && keys == setOf("type","text","nodeId") && text("text",4000) && text("nodeId",160)
            "SCROLL" -> keys == setOf("type","dir") && a.optString("dir") in listOf("UP","DOWN","LEFT","RIGHT")
            "HOME" -> usesPhoneApps && keys == setOf("type")
            "BACK" -> keys == setOf("type")
            "WAIT" -> keys == setOf("type","ms") && integer("ms",100..5000)
            "ASK_USER" -> keys == setOf("type","question") && text("question",500)
            "DONE" -> keys == setOf("type","result") && text("result",4000)
            else -> false
        }
        require(valid && text("display_status",180)) { t(R.string.invalid_action) }
        return type
    }

    private fun ledger(phase: String) = store.put("relay.ledger",JSONObject().put("id",id).put("phase",phase).toString())

    private suspend fun openNamedApp(service: AgentDevice, pkg: String, label: String) {
        service.ensureDisplayReady()
        report("RUNNING", t(R.string.opening_named_app,label), ack = false)
        guard()
        ledger("acting")
        takingAction = true
        val confirmed = try { service.openAndConfirm(pkg, ::guard) }
        catch (e: Locked) { takingAction = false; ledger("observing"); throw e }
        catch (e: ManualAction) { takingAction = false; ledger("observing"); throw e }
        val message = t(if (confirmed) R.string.named_app_open else R.string.app_open_unconfirmed,label)
        ledger("acted")
        report(if (confirmed) "DONE" else "OUTCOME_UNKNOWN", message, result = message.takeIf { confirmed })
        if (confirmed) ledger("done")
        takingAction = false
    }

    private suspend fun tryDirectLaunch(service: AgentDevice, pkg: String): Boolean {
        return try {
            service.openAndConfirm(pkg, ::guard)
        } catch (_: android.content.ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (e: ManualAction) {
            if (e.resource != R.string.install_app) throw e
            false
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            false
        }
    }

    private suspend fun handleManualAction(e: ManualAction): Boolean {
        DiagLog.record("manual_action", "exc" to e.javaClass.simpleName, "msg" to (e.message ?: "").take(80),
            "step" to step, "live" to takingAction, "tap" to tapSubmitted)
        if (directSession && e.resource == R.string.node_action_unanswered) {
            // The button action was handed to the app but never answered in time (for example a
            // WebView still loading). Nothing is retried automatically: the current screen is read
            // again so the operator can see whether it took effect and choose the next step.
            takingAction = false
            lastBodyTurn = null
            ledger("observing")
            directRetryHint = t(R.string.direct_action_unanswered)
            return true
        }
        if (directSession && tapSubmitted) {
            report("OUTCOME_UNKNOWN",t(R.string.tap_unconfirmed))
            ledger("done")
            return false
        }
        if (directSession && e.resource == R.string.action_timed_out) {
            // No tap or gesture went out (that case ends as OUTCOME_UNKNOWN above), so nothing on the
            // phone changed. Drop the stuck action and offer the current screen again with a hint.
            takingAction = false
            ledger("observing")
            directRetryHint = t(R.string.direct_action_timeout)
            return true
        }
        if (directSession && e.resource == R.string.gesture_timed_out) {
            // Android never answered dispatchGesture. No text or tap result is assumed: read the
            // current screen again and give the next turn back instead of staying on 확인 중.
            takingAction = false
            ledger("observing")
            directRetryHint = t(R.string.direct_gesture_timeout)
            return true
        }
        if (directSession && e.resource == R.string.edit_not_found) {
            // SELECT_TEXT / MOVE_CURSOR (and REPLACE_TEXT) could not find the phrase in the paragraph
            // at the cursor. Nothing was changed, so keep the direct session alive and offer the
            // same screen again with a hint: the operator can tap the right paragraph and retry.
            takingAction = false
            lastBodyTurn = null
            ledger("observing")
            directRetryHint = t(R.string.direct_edit_not_found)
            return true
        }
        if (directSession && e is EditRangeFailed) {
            // The range/phrase selection could not be applied: phrase missing or reversed, the editor
            // rejected it, or it timed out. No text was changed, so the session stays alive and the
            // next turn carries the exact reason code (edit_range_failed:<reason>).
            takingAction = false
            lastBodyTurn = null
            ledger("observing")
            directRetryHint = t(R.string.direct_edit_range_failed) + " (edit_range_failed:" + e.reason.take(40) + ")"
            return true
        }
        val stalePicture = pictureTap && e.resource in setOf(R.string.pointer_frame_expired,
            R.string.pointer_frame_unavailable, R.string.pointer_changed)
        if (directSession && (e is PointerBlocked || stalePicture)) {
            val message = if (e is PointerBlocked) t(e.resource) + " · " + e.detail
                else t(R.string.pointer_skipped, t(e.resource))
            takingAction = false
            if (e is PointerBlocked && e.stopSession) {
                report("CANCELLED", message)
                ledger("done")
                return false
            }
            ledger("observing")
            directRetryHint = message
            return true
        }
        if (e is BodyCovered) {
            log("[$step] ${e.diagnostic}")
            android.util.Log.i("PocketWorkerBody", e.diagnostic)
        }
        if (e.resource == R.string.body_unverified && lastBodyTurn != null && (persistentDirect || step < stepLimit) &&
            directSession && phoneOperator && command.optBoolean("supportsBodyInspection") && command.optBoolean("supportsPointer")) {
            inspectBodyTurn = lastBodyTurn
            lastBodyTurn = null
            takingAction = false
            ledger("acted")
            directRetryHint = t(R.string.inspect_sent_body)
            return true
        }
        if (e.resource == R.string.body_unverified || e.resource == R.string.text_unconfirmed) {
            report("OUTCOME_UNKNOWN",t(e.resource))
            ledger("done")
            return false
        }
        if (isDirect && e.bodyFocusFailed()) {
            takingAction = false
            ledger("observing")
            directRetryHint = if (e is BodyCovered) t(e.resource) + " · " + e.statusDetail else t(e.resource)
        } else if (isDirect && e.resource in setOf(R.string.missing_item,R.string.unknown_target,
                R.string.unlabelled,R.string.no_target,R.string.no_field,R.string.wrong_screen)) {
            takingAction=false
            ledger("observing")
            report("RUNNING",t(R.string.direct_changed))
        } else if (directSession) {
            report("CANCELLED",t(R.string.direct_local_reason,t(e.resource)))
            ledger("done")
            return false
        } else ask(t(e.resource), operatorMayAnswer = e.resource in setOf(R.string.gesture_interrupted, R.string.gesture_timed_out))
        return true
    }

    suspend fun run() {
        val last = JSONObject(store.get("relay.ledger","{}"))
        val kind = command.optString("type")
        val resuming = kind == "RESUME_DIRECT" && directSession
        if (resuming && (store.get("relay.localStop") == id || last.optString("id") == id && last.optString("phase") == "done")) {
            report("CANCELLED",t(R.string.direct_resume_stopped),ack=false)
            return
        }
        if (!resuming && (kind != "COMMAND" || last.optString("id") == id)) {
            val state = if (command.optString("type") == "CANCEL") "CANCELLED" else if (last.optString("phase") in listOf("acting","acted")) "OUTCOME_UNKNOWN" else "FAILED"
            report(state,t(R.string.recover_unknown),ack=false)
            return
        }
        if (resuming) {
            val checkPrevious = command.optBoolean("checkLastAction") ||
                last.optString("id") == id && last.optString("phase") in setOf("acting","acted")
            directRetryHint = t(if (checkPrevious) R.string.direct_resume_check else R.string.direct_resumed)
            if (!checkPrevious) lastBodyTurn = command.optString("retryBodyTurnId").takeIf(String::isNotBlank)
        }
        var reuseStep = resuming && command.optBoolean("reuseStep") && step > 0
        ledger("observing")
        val model: LLMProvider by lazy {
            val mode = store.get("provider","plan")
            provider ?: if (mode == "plan") ChatGptPlanProvider(store,::countCall) else OfficialApiProvider(store,mode,::countCall)
        }
        var previous = ""; var repeats = 0
        var staleAttempts = 0
        var lastDirectScreen: String? = null
        var scopedDevice: AgentDevice? = null
        var selectedApps = emptyMap<String, String>()
        val goal = command.getString("goal")
        var appRequest = goal
        var suggestedApps = emptyMap<String, String>()
        try {
            guard()
            if (!resuming) report("RUNNING",t(R.string.agent_received))
            device()?.prepareDisplay(id,end ?: Long.MAX_VALUE)
            while (persistentDirect || step < stepLimit || reuseStep) {
                guard()
                pictureTap = false
                tapSubmitted = false
                val service = device() ?: error(t(R.string.enable_service))
                try {
                    service.ensureDisplayReady()
                    if (reuseStep) reuseStep = false else step++
                    if (scopedDevice !== service) {
                        selectedApps = if (usesPhoneApps) service.selectPhoneApps(id,phoneOperator) else
                            service.selectApps(id, directApp ?: appRequest, continuation = directApp == null && appRequest == goal)
                        if (usesPhoneApps && selectedApps.isEmpty()) error(t(R.string.direct_no_apps))
                        if (directApp != null && selectedApps.size != 1) error(t(R.string.direct_missing,directApp))
                        if (selectedApps.isEmpty()) {
                            appRequest = ask(t(R.string.which_app))
                            continue
                        }
                        val mentioned = if (automaticApps) NamedApps.match(goal,selectedApps) else selectedApps.keys
                        suggestedApps = selectedApps.filterKeys { it in mentioned }
                        scopedDevice = service
                    }
                    val launch = NamedApps.launchOnlyPackage(goal, suggestedApps)
                    if (!isDirect && launch != null) {
                        openNamedApp(service, launch, selectedApps.getValue(launch))
                        return
                    }
                    service.settle()
                    var o = service.observe()
                    if (isDirect && o.pkg.isNotEmpty() && o.fingerprint != lastDirectScreen) {
                        // After a screen change (back from a picker, a freshly drawn page) the views can
                        // finish drawing after the first read and leave buttons like 첨부 missing.
                        // Sample the screen once more after a short pause and keep the fuller result.
                        lastDirectScreen = o.fingerprint
                        delay(550)
                        service.settle()
                        val again = service.observe()
                        if (again.pkg == o.pkg && again.window == o.window && again.fingerprint != o.fingerprint) o = again
                        lastDirectScreen = o.fingerprint
                    }
                    val action = if (isDirect) nextDirect(service,o,selectedApps) else {
                        if (automaticApps) {
                            val names = suggestedApps.keys + listOf(o.pkg) + selectedApps.keys
                            val choices = names.filter(selectedApps::containsKey).take(32).associateWith(selectedApps::getValue)
                            o.body.put("allowedApps", JSONObject(choices)).put("appSelection","automatic")
                        }
                        val input = JSONObject().put("goal",goal).put("screen",o.body).put("ui_language",language)
                            .put("step",step).put("userAnswers",JSONArray(answers.toList()))
                        if (staleAttempts > 0) input.put("previous_action", "Target changed before execution. Choose from this observation.")
                        val image = if (store.get("vision") == "on") service.vision(o) else null
                        model.next(input,image)
                    }
                    val type = validate(action, o.body)
                    service.ensureDisplayReady()
                    guard()
                    if (o.pkg.isEmpty() && type !in setOf("LAUNCH_APP","ASK_USER","DONE") && !(phoneControl && type=="WAIT")) throw ManualAction(R.string.choose_first)
                    val description = action.getString("display_status")
                    val debug = JSONObject().put("step",step).put("type",type)
                    for(key in listOf("nodeId","x","y","dir")) if(action.has(key)) debug.put(key,action.get(key))
                    log(debug.toString())
                    if (directSession && type == "WAIT" && directRetryHint != null) {
                        // An unmatched OPEN_APP already has an explanation for the next turn.
                        previous = ""
                        repeats = 0
                        continue
                    }
                    val signature = o.fingerprint + JSONObject(action.toString()).apply { remove("display_status") }.toString()
                    // On a direct phone editing screen the same screen often stays put between keystrokes,
                    // scrolls and toolbar taps. Only repeated non-editing actions count there, with a
                    // higher threshold, so one long draft can continue in a single session.
                    val editing = type in setOf("TYPE_BODY", "TYPE_AT_POINT", "TYPE", "DELETE_CHARS", "REPLACE_TEXT",
                        "KEY", "MOVE_CURSOR", "SELECT_TEXT", "SELECT_RANGE", "POINTER_TAP", "ENTER", "SCROLL", "REFRESH", "WAIT")
                    val relaxed = directSession && phoneOperator
                    repeats = if (signature == previous && !(relaxed && editing)) repeats + 1 else 0
                    previous = signature
                    if (!persistentDirect) check(repeats < if (relaxed) 12 else 3) { t(R.string.repeating) }
                    when (type) {
                        "DONE" -> {
                            if (persistentDirect && !finishOnDone) {
                                report("RUNNING", action.getString("result"))
                            } else {
                                report("DONE",description,result=action.getString("result"))
                                ledger("done")
                                return
                            }
                        }
                        "ASK_USER" -> ask(action.getString("question"))
                        "WAIT" -> { report("RUNNING",description); delay(action.getLong("ms")) }
                        else -> {
                            val fresh = service.observe()
                            // beta.47: revalidate + approval summary read the observed nodes. A hard
                            // limit (VALIDATE_TIMEOUT_MS) makes a stuck getter end in a fresh
                            // observation with a hint, never in a frozen session.
                            val live: JSONObject
                            val summary: String?
                            try {
                                val checked = AccessibilityIpc.call("revalidate", VALIDATE_TIMEOUT_MS) {
                                    val candidate = revalidateAction(action, o, fresh)
                                    candidate to service.approvalSummary(candidate, fresh)
                                }
                                live = checked.first
                                summary = checked.second
                            } catch (e: AccessibilityIpc.HardTimeout) {
                                DiagLog.record("validate_timeout", "step" to step, "type" to type, "label" to e.label, "ms" to e.timeoutMs)
                                directRetryHint = t(R.string.direct_check_timeout)
                                ledger("observing")
                                throw ScreenChanged("check timeout: " + e.label)
                            }
                            if (o.fingerprint != fresh.fingerprint && summary == null) {
                                val oldSummary = AccessibilityIpc.orNull("revalidate_old", VALIDATE_TIMEOUT_MS) { service.approvalSummary(action, o) }
                                if (oldSummary != null) throw ScreenChanged()
                            }
                            var approval: ApprovalBinding? = null
                            if (summary != null) {
                                if (directSession) {
                                    if (type == "CLICK") {
                                        val block = try {
                                            AccessibilityIpc.call("click_block", VALIDATE_TIMEOUT_MS) { fresh.recoverableClickBlock(live) }
                                        } catch (e: AccessibilityIpc.HardTimeout) {
                                            DiagLog.record("validate_timeout", "step" to step, "type" to type, "label" to e.label, "ms" to e.timeoutMs)
                                            directRetryHint = t(R.string.direct_check_timeout)
                                            ledger("observing")
                                            throw ScreenChanged("click block timeout: " + e.label)
                                        }
                                        block?.let { throw it }
                                    }
                                    report("CANCELLED",t(R.string.direct_local_step))
                                    ledger("done")
                                    return
                                }
                                val rawLabel = service.buttonLabel(live,fresh)
                                if(type=="CLICK" && (rawLabel.isNullOrBlank() || rawLabel.length>120)) throw ManualAction(R.string.unlabelled)
                                val gate = UUID.randomUUID().toString()
                                val elapsedDeadline = android.os.SystemClock.elapsedRealtime()+180_000
                                val digest = hash(id + "|" + step + "|" + fresh.fingerprint + "|" + live + "|" + rawLabel + "|" + summary)
                                val pending = JSONObject().put("approvalId",gate).put("observationId",fresh.id).put("actionDigest",digest).put("summary",summary)
                                rawLabel?.let { pending.put("button_label",it) }
                                report("PENDING_APPROVAL",description,pending)
                                val decision = try {waitFor("APPROVAL_DECISION",180_000) { it.optString("approvalId") == gate }}
                                    catch(e:kotlinx.coroutines.TimeoutCancellationException){throw StaleApproval()}
                                if(decision.optString("decision") != "APPROVE" || decision.optString("observationId") != fresh.id ||
                                    decision.optString("actionDigest") != digest) throw StaleApproval()
                                approval = ApprovalBinding(rawLabel,minOf(end ?: Long.MAX_VALUE,Instant.parse(decision.getString("expiresAt")).toEpochMilli()),elapsedDeadline)
                                val confirmed = try {service.observe()} catch(e:ManualAction){throw StaleApproval()} catch(e:Locked){throw StaleApproval()}
                                approval.verify(confirmed.fingerprint == fresh.fingerprint, runCatching { service.buttonLabel(live, confirmed) }.getOrNull())
                                if(runCatching{service.approvalSummary(live,confirmed)}.getOrNull()!=summary) throw StaleApproval()
                            }
                            guard()
                            service.ensureDisplayReady()
                            guard()
                            ledger("acting"); takingAction = true
                            if ((isDirect || automaticApps) && type=="LAUNCH_APP") {
                                val pkg=live.getString("package")
                                val opened = if (directSession) tryDirectLaunch(service,pkg) else service.openAndConfirm(pkg,::guard)
                                if (!opened && directSession) {
                                    guard()
                                    takingAction = false
                                    ledger("observing")
                                    directRetryHint = t(R.string.direct_open_retry,selectedApps.getValue(pkg).take(80))
                                    previous = ""
                                    repeats = 0
                                    staleAttempts = 0
                                    if (phoneControl) scopedDevice = null
                                    continue
                                }
                                if (!opened) {
                                    ledger("acted")
                                    report("OUTCOME_UNKNOWN",t(R.string.app_open_unconfirmed,selectedApps.getValue(pkg)))
                                    return
                                }
                            } else {
                                val actionStarted = android.os.SystemClock.elapsedRealtime()
                                val finished = withTimeoutOrNull(ACTION_TIMEOUT_MS) {
                                    service.perform(live,fresh,approval) {
                                        guard()
                                        tapSubmitted = true
                                    }
                                }
                                DiagLog.record("action", "type" to type, "step" to step,
                                    "ms" to (android.os.SystemClock.elapsedRealtime() - actionStarted), "ok" to (finished != null))
                                if (finished == null) throw ManualAction(R.string.action_timed_out)
                            }
                            staleAttempts = 0
                            ledger("acted")
                            report("RUNNING",description)
                            takingAction = false; ledger("observing")
                        }
                    }
                } catch (e: ScreenChanged) {
                    log(JSONObject().put("step", step).put("reason", e.message).toString())
                    takingAction = false
                    ledger("observing")
                    previous = ""
                    repeats = 0
                    staleAttempts++
                    if (isDirect) {
                        report("RUNNING", t(R.string.direct_changed))
                    } else if (staleAttempts == 1) {
                        report("RUNNING", t(R.string.screen_changed))
                    } else {
                        ask(t(R.string.target_keeps_changing))
                        staleAttempts = 0
                    }
                } catch (e: Locked) {
                    if (takingAction) { report("OUTCOME_UNKNOWN",t(R.string.lock_during_action)); return }
                    report("DEVICE_LOCKED",t(e.reason))
                    while (true) {
                        guard(); delay(1000)
                        try { service.ensureDisplayReady(); break } catch (_: Locked) { }
                    }
                    report("RUNNING",t(R.string.unlocked))
                } catch (e: Reauth) {
                    store.put("plan.reauth", "required")
                    val old = store.get("plan.profile")
                    report("REAUTH_REQUIRED",t(R.string.need_reauth))
                    while (store.get("plan.profile") == old) { guard(); delay(2000) }
                    report("RUNNING",t(R.string.reauth_ok))
                } catch (e: ManualAction) {
                    if (!handleManualAction(e)) return
                    if (e is PointerBlocked || pictureTap) {
                        previous = ""
                        repeats = 0
                    }
                }
            }
            report("FAILED",t(R.string.step_limit,stepLimit))
        } catch (e: StaleApproval) { report("CANCELLED",t(R.string.approval_changed),ack=false) }
        catch (e: Stopped) { report("CANCELLED",t(R.string.stopped),ack=false) }
        catch (e: kotlinx.coroutines.TimeoutCancellationException) { report(if (takingAction) "OUTCOME_UNKNOWN" else "FAILED",t(R.string.wait_expired),ack=false) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val reason = if (e is HttpFailure && e.status == 429) t(R.string.model_limit) else (e.message ?: t(R.string.run_error))
            DiagLog.record("engine_error", "exc" to e.javaClass.simpleName, "msg" to (e.message ?: "").take(80), "step" to step)
            report(if (takingAction) "OUTCOME_UNKNOWN" else "FAILED",reason.take(180),ack=false)
        } finally {
            if (!abandoned) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { device()?.releaseApps(id) }
        }
    }
}
