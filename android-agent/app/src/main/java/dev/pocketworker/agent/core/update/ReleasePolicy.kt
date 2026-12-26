package dev.pocketworker.agent.core.update

/**
 * Rules for the fork's one-tap updater. Pure Kotlin so the JVM unit tests can check them
 * without Android or the network.
 */
internal object ReleasePolicy {
    // Only APK files published on this fork's GitHub Releases are accepted for installation.
    const val APK_PREFIX = "https://github.com/shpark3552/pocket-worker/releases/download/"

    fun isNewer(candidate: Int, current: Int): Boolean = candidate > 0 && current > 0 && candidate > current

    /** "0.1.0-beta.42" -> "beta.42"; other names are shown as they are. */
    fun shortName(versionName: String): String =
        Regex("(?:alpha|beta|rc)\\.\\d+").find(versionName)?.value ?: versionName

    /** A plain file name inside the app's private updates folder. */
    fun apkFileName(versionName: String): String =
        "pocket-worker-" + versionName.replace(Regex("[^0-9A-Za-z._-]"), "_").replace("..", "_") + ".apk"

    fun allowedUrl(url: String): Boolean =
        url.startsWith(APK_PREFIX) && url.length <= 400 && !url.contains("..") &&
            url.none { it.isWhitespace() || it == '\\' || it == '?' || it == '#' }

    /** An empty value means the release did not publish a checksum; otherwise it must be a full SHA-256. */
    fun validSha256(value: String): Boolean = value.isEmpty() || value.matches(Regex("[0-9a-f]{64}"))
}
