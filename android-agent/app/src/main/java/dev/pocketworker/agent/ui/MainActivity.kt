package dev.pocketworker.agent.ui

import dev.pocketworker.agent.R
import dev.pocketworker.agent.tr
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import dev.pocketworker.agent.AppLanguage
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.Image
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.pocketworker.agent.BuildConfig
import dev.pocketworker.agent.core.SecureStore
import dev.pocketworker.agent.core.accessibility.AgentAccessibilityService
import dev.pocketworker.agent.core.update.AppUpdater
import dev.pocketworker.agent.core.network.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    internal val deviceSettings by lazy { DeviceSettings(this) }
    private var foreground by mutableStateOf(false)
    private var enabled by mutableStateOf(false)
    private var navigation by mutableIntStateOf(0)
    private var languageChoice by mutableStateOf("system")
    var batteryExempt by mutableStateOf(false)
        private set
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguage.activityContext(newBase))

    private fun changeLanguage(language: String) {
        if (languageChoice == language) return
        AppLanguage.select(this, language)
        languageChoice = language
        if (android.os.Build.VERSION.SDK_INT < 33) recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val store = SecureStore(this)
        val api = RelayApi(store)
        if (api.base.isEmpty() && BuildConfig.DEFAULT_RELAY_ORIGIN.isNotEmpty()) api.configure(BuildConfig.DEFAULT_RELAY_ORIGIN)
        if (store.get("migration.workerOnly").isEmpty()) {
            store.putAll(listOf("role","relay.controller","relay.nativePair","relay.job","relay.draft").associateWith { "" } + ("migration.workerOnly" to "done"))
        }
        setContent {
            var origin by remember { mutableStateOf(api.base) }
            var base by remember(origin) { mutableStateOf(origin) }
            var message by remember { mutableStateOf("") }
            val scope=rememberCoroutineScope()
            val worker by WorkerForegroundService.running.collectAsState()
            val step by WorkerForegroundService.activeStep.collectAsState()
            var settings by rememberSaveable { mutableStateOf(origin.isEmpty()) }
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) NightPalette else DayPalette) {
                Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(horizontal=20.dp)) {
                        Row(Modifier.fillMaxWidth().heightIn(min=54.dp),verticalAlignment=Alignment.CenterVertically) {
                            Image(painterResource(R.drawable.ic_pocket_worker),null,Modifier.size(30.dp))
                            Spacer(Modifier.width(9.dp))
                            Text(tr(R.string.app_name),Modifier.weight(1f),style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,
                                maxLines=1,overflow=TextOverflow.Ellipsis)
                            val korean = languageChoice == "ko" || languageChoice == "system" && AppLanguage.active() == "ko"
                            TextButton(onClick={changeLanguage(if (korean) "en" else "ko")}) {
                                Text(tr(if (korean) R.string.english else R.string.korean))
                            }
                            TextButton(onClick={settings=true}) {Text(tr(R.string.app_settings))}
                        }
                        key(origin,navigation) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical=14.dp),
                                verticalArrangement=Arrangement.spacedBy(14.dp)) {
                                WorkerScreen(this@MainActivity,api,enabled,foreground) { origin=api.base; navigation++ }
                            }
                        }
                    }
                    if(settings) Sheet(tr(R.string.app_settings),{settings=false}) {
                        Text(tr(R.string.language),style=MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            listOf("system" to R.string.system,"en" to R.string.english,"ko" to R.string.korean).forEach { (lang,label) ->
                                FilterChip(selected=languageChoice==lang,onClick={changeLanguage(lang)},label={Text(tr(label))})
                            }
                        }
                        var confirm by remember { mutableStateOf(store.ownerConfirmation) }
                        Row(
                            Modifier.fillMaxWidth().toggleable(confirm, role = Role.Switch) {
                                store.ownerConfirmation = it
                                confirm = it
                            }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(tr(R.string.owner_confirmation), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            Switch(checked = confirm, onCheckedChange = null)
                        }
                        Text(tr(if (confirm) R.string.owner_confirmation_on else R.string.owner_confirmation_off),
                            style = MaterialTheme.typography.bodyMedium)
                        Text(tr(R.string.owner_confirmation_limits), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(tr(R.string.reward_ocr_info), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        HorizontalDivider()
                        InviteScanner(api,!worker) {origin=api.base;settings=false;navigation++}
                        Field(tr(R.string.relay_address),base,{base=it;message=""})
                        var testing by remember { mutableStateOf(false) }
                        OutlinedButton(enabled=!testing && base.isNotBlank(),onClick={
                            testing=true; scope.action({message=it}) {try{message=api.testConnection(base)}finally{testing=false}}
                        }) {Text(tr(R.string.test_connection))}
                        if(base!=origin) Button(enabled=!worker,onClick={
                            runCatching { api.configure(base);origin=api.base;message=tr(R.string.address_saved) }
                                .onFailure {message=tr(R.string.invalid_address)}
                        }) { Text(tr(R.string.save_address)) }
                        if(message.isNotEmpty()) Text(message)
                        val deviceId = remember(origin,navigation,settings) { api.pairedDeviceId() }
                        if (deviceId.isNotEmpty()) {
                            var video by remember { mutableStateOf(false) }
                            TextButton(onClick={video=!video}) { Text(tr(R.string.optional_video)) }
                            if (video) ShareScreenPanel(this@MainActivity,deviceId)
                        }
                        var localModel by remember { mutableStateOf(false) }
                        TextButton(onClick={localModel=!localModel}) { Text(tr(R.string.optional_api)) }
                        if (localModel) LocalApiSettings(store,step != null)
                    }
                }
            }
        }
        handleUpdateIntent(intent)
    }
    private fun handleUpdateIntent(intent: Intent?) {
        if (intent?.getStringExtra(AppUpdater.EXTRA) == "install") {
            intent.removeExtra(AppUpdater.EXTRA)
            AppUpdater.fromNotification(this)
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUpdateIntent(intent)
    }
    override fun onPause() { foreground=false; super.onPause() }
    override fun onResume() {
        super.onResume()
        AppUpdater.onActivityResumed(this)
        languageChoice = AppLanguage.choice()
        batteryExempt=getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val name = ComponentName(this,AgentAccessibilityService::class.java)
        enabled=getSystemService(AccessibilityManager::class.java).getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { ComponentName.unflattenFromString(it.id)==name }
        foreground=true
    }
}

@Composable internal fun Field(label: String, value: String, change: (String)->Unit, secret: Boolean=false) {
    OutlinedTextField(value=value,onValueChange=change,label={Text(label)},modifier=Modifier.fillMaxWidth(),singleLine=true,
        visualTransformation=if(secret) PasswordVisualTransformation() else VisualTransformation.None)
}
@Composable internal fun Section(title:String) { Text(title,style=MaterialTheme.typography.titleLarge) }
internal fun CoroutineScope.action(error: (String)->Unit, block:suspend ()->Unit) = launch {
    try { block() } catch (e: CancellationException) { throw e } catch(e:Exception) { error(e.message?.take(180) ?: tr(R.string.generic_error)) }
}
