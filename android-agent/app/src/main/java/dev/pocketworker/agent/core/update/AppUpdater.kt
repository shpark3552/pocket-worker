package dev.pocketworker.agent.core.update

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.pocketworker.agent.BuildConfig
import dev.pocketworker.agent.R
import dev.pocketworker.agent.core.network.RelayApi
import dev.pocketworker.agent.core.network.Transport
import dev.pocketworker.agent.tr
import dev.pocketworker.agent.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class AppRelease(
    val versionName: String,
    val versionCode: Int,
    val apkUrl: String,
    val sha256: String,
    val size: Long,
    val notes: String = ""
) {
    val shortName: String get() = ReleasePolicy.shortName(versionName)

    companion object {
        fun parse(raw: JSONObject?): AppRelease? {
            if (raw == null) return null
            val versionName = raw.optString("versionName").trim()
            val versionCode = raw.optInt("versionCode", 0)
            val apkUrl = raw.optString("apkUrl").trim()
            val sha256 = raw.optString("sha256").trim().lowercase()
            val size = raw.optLong("size", 0).coerceAtLeast(0)
            if (versionName.isEmpty() || versionCode <= 0) return null
            if (!ReleasePolicy.allowedUrl(apkUrl) || !ReleasePolicy.validSha256(sha256)) return null
            return AppRelease(versionName, versionCode, apkUrl, sha256, size, raw.optString("notes").take(600))
        }

        /** The release when it is newer than this build, otherwise null. */
        fun newer(raw: JSONObject?, current: Int = BuildConfig.VERSION_CODE): AppRelease? =
            parse(raw)?.takeIf { ReleasePolicy.isNewer(it.versionCode, current) }
    }
}

sealed interface UpdateState {
    object Idle : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    data class Downloading(val release: AppRelease, val downloaded: Long, val total: Long) : UpdateState {
        val percent: Int get() = if (total > 0) (downloaded.coerceAtMost(total) * 100 / total).toInt() else 0
    }
    data class Ready(val release: AppRelease) : UpdateState
    data class Failed(val release: AppRelease?, val message: String) : UpdateState
}

/**
 * One-tap updater for the fork build.
 *
 * The tablet asks its own relay for the latest GitHub release (`GET /app-release`), downloads the
 * APK from GitHub Releases, checks its size and SHA-256, and hands the file to Android's package
 * installer through a FileProvider. Android still shows its own "update" confirmation; the user
 * grants "install unknown apps" for Pocket Worker once.
 */
object AppUpdater {
    const val EXTRA = "pocketworker.update"
    private const val CHANNEL = "app-update"
    private const val NOTIFY_ID = 81
    private const val PREFS = "app-update"
    private const val CHECK_INTERVAL = 6 * 60 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder().followRedirects(true).followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
    }
    @Volatile private var awaitingPermission = false

    fun allowed(context: Context): Boolean = context.applicationContext.packageManager.canRequestPackageInstalls()

    /** One relay check. Throws on network or relay errors so a background check can skip recording it. */
    suspend fun fetch(api: RelayApi): AppRelease? {
        val origin = api.base
        if (origin.isEmpty()) return null
        val json = Transport.json(origin + "/app-release")
        return AppRelease.newer(json)
    }

    /** Runs at most once every six hours (unless [force]) and quietly ignores failures. */
    fun checkInBackground(context: Context, api: RelayApi, force: Boolean = false) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!force && System.currentTimeMillis() - prefs.getLong("checkedAt", 0L) < CHECK_INTERVAL) return
        if (_state.value is UpdateState.Downloading) return
        scope.launch {
            try {
                val release = fetch(api)
                prefs.edit().putLong("checkedAt", System.currentTimeMillis()).apply()
                if (release != null) offer(release)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* offline or an older relay: try again next time */ }
        }
    }

    private fun offer(release: AppRelease) {
        when (val current = _state.value) {
            is UpdateState.Available -> if (release.versionCode > current.release.versionCode) _state.value = UpdateState.Available(release)
            is UpdateState.Downloading, is UpdateState.Ready -> {}
            else -> _state.value = UpdateState.Available(release)
        }
    }

    /** The user tapped the update banner in the app. */
    fun start(context: Context) {
        val app = context.applicationContext
        when (val current = _state.value) {
            is UpdateState.Available -> prepare(app, current.release)
            is UpdateState.Ready -> install(app, current.release)
            is UpdateState.Failed -> current.release?.let { _state.value = UpdateState.Available(it); prepare(app, it) }
            is UpdateState.Downloading, UpdateState.Idle -> {}
        }
    }

    /** The user opened the update notification. */
    fun fromNotification(context: Context) {
        val app = context.applicationContext
        when (val current = _state.value) {
            is UpdateState.Ready -> install(app, current.release)
            is UpdateState.Available -> prepare(app, current.release)
            is UpdateState.Failed -> current.release?.let { _state.value = UpdateState.Available(it); prepare(app, it) }
            is UpdateState.Downloading, UpdateState.Idle -> {}
        }
    }

    /** MainActivity.onResume: continue automatically once "install unknown apps" is granted. */
    fun onActivityResumed(context: Context) {
        if (!awaitingPermission) return
        val app = context.applicationContext
        if (!allowed(app)) return
        awaitingPermission = false
        when (val current = _state.value) {
            is UpdateState.Available -> prepare(app, current.release)
            is UpdateState.Ready -> install(app, current.release)
            else -> {}
        }
    }

    /** The relay sent UPDATE_NOTIFY over the device socket. Download in the background when allowed. */
    fun acceptPush(context: Context, api: RelayApi, payload: JSONObject? = null) {
        val app = context.applicationContext
        val embedded = AppRelease.newer(payload?.optJSONObject("release"))
        if (embedded != null) { pushed(app, embedded); return }
        scope.launch {
            try {
                val release = fetch(api) ?: return@launch
                pushed(app, release)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {}
        }
    }

    private fun pushed(app: Context, release: AppRelease) {
        val current = _state.value
        if (current is UpdateState.Downloading && current.release.versionCode == release.versionCode) return
        if (current is UpdateState.Ready && current.release.versionCode == release.versionCode) { notifyReady(app, release); return }
        _state.value = UpdateState.Available(release)
        if (allowed(app)) download(app, release, openInstaller = false) else notifyReady(app, release)
    }

    private fun prepare(app: Context, release: AppRelease) {
        if (!allowed(app)) { awaitingPermission = true; openInstallSettings(app, release); return }
        val file = apkFile(app, release)
        if (file.isFile) { _state.value = UpdateState.Ready(release); install(app, release) }
        else download(app, release, openInstaller = true)
    }

    private fun openInstallSettings(app: Context, release: AppRelease) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { app.startActivity(intent) } catch (e: Exception) {
            awaitingPermission = false
            _state.value = UpdateState.Failed(release, tr(R.string.update_permission_failed))
        }
    }

    private fun apkFile(app: Context, release: AppRelease): File =
        File(File(app.filesDir, "updates"), ReleasePolicy.apkFileName(release.versionName))

    private fun download(app: Context, release: AppRelease, openInstaller: Boolean) {
        _state.value = UpdateState.Downloading(release, 0, release.size)
        scope.launch {
            try {
                val file = downloadFile(app, release) { done, total ->
                    _state.value = UpdateState.Downloading(release, done, total)
                }
                _state.value = UpdateState.Ready(release)
                // A tap in the app goes straight on to Android's update screen; a push keeps the
                // file ready and leaves the install tap to the notification or the banner.
                if (openInstaller) install(app, release) else notifyReady(app, release)
                file
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _state.value = UpdateState.Failed(release, e.message?.take(180) ?: tr(R.string.update_failed))
            }
        }
    }

    private fun downloadFile(app: Context, release: AppRelease, progress: (Long, Long) -> Unit): File {
        val dir = File(app.filesDir, "updates").apply { mkdirs() }
        val target = apkFile(app, release)
        dir.listFiles()?.filter { it.name != target.name }?.forEach { it.delete() }
        val part = File(dir, target.name + ".part")
        val request = Request.Builder().url(release.apkUrl)
            .header("User-Agent", "PocketWorker/" + BuildConfig.VERSION_NAME + " (Android)").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException(tr(R.string.update_download_error, response.code))
            val body = response.body ?: throw IllegalStateException(tr(R.string.update_download_error, response.code))
            val total = body.contentLength().takeIf { it > 0 } ?: release.size
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            var reported = 0L
            try {
                body.byteStream().use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            done += read
                            if (done - reported >= 512 * 1024) { reported = done; progress(done, total) }
                        }
                    }
                }
                progress(done, total)
                if (release.size > 0 && done != release.size) throw IllegalStateException(tr(R.string.update_size_mismatch))
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                if (release.sha256.isNotEmpty() && !sha.equals(release.sha256, ignoreCase = true)) {
                    throw IllegalStateException(tr(R.string.update_hash_mismatch))
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) throw IllegalStateException(tr(R.string.update_failed))
                return target
            } catch (e: Exception) {
                part.delete()
                throw e
            }
        }
    }

    private fun install(app: Context, release: AppRelease) {
        if (!allowed(app)) { awaitingPermission = true; openInstallSettings(app, release); return }
        val file = apkFile(app, release)
        if (!file.isFile) { download(app, release, openInstaller = true); return }
        try {
            val uri = FileProvider.getUriForFile(app, app.packageName + ".updates", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
            runCatching { app.getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID) }
        } catch (e: Exception) {
            _state.value = UpdateState.Failed(release, e.message?.take(180) ?: tr(R.string.update_install_error))
        }
    }

    private fun notifyReady(app: Context, release: AppRelease) {
        try {
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, tr(R.string.update_channel), NotificationManager.IMPORTANCE_HIGH))
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open = PendingIntent.getActivity(app, 83, Intent(app, MainActivity::class.java)
                .putExtra(EXTRA, "install").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
            val text = tr(if (allowed(app)) R.string.update_notification_install else R.string.update_notification_open)
            val notification = Notification.Builder(app, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(tr(R.string.update_notification_title, release.shortName))
                .setContentText(text).setAutoCancel(true).setContentIntent(open).build()
            manager.notify(NOTIFY_ID, notification)
        } catch (_: Exception) { /* notifications may be denied; the in-app banner remains */ }
    }
}
