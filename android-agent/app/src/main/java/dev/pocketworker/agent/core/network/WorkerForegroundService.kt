package dev.pocketworker.agent.core.network

import dev.pocketworker.agent.R
import dev.pocketworker.agent.tr
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.os.IBinder
import android.os.PowerManager
import dev.pocketworker.agent.core.SecureStore
import dev.pocketworker.agent.core.agent.AgentEngine
import dev.pocketworker.agent.core.diag.DiagLog
import dev.pocketworker.agent.core.update.AppUpdater
import dev.pocketworker.agent.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class WorkerForegroundService : Service() {
    companion object {
        val logs = MutableStateFlow<List<String>>(emptyList())
        val running = MutableStateFlow(false)
        val timeline = MutableStateFlow<List<JSONObject>>(emptyList())
        val activeStep = MutableStateFlow<Int?>(null)
        val connected = MutableStateFlow(false)
        internal val connectionIssue = MutableStateFlow<RelayIssue?>(null)
        private const val channel = "worker-session"
        private const val notificationId = 80
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var connection: Job? = null
    @Volatile private var currentEngine: AgentEngine? = null
    // The job wake lock is kept here so a detached (stuck) engine's hold can be released at once.
    private var jobLock: PowerManager.WakeLock? = null
    private fun acquireJobLock(hold: Long): PowerManager.WakeLock {
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketWorker:job").apply { setReferenceCounted(false) }
        jobLock = lock
        if (hold == 0L) lock.acquire() else lock.acquire(hold)
        return lock
    }
    private fun releaseJobLock(lock: PowerManager.WakeLock?) {
        runCatching { if (lock != null && lock.isHeld) lock.release() }
        if (jobLock === lock) jobLock = null
    }
    private fun releaseDetachedJobLock() {
        val lock = jobLock; jobLock = null
        runCatching { if (lock != null && lock.isHeld) lock.release() }
    }
    private fun progress(frame: JSONObject) {
        val now = System.currentTimeMillis()
        timeline.update { old ->
            val same = old.takeIf { it.lastOrNull()?.optString("commandId") == frame.getString("commandId") }.orEmpty()
            val entry = JSONObject().put("commandId",frame.getString("commandId")).put("step",frame.getInt("step")).put("state",frame.getString("state"))
                .put("display_status",frame.getString("display_status")).put("at",now).put("elapsed_ms",now-(same.lastOrNull()?.optLong("at") ?: now))
            (same + entry).takeLast(48)
        }
        activeStep.value = frame.getInt("step")
    }
    private fun log(message: String) { logs.update { (it + message).takeLast(60) } }
    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
        DiagLog.record("service_start", "version" to dev.pocketworker.agent.BuildConfig.VERSION_NAME)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channel,tr(R.string.worker_channel),NotificationManager.IMPORTANCE_LOW))
        scope.launch(Dispatchers.Main.immediate) {
            activeStep.collect { step ->
                if (running.value) manager.notify(notificationId, notification(step))
            }
        }
    }
    private fun notification(step: Int?): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),flags)
        val stop = PendingIntent.getService(this,1,Intent(this,WorkerForegroundService::class.java).setAction("STOP"),flags)
        return Notification.Builder(this,channel).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(tr(R.string.app_name))
            .setContentText(if (step != null && step > 0) tr(R.string.worker_step,step) else tr(R.string.worker_notification))
            .setOnlyAlertOnce(true).setOngoing(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null,tr(R.string.stop),stop).build()).build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            val store = SecureStore(this)
            store.putAll(mapOf("worker.pausedFor" to RelayApi(store).pairedDeviceId(), "worker.pauseReason" to ""))
            connectionIssue.value = null
            val engine = currentEngine
            if (engine != null) engine.stopFromWorker() else {
                val lastId = JSONObject(store.get("relay.ledger","{}")).optString("id")
                if (lastId.isNotBlank()) store.put("relay.localStop",lastId)
            }
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(notificationId,notification(activeStep.value))
        if (connection?.isActive == true) return START_STICKY
        val store = SecureStore(this)
        val device = RelayApi(store).pairedDeviceId()
        if (device.isEmpty() || store.get("worker.pausedFor") == device) {
            stopSelf()
            return START_NOT_STICKY
        }
        connectionIssue.value = null
        running.value = true
        connection = scope.launch {
            val networks = runCatching { RelayNetworks(getSystemService(ConnectivityManager::class.java)) }
                .onFailure { log("NetworkCallback " + RelayDiagnostics.describe(it)) }.getOrNull()
            // Keep the CPU awake while the worker service runs, so the heartbeat, token renewal and
            // reconnect keep going after a direct session ends and the tablet screen turns off.
            val keepAlive = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketWorker:relay").apply { setReferenceCounted(false) }
            runCatching { keepAlive.acquire() }.onFailure { log("KeepAlive " + RelayDiagnostics.describe(it)) }
            // The one-tap updater used to check only while the app screen was open. The worker service
            // runs all night on the tablet, so it checks too: right after connecting and then every
            // six hours (AppUpdater throttles repeated checks itself).
            val updater = launch {
                while (isActive) {
                    runCatching { AppUpdater.checkInBackground(applicationContext, RelayApi(store)) }
                    delay(6 * 60 * 60_000L)
                }
            }
            try {
                RelayClient(RelayApi(store)).run(::log, state = { online, issue ->
                    if (isActive) {
                        connected.value = online
                        connectionIssue.value = issue
                    }
                }, network = networks?.current, transport = { networks?.transport() ?: "UNKNOWN" }) { ws, frames ->
                    val inbox = PhotoInbox(applicationContext, store, ws::send, ::log)
                    // The diagnostic ring rides on the same device socket: it is flushed once right
                    // after connecting and then only when a new record was added.
                    DiagLog.sender = { frame -> ws.send(frame) }
                    DiagLog.flushNow()
                    val diagFlusher = CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                        while (isActive) {
                            delay(2_500)
                            DiagLog.flushIfChanged()
                        }
                    }
                    try {
                        runWorkerCommands(frames, { msg -> AgentEngine(store, msg, ws::send, ::log, progress = ::progress) },
                            onPhoto = { photo -> inbox.handle(photo) },
                            onUpdate = { message -> AppUpdater.acceptPush(applicationContext, RelayApi(store), message) },
                            onAbandoned = { releaseDetachedJobLock() }) { engine ->
                            currentEngine = engine
                            val lock = acquireJobLock(engine.wakeLockMillis)
                            try {
                                engine.run()
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { log(e.message?.take(120) ?: tr(R.string.job_end)) }
                            finally {
                                if (currentEngine === engine) currentEngine = null
                                activeStep.value = null
                                releaseJobLock(lock)
                                runCatching { AppUpdater.checkInBackground(applicationContext, RelayApi(store)) }
                            }
                        }
                    } finally {
                        diagFlusher.cancel()
                        DiagLog.sender = null
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: RelayStopped) {
                if (isActive && device == RelayApi(store).pairedDeviceId()) {
                    store.putAll(mapOf("worker.pausedFor" to device, "worker.pauseReason" to e.issue.name))
                    connectionIssue.value = e.issue
                    log(tr(e.issue.description))
                }
            }
            catch (e: Exception) { log(tr(R.string.session_end) + " · " + RelayDiagnostics.describe(e)) }
            finally {
                updater.cancel()
                runCatching { if (keepAlive.isHeld) keepAlive.release() }
                runCatching { networks?.close() }
                if (isActive) stopSelf()
            }
        }
        return START_STICKY
    }
    override fun onDestroy() {
        dev.pocketworker.agent.core.accessibility.AgentAccessibilityService.current?.endSession()
        running.value = false
        connected.value = false
        activeStep.value = null
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}

internal suspend fun runWorkerCommands(frames: ReceiveChannel<String>, create: (JSONObject) -> AgentEngine,
                                       onPhoto: suspend (JSONObject) -> Unit = {},
                                       onUpdate: (JSONObject) -> Unit = {},
                                       onAbandoned: () -> Unit = {},
                                       execute: suspend (AgentEngine) -> Unit) {
    val routed = ConcurrentHashMap<String, AgentEngine>()
    val ready = Channel<AgentEngine>(1)
    val executing = java.util.concurrent.atomic.AtomicReference<AgentEngine?>()
    // The runner is not a child of the socket coroutine. When the socket drops while an action is
    // stuck in a framework call (for example a WebView click), cancelling the engine cannot finish
    // at once; waiting for it used to hold the reconnect loop and the tablet looked offline for
    // minutes. After a short grace the stuck engine is detached and the reconnect can go on.
    val runnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runner = runnerScope.launch {
        for (engine in ready) {
            executing.set(engine)
            try { execute(engine) }
            finally { routed.remove(engine.id, engine); executing.compareAndSet(engine, null) }
        }
    }
    try {
        coroutineScope {
            for (raw in frames) {
                val message = JSONObject(raw)
                val kind = message.optString("type")
                if (kind == "ERROR") { executing.get()?.receive(message); continue }
                if (kind == "PHOTO") { launch { runCatching { onPhoto(message) } }; continue }
                // A one-tap update alert from the relay/dashboard has no command to run on the phone.
                if (kind == "UPDATE_NOTIFY") { launch { runCatching { onUpdate(message) } }; continue }
                val id = message.optString("commandId")
                if (id.isEmpty()) continue
                val engine = routed[id]
                if (engine != null) { engine.receive(message); continue }
                if (kind !in setOf("COMMAND","RESUME","RESUME_DIRECT","CANCEL","APPROVAL_DECISION","INPUT_ANSWER")) continue
                val next = create(message)
                routed[id] = next
                if (ready.trySend(next).isFailure) throw IOException(tr(R.string.buffer_full))
            }
        }
    } finally {
        ready.cancel()
        runner.cancel()
        val finished = withTimeoutOrNull(1_500) { runner.join(); true } ?: false
        if (!finished) {
            executing.get()?.abandoned = true
            runCatching { onAbandoned() }
        }
        runnerScope.cancel()
    }
}
