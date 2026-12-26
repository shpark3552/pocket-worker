package dev.pocketworker.agent.ui

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.pocketworker.agent.R
import dev.pocketworker.agent.tr
import dev.pocketworker.agent.core.network.*
import dev.pocketworker.agent.core.update.AppUpdater
import dev.pocketworker.agent.core.update.UpdateState
import kotlinx.coroutines.delay
import org.json.JSONObject
import android.os.SystemClock

private enum class WorkerPanel { ACCESS, POWER, PAIR, USAGE }

@Composable internal fun WorkerScreen(activity: MainActivity, api: RelayApi, enabled: Boolean, visible: Boolean, onRegistration: ()->Unit) {
    val store = api.store
    val scope = rememberCoroutineScope()
    var panel by rememberSaveable { mutableStateOf<WorkerPanel?>(null) }
    var info by remember { mutableStateOf("") }
    var pair by remember { mutableStateOf(api.pendingPair()) }
    var claimed by remember { mutableStateOf<JSONObject?>(null) }
    var device by remember { mutableStateOf(api.pairedDeviceId()) }
    var busy by remember { mutableStateOf(false) }
    var verifiedPair by remember { mutableStateOf("") }
    var validUntil by remember { mutableStateOf<Long?>(null) }
    var clock by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var connectAttempt by remember { mutableIntStateOf(0) }
    val running by WorkerForegroundService.running.collectAsState()
    val connected by WorkerForegroundService.connected.collectAsState()
    val connectionIssue by WorkerForegroundService.connectionIssue.collectAsState()
    val timeline by WorkerForegroundService.timeline.collectAsState()
    val logs by WorkerForegroundService.logs.collectAsState()
    val step by WorkerForegroundService.activeStep.collectAsState()
    val paired = device.isNotBlank()
    val paused = remember(device, running, visible, connectAttempt) { paired && store.get("worker.pausedFor") == device }
    val pauseReason = remember(paused, connectAttempt, device) {
        if (paused) store.get("worker.pauseReason").let { name -> RelayIssue.entries.find { it.name == name } } else null
    }
    val issue = if (running) connectionIssue else pauseReason
    var startedAt by remember(device) { mutableLongStateOf(0L) }
    var waiting by remember(device) { mutableStateOf(true) }
    var startError by remember(device) { mutableStateOf(false) }
    LaunchedEffect(visible, enabled, device, connectAttempt) {
        if (visible && enabled && paired && store.get("worker.pausedFor") != device && !WorkerForegroundService.running.value) {
            startedAt = SystemClock.elapsedRealtime()
            waiting = true
            startError = runCatching {
                activity.startForegroundService(Intent(activity, WorkerForegroundService::class.java))
            }.isFailure
        }
    }
    LaunchedEffect(startedAt, running) {
        if (startedAt > 0 && !running) { delay((2500 - (SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0)); waiting=false }
    }
    var readyDisplay by remember { mutableStateOf(store.get("display.ready","on") == "on") }
    var standby by remember { mutableStateOf(false) }
    fun open(next: WorkerPanel) { info=""; panel=next }
    fun verified(invite: JSONObject, response: JSONObject) {
        clock=SystemClock.elapsedRealtime()
        verifiedPair=invite.getString("pairingId")
        validUntil=if (response.has("expiresInMs")) clock+response.getLong("expiresInMs") else null
    }
    fun requestCode() {
        if (busy) return
        busy=true; info=""
        scope.action({info=it}) {
            try {
                val next=api.startPair(pair,keepDevice=running)
                pair=next; claimed=null; verified(next,next)
            } catch (e: HttpFailure) {
                info=tr(when {
                    e.status==429 -> R.string.native_rate_limit
                    e.message=="PAIRING_NOT_CLAIMED" -> R.string.pair_update_relay
                    else -> R.string.native_network_error
                })
            } catch (e: java.io.IOException) { info=tr(R.string.pair_retry) }
            finally { pair=api.pendingPair(); busy=false }
        }
    }
    fun pairPanel() {
        open(WorkerPanel.PAIR)
        if (pair==null && !paired) requestCode()
    }
    val currentPair = pair
    val inviteId=currentPair?.getString("pairingId")
    val retryRefresh=currentPair?.optBoolean("refreshPending")==true
    LaunchedEffect(inviteId,visible,busy,retryRefresh) {
        if (!visible || busy || currentPair==null || retryRefresh) return@LaunchedEffect
        var retry=10_000L
        while (api.isCurrentPair(currentPair)) {
            val interval=try {
                val result=api.pairStatus(pair=currentPair)
                if (busy || !api.isCurrentPair(currentPair)) return@LaunchedEffect
                verified(currentPair,result)
                val reserved=result.optString("state")=="CLAIMED"
                if (reserved && claimed==null) { claimed=result; panel=WorkerPanel.PAIR }
                retry=10_000L
                val remaining=result.optLong("expiresInMs",10_000L).coerceAtLeast(250)
                if (reserved) remaining else minOf(10_000L,remaining)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: java.io.IOException) {
                if (e is HttpFailure && e.status in setOf(404,410) && e.message=="PAIRING_UNAVAILABLE") {
                    if (!busy && api.isCurrentPair(currentPair)) {
                        api.forgetPair(currentPair); pair=null; claimed=null; verifiedPair=""; info=tr(R.string.expired_code)
                    }
                    return@LaunchedEffect
                }
                retry=(retry*2).coerceAtMost(60_000L)
                maxOf(retry,(e as? HttpFailure)?.retryAfter ?: 0L)
            }
            delay(interval)
        }
    }
    LaunchedEffect(validUntil,panel,visible) {
        val until=validUntil ?: return@LaunchedEffect
        if (!visible || panel!=WorkerPanel.PAIR) return@LaunchedEffect
        while (true) {
            clock=SystemClock.elapsedRealtime()
            if (clock>=until) break
            delay(minOf(1_000L,until-clock))
        }
    }
    LaunchedEffect(visible,running,connected,issue,step,panel,standby) {
        if(visible && connected && step==null && panel==null && !standby) { delay(60_000); standby=true }
        if(step!=null || !connected && issue != null) standby=false
    }
    LaunchedEffect(visible, api.base) {
        if (visible && api.base.isNotEmpty()) AppUpdater.checkInBackground(activity, api)
    }
    if(standby) { Standby(activity,connected,visible){standby=false}; return }

    val headline = when {
        !enabled -> R.string.hero_access
        !paired -> R.string.hero_pair
        step != null -> R.string.hero_working
        connected -> R.string.hero_online
        pauseReason != null -> R.string.relay_stopped
        paused -> R.string.remote_paused
        startError || !waiting && !running -> R.string.remote_waiting
        else -> R.string.hero_connecting
    }
    Surface(Modifier.fillMaxWidth(), shape=RoundedCornerShape(24.dp), color=Pine, contentColor=Color.White) {
        Column(Modifier.padding(20.dp), verticalArrangement=Arrangement.spacedBy(10.dp)) {
            DeviceLinkArt(paired)
            Text(tr(headline), style=MaterialTheme.typography.headlineSmall, fontWeight=FontWeight.Bold)
            if (enabled && paired && !connected && issue != null) {
                Text(tr(issue.description), style=MaterialTheme.typography.bodyMedium)
                if (!running && issue == RelayIssue.REPAIR) {
                    Button(onClick=::pairPanel) { Text(tr(R.string.pair_phone)) }
                }
            }
            when {
                !enabled -> Button(onClick={open(WorkerPanel.ACCESS)}) { Text(tr(R.string.setup_access)) }
                !paired -> Button(onClick=::pairPanel) { Text(tr(if(currentPair!=null) R.string.show_code else R.string.pair_phone)) }
                running -> TextButton(onClick={
                    activity.startService(Intent(activity, WorkerForegroundService::class.java).setAction("STOP"))
                }, colors=ButtonDefaults.textButtonColors(contentColor=Mint)) { Text(tr(R.string.pause_remote)) }
                paused || startError || !waiting -> TextButton(onClick={
                    store.putAll(mapOf("worker.pausedFor" to "", "worker.pauseReason" to "")); connectAttempt++
                }, colors=ButtonDefaults.textButtonColors(contentColor=Mint)) { Text(tr(if(paused && pauseReason==null) R.string.resume_remote else R.string.retry_connection)) }
            }
        }
    }
    UpdateBanner(activity)
    if(!paired) {
        Text(tr(R.string.pair_auto_help), style=MaterialTheme.typography.bodySmall)
        InviteScanner(api,!running && !busy,onRegistration)
    }
    if(info.isNotBlank() && panel==null) Text(info,color=MaterialTheme.colorScheme.primary)
    Text(tr(R.string.setup_progress,listOf(enabled,paired).count {it}),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
    CardGroup {
        SetupRow("1",tr(R.string.setup_access),tr(if(enabled)R.string.access_on else R.string.access_off),enabled){open(WorkerPanel.ACCESS)}
        HorizontalDivider(Modifier.padding(horizontal=16.dp),color=MaterialTheme.colorScheme.outlineVariant)
        SetupRow("2",tr(R.string.setup_pair),tr(if(paired)R.string.phone_paired else if(pair!=null)R.string.code_waiting else R.string.pair_phone),paired){pairPanel()}
        HorizontalDivider(Modifier.padding(horizontal=16.dp),color=MaterialTheme.colorScheme.outlineVariant)
        SetupRow("+",tr(R.string.battery_settings),tr(if(activity.batteryExempt)R.string.battery_done else R.string.battery_optional),activity.batteryExempt){open(WorkerPanel.POWER)}
    }
    if(timeline.isNotEmpty()) Panel { Section(tr(R.string.activity_history)); Timeline(timeline) }
    if(paired) TextButton(onClick={open(WorkerPanel.USAGE)}) { Text(tr(R.string.dashboard)) }
    if(running) TextButton(onClick={standby=true}) { Text(tr(R.string.standby)) }
    if(logs.isNotEmpty()) DebugLogs(logs.takeLast(30).joinToString("\n"))

    val active = panel ?: return
    val title = when(active) {
        WorkerPanel.ACCESS -> R.string.setup_access
        WorkerPanel.POWER -> R.string.battery_settings
        WorkerPanel.PAIR -> R.string.pair_phone
        WorkerPanel.USAGE -> R.string.dashboard
    }
    Sheet(tr(title),{panel=null}) {
        when(active) {
            WorkerPanel.ACCESS -> {
                Text(tr(R.string.access_guide))
                Button(onClick={if(!activity.deviceSettings.accessibility()) info=tr(R.string.settings_unavailable)}) { Text(tr(R.string.open_accessibility)) }
                if(Build.VERSION.SDK_INT>=33 && !enabled) {
                    HorizontalDivider()
                    var help by rememberSaveable {mutableStateOf(false)}
                    TextButton(onClick={help=!help}) {Text(tr(R.string.restricted_toggle))}
                    if(help) {
                        Text(tr(R.string.access_denied_help))
                        OutlinedButton(onClick={if(!activity.deviceSettings.appInfo())info=tr(R.string.settings_unavailable)}) { Text(tr(R.string.own_app_info)) }
                    }
                }
                if(enabled) Text(tr(R.string.access_on),color=MaterialTheme.colorScheme.primary)
            }
            WorkerPanel.POWER -> {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(tr(R.string.display_ready),Modifier.weight(1f))
                    Switch(checked=readyDisplay,onCheckedChange={ enabled ->
                        readyDisplay=enabled
                        store.put("display.ready",if(enabled) "on" else "off")
                        dev.pocketworker.agent.core.accessibility.AgentAccessibilityService.current?.workerDisplay?.setEnabled(enabled)
                    })
                }
                Text(tr(R.string.display_ready_help))
                Text(tr(R.string.charging_help))
                OutlinedButton(onClick={if(!activity.deviceSettings.chargingDisplay()) info=tr(R.string.settings_unavailable)}) {Text(tr(R.string.charging_settings))}
                HorizontalDivider()
                Text(tr(if(activity.batteryExempt)R.string.battery_done else R.string.battery_help))
                if(!activity.batteryExempt) Button(onClick={if(!activity.deviceSettings.battery())info=tr(R.string.settings_unavailable)}) {Text(tr(R.string.battery_allow))}
                OutlinedButton(onClick={activity.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS))}) {Text(tr(R.string.display_settings))}
                TextButton(onClick={activity.getSystemService(KeyguardManager::class.java).requestDismissKeyguard(activity,null)}) {Text(tr(R.string.unlock_request))}
                TextButton(onClick={panel=null;standby=true}) {Text(tr(R.string.standby))}
            }
            WorkerPanel.PAIR -> {
                Text(tr(R.string.pair_auto_help))
                InviteScanner(api,!running && !busy,onRegistration)
                if(paired) Text(tr(R.string.phone_paired),color=MaterialTheme.colorScheme.primary)
                val match=claimed
                val remaining=validUntil?.let { (it-clock).coerceAtLeast(0) }
                val usable=currentPair!=null && verifiedPair==inviteId && !retryRefresh && (remaining==null || remaining>0)
                if(currentPair!=null && usable && match!=null) {
                    Text(tr(R.string.pair_compare))
                    Text(match.getString("phrase"),style=MaterialTheme.typography.headlineMedium,fontFamily=FontFamily.Monospace)
                    Button(enabled=!busy,onClick={
                        busy=true
                        scope.action({info=it}) {
                            try {
                                device=api.pairStatus(true,currentPair).getString("deviceId"); pair=null;claimed=null;panel=null;info=tr(R.string.pair_done)
                                connectAttempt++
                            } finally {busy=false}
                        }
                    }) {Text(tr(R.string.confirm_pair))}
                } else if(currentPair!=null && usable && !busy) {
                    Text(tr(R.string.scan_from_phone))
                    PairCode(api.base,currentPair)
                    Text(tr(R.string.pair_manual))
                    Text(api.base,style=MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick={
                            activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(tr(R.string.role_controller),api.base))
                            info=tr(R.string.controller_address_copied)
                        }) {Text(tr(R.string.copy_controller_address))}
                    }
                } else if(!busy) Text(tr(if(retryRefresh) R.string.pair_retry else if(currentPair!=null) R.string.pair_verifying else R.string.pair_manual))
                if(usable && remaining!=null && !busy) {
                    val seconds=(remaining+999)/1000
                    Text(tr(R.string.pair_code_remaining,seconds/60,seconds%60))
                }
                OutlinedButton(enabled=!busy && api.base.isNotEmpty(),onClick=::requestCode){Text(tr(R.string.new_code))}
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            WorkerPanel.USAGE -> RelayDashboard(api,"worker",visible)
        }
        if(info.isNotBlank()) Text(info,color=MaterialTheme.colorScheme.primary)
    }
}

@Composable private fun UpdateBanner(activity: MainActivity) {
    val state by AppUpdater.state.collectAsState()
    when (val current = state) {
        is UpdateState.Available -> Panel {
            Text(tr(R.string.update_available, current.release.shortName), style=MaterialTheme.typography.titleMedium, fontWeight=FontWeight.Bold)
            Text(tr(R.string.update_available_hint), style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick={AppUpdater.start(activity)}) {
                Text(tr(if (AppUpdater.allowed(activity)) R.string.update_now else R.string.update_allow_install))
            }
        }
        is UpdateState.Downloading -> Panel {
            Text(tr(R.string.update_downloading, current.release.shortName, current.percent), style=MaterialTheme.typography.titleMedium)
            LinearProgressIndicator(progress={ if(current.total > 0) (current.downloaded.toFloat()/current.total).coerceIn(0f,1f) else 0f }, modifier=Modifier.fillMaxWidth())
        }
        is UpdateState.Ready -> Panel {
            Text(tr(R.string.update_ready, current.release.shortName), style=MaterialTheme.typography.titleMedium, fontWeight=FontWeight.Bold)
            Text(tr(R.string.update_ready_hint), style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick={AppUpdater.start(activity)}) { Text(tr(R.string.update_install_now)) }
        }
        is UpdateState.Failed -> Panel {
            Text(current.message, color=MaterialTheme.colorScheme.error)
            Button(onClick={AppUpdater.start(activity)}) { Text(tr(R.string.update_retry)) }
        }
        UpdateState.Idle -> {}
    }
}

@Composable private fun PairCode(base: String, pair: JSONObject) {
    val code=pair.getString("code")
    val qr=remember(base,pair) {
        val size=320
        val matrix=QRCodeWriter().encode(base+"/#pair="+pair.getString("ticket"),BarcodeFormat.QR_CODE,size,size)
        Bitmap.createBitmap(IntArray(size*size){if(matrix[it%size,it/size])android.graphics.Color.BLACK else android.graphics.Color.WHITE},size,size,Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Column(Modifier.fillMaxWidth().background(Color.White,RoundedCornerShape(16.dp)).padding(10.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        Image(qr,tr(R.string.qr_description),Modifier.size(145.dp))
        Text(code.chunked(3).joinToString(" "),fontSize=28.sp,fontFamily=FontFamily.Monospace,fontWeight=FontWeight.Bold,color=Pine)
    }
}
