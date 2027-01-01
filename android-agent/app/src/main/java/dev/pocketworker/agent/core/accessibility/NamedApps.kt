package dev.pocketworker.agent.core.accessibility

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import java.text.Normalizer
import java.util.Locale

internal object NamedApps {
    val aliases = mapOf(
        "com.nhn.android.search" to listOf("네이버", "Naver"),
        "com.nhn.android.blog" to listOf("네이버 블로그", "Naver Blog"),
        "com.coupang.mobile" to listOf("쿠팡", "Coupang"),
        "com.kakao.talk" to listOf("카카오톡", "카톡", "KakaoTalk", "Kakao Talk")
    )
    // beta.48: Android's own file and photo pickers. A page's file input (for example an OGQ sticker
    // slot) hands over to one of these system screens; none of them has a launcher entry, so the
    // normal app list never contains them. A phone-operator session adds the installed ones to its
    // allowed packages so the picker screen can be read and tapped (choose a file or photo, confirm,
    // go back), and never offers them as apps to open.
    // beta.49: the Android Photo Picker that Chrome opens on the tablet is the new "사진 | 컬렉션"
    // bottom sheet (com.google.android.photopicker / com.google.android.providers.media.module on
    // Google builds, Samsung's own picker on One UI, the AOSP media provider on AOSP builds).
    // Every name the picker can carry is listed; the installed ones join a phone-operator scope.
    val pickers: Map<String, String> = linkedMapOf(
        "com.google.android.documentsui" to "파일 선택",
        "com.android.documentsui" to "파일 선택",
        "com.google.android.providers.media.module" to "사진 선택",
        "com.android.providers.media.module" to "사진 선택",
        "com.android.providers.media" to "사진 선택",
        "com.samsung.android.providers.media.module" to "사진 선택",
        "com.google.android.photopicker" to "사진 선택",
        "com.android.photopicker" to "사진 선택",
        "com.samsung.android.photopicker" to "사진 선택",
        "com.sec.android.gallery3d" to "갤러리",
        "com.samsung.android.gallery.provider" to "사진 선택"
    )
    // Packages adopted at run time (an OEM picker package this build does not name). They behave
    // like the listed pickers: observed while in front, never offered as an app to open.
    @Volatile var learned: Map<String, String> = emptyMap()
    fun isPickerPackage(pkg: String) = pkg in pickers || pkg in learned
    fun installedPickers(context: Context): Map<String, String> {
        val pm = context.packageManager
        return pickers.filterKeys { pkg -> runCatching { pm.getApplicationInfo(pkg, 0) }.isSuccess }
    }
    private val continuation = Regex("""거기[서에]?|그\s*앱|이어서|방금\s*(열|쓰|사용)|\b(there|same app|that app|continue in it)\b""", RegexOption.IGNORE_CASE)
    private val particles = listOf("에서", "으로", "로", "을", "를", "에", "앱", "열어", "켜줘", "실행")
    private val spaces = Regex("\\s+")
    private fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(spaces, " ").trim()

    private val englishOpen = Regex("""(?:please )?(?:open|launch|start) (.+?)(?: please)?""")
    private val koreanOpen = Regex("""(.+?)\s*(?:열어(?:\s*(?:줘|주세요|줄래요?))?|켜\s*(?:줘|주세요)|실행(?:해(?:\s*(?:줘|주세요))?)?)""")

    fun launchOnlyPackage(text: String, selected: Map<String, String>): String? {
        val (pkg, label) = selected.entries.singleOrNull() ?: return null
        val request = normalized(text).trimEnd('.', '!', '?').trimEnd()
        val english = englishOpen.matchEntire(request)
        val name = (english ?: koreanOpen.matchEntire(request))?.groupValues?.get(1)?.trim() ?: return null
        val names = (aliases[pkg].orEmpty() + label + pkg).map(::normalized).filter(String::isNotBlank)
        return pkg.takeIf {
            names.any { installed ->
                if (english != null) name == installed || name == "$installed app" || name == "the $installed app"
                else listOf("", "을", "를", " 앱", " 앱을", "앱", "앱을").any { suffix -> name == installed + suffix }
            }
        }
    }

    fun resolveExact(name: String, apps: Map<String, String>): String? {
        val wanted = normalized(name)
        if (wanted.isEmpty()) return null
        return apps.keys.singleOrNull { pkg ->
            !isPickerPackage(pkg) && (aliases[pkg].orEmpty() + apps.getValue(pkg) + pkg).any { normalized(it) == wanted }
        }
    }

    fun chooser(apps: Map<String,String>): List<String> {
        // a system picker (listed or adopted at run time) is never an app to open; it appears only
        // while a page's file input has handed the screen to it.
        val openable = apps.filterKeys { !isPickerPackage(it) }
        val counts = openable.flatMap { (pkg,label) -> (aliases[pkg].orEmpty() + label + pkg).map(::normalized).distinct() }
            .groupingBy { it }.eachCount()
        return openable.entries.sortedBy { it.value }.map { (pkg,label) ->
            if (label.isNotBlank() && counts[normalized(label)] == 1) label else pkg
        }.filter { it.length <= 80 }.take(24)
    }

    fun installed(context: Context, phone: Boolean = false): Map<String, String> {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val homes = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            .map { it.activityInfo.packageName }.toSet()
        val ordinaryBuiltIns = if (phone) listOf(
            Intent.CATEGORY_APP_BROWSER, Intent.CATEGORY_APP_CALCULATOR, Intent.CATEGORY_APP_CALENDAR,
            Intent.CATEGORY_APP_GALLERY, Intent.CATEGORY_APP_MAPS, Intent.CATEGORY_APP_MUSIC
        ).flatMap { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(it), 0) }
            .map { it.activityInfo.packageName }.toSet() else emptySet()
        val credentialLabel = Regex("authenticator|password manager|passwords|passkeys|인증서|인증 앱|비밀번호 관리자|패스워드|OTP", RegexOption.IGNORE_CASE)
        val privateServices = setOf("android.permission.BIND_AUTOFILL_SERVICE", "android.permission.BIND_CREDENTIAL_PROVIDER_SERVICE",
            "android.permission.BIND_INPUT_METHOD", "android.permission.BIND_ACCESSIBILITY_SERVICE", "android.permission.BIND_VPN_SERVICE")
        val sms = if (phone) android.provider.Telephony.Sms.getDefaultSmsPackage(context) else null
        val apps = pm.queryIntentActivities(launcher, 0).filter {
            val info = it.activityInfo
            info.exported && info.packageName != context.packageName && info.packageName !in homes &&
                (info.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0 || info.packageName in aliases || info.packageName in ordinaryBuiltIns)
        }.filter { item ->
            if (!phone) return@filter true
            val pkg = item.activityInfo.packageName
            if (pkg == sms || credentialLabel.containsMatchIn(item.loadLabel(pm).toString()) || credentialLabel.containsMatchIn(pkg)) return@filter false
            if (pkg in aliases) return@filter true
            val info = runCatching { pm.getPackageInfo(pkg, android.content.pm.PackageManager.GET_SERVICES or android.content.pm.PackageManager.GET_RECEIVERS) }.getOrNull()
            info != null && info.services.orEmpty().none { it.permission in privateServices } &&
                info.receivers.orEmpty().none { it.permission == "android.permission.BIND_DEVICE_ADMIN" }
        }.associate { it.activityInfo.packageName to it.loadLabel(pm).toString().take(80) }
        if (!phone) return apps
        // beta.48: the installed system file/photo pickers join a phone-operator scope only.
        val withPickers = LinkedHashMap(apps)
        for ((pkg, label) in installedPickers(context)) if (pkg !in withPickers) withPickers[pkg] = label
        return withPickers
    }

    fun match(text: String, apps: Map<String, String>, previous: String? = null): Set<String> {
        val words = normalized(text)
        data class Mention(val pkg: String, val range: IntRange)
        val mentions = mutableListOf<Mention>()
        for ((pkg, label) in apps) {
            if (isPickerPackage(pkg)) continue
            for (name in (aliases[pkg].orEmpty() + label + pkg).map(::normalized).filter(String::isNotEmpty).distinct()) {
                val pattern = Regex(Regex.escape(name).replace(" ", """\E\s*\Q"""))
                for (m in pattern.findAll(words)) {
                    val before = words.getOrNull(m.range.first - 1)
                    val after = words.substring(m.range.last + 1)
                    val suffix = after.firstOrNull()
                    if (before?.isLetterOrDigit() == true) continue
                    if (suffix?.isLetterOrDigit() == true && particles.none(after::startsWith)) continue
                    mentions += Mention(pkg, m.range)
                }
            }
        }
        val best = mentions.filter { item -> mentions.none { other ->
            other.range != item.range && other.range.first <= item.range.first && other.range.last >= item.range.last
        } }
        if (best.groupBy { it.range }.any { (_, values) -> values.map { it.pkg }.distinct().size > 1 }) return emptySet()
        val matches = best.map { it.pkg }.toSet()
        return if (matches.isEmpty() && previous in apps && continuation.containsMatchIn(words)) setOf(previous!!) else matches
    }
}
