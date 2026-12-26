package dev.pocketworker.agent.core.network

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import dev.pocketworker.agent.core.SecureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Receives photos pushed from the relay dashboard and saves them into the tablet gallery
 * (`Pictures/PocketWorker`), where the Naver Blog photo picker lists the newest first.
 */
internal class PhotoInbox(private val context: Context, private val store: SecureStore,
                          private val reply: (String) -> Boolean, private val log: (String) -> Unit) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS).build()

    suspend fun handle(photo: JSONObject) {
        val id = photo.optString("id")
        if (!id.matches(Regex("[0-9a-f-]{36}"))) return
        val name = photo.optString("name")
        val mime = photo.optString("mime").lowercase()
        try {
            val saved = withContext(Dispatchers.IO) { downloadAndSave(id, name, mime) }
            log("Photo saved · " + saved.second)
            reply(JSONObject().put("type", "PHOTO_STATE").put("photoId", id).put("state", "saved").toString())
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            val reason = (e.message ?: "error").take(160)
            log("Photo failed · " + reason)
            reply(JSONObject().put("type", "PHOTO_STATE").put("photoId", id).put("state", "failed").put("reason", reason).toString())
        }
    }

    private suspend fun downloadAndSave(id: String, rawName: String, mime: String): Pair<Uri, String> {
        val api = RelayApi(store)
        val origin = api.base
        require(origin.startsWith("https://")) { "relay address" }
        val token = api.access("worker", origin)
        val request = Request.Builder().url("$origin/v1/photos/$id/content")
            .header("Authorization", "Bearer " + token).build()
        val (type, bytes) = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP " + response.code)
            val kind = (response.header("Content-Type") ?: mime).substringBefore(';').trim().lowercase()
            val body = response.body ?: throw IOException("empty photo")
            if (body.contentLength() > MAX_BYTES) throw IOException("photo too large")
            kind to body.bytes()
        }
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) throw IOException("photo too large")
        if (type !in PHOTO_TYPES || !signatureMatches(type, bytes)) throw IOException("unsupported photo")
        val displayName = safeName(rawName, type)
        return writeGallery(displayName, type, bytes) to displayName
    }

    private fun writeGallery(displayName: String, mime: String, bytes: ByteArray): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PocketWorker")
            put(MediaStore.Images.Media.IS_PENDING, 1)
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException("gallery insert failed")
        try {
            resolver.openOutputStream(uri)?.use { out -> out.write(bytes) } ?: throw IOException("gallery write failed")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return uri
    }

    companion object {
        const val MAX_BYTES = 20 * 1024 * 1024
        val PHOTO_TYPES = setOf("image/jpeg", "image/png", "image/webp", "image/gif")

        fun safeName(raw: String, mime: String): String {
            val ext = when (mime) { "image/png" -> ".png"; "image/webp" -> ".webp"; "image/gif" -> ".gif"; else -> ".jpg" }
            var base = raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f\\u007f]"), "")
                .replace(Regex("\\.+$"), "").trim().take(96)
            if (base.isEmpty()) base = "photo"
            if (base.lowercase().endsWith(ext)) base = base.dropLast(ext.length).ifEmpty { "photo" }
            return base + ext
        }

        fun signatureMatches(mime: String, bytes: ByteArray): Boolean = when (mime) {
            "image/jpeg" -> bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
            "image/png" -> bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
            "image/gif" -> bytes.size > 6 && bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte()
            "image/webp" -> bytes.size > 12 && bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
                bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() && bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
            else -> false
        }
    }
}
