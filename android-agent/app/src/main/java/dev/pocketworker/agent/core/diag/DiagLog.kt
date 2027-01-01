package dev.pocketworker.agent.core.diag

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Bounded ring of the newest entries (oldest dropped first). Pure Kotlin, unit-tested. */
internal class DiagRing(private val limit: Int = 50) {
    private val entries = ArrayDeque<String>()
    fun add(entry: String): String? {
        entries.addLast(entry)
        return if (entries.size > limit) entries.removeFirst() else null
    }
    fun toList(): List<String> = entries.toList()
    fun size(): Int = entries.size
    fun load(items: List<String>) {
        entries.clear()
        items.takeLast(limit).forEach { entries.addLast(it) }
    }
}

/**
 * The last 50 what-happened records of the worker (observed screens, action durations, IPC
 * timeouts, selection results, draft-delete decision evidence and WebSocket close reasons),
 * readable by the owner through the relay endpoint /v1/diag-log.
 *
 * Only short, non-secret facts are stored: event names, durations, counts, node paths, reason
 * codes and exception class names. Text typed by the user, passwords, card numbers, account
 * numbers and post content never go in; digits inside stored strings are replaced with '#'.
 */
object DiagLog {
    const val LIMIT = 50
    private const val MAX_VALUE = 96
    // Characters: the relay socket accepts 24,576 UTF-8 bytes per frame, and a Korean character
    // takes three bytes, so the entry list stays under 6,000 characters.
    private const val MAX_FRAME = 6_000

    private val SAFE_KEYS = setOf(
        "at", "event", "ms", "step", "type", "ok", "result", "reason", "code", "stage", "status", "close",
        "nodes", "visited", "chars", "truncated", "timedOut", "web", "hard", "pkg", "label", "draft", "draftReason",
        "listCue", "primary", "prompt", "payment", "texts", "fromLen", "toLen", "startAbs", "endAbs", "windowLen",
        "caret", "attempts", "exc", "msg", "src", "bounds", "risk", "live", "layoutOnly", "allowed", "count",
        "before", "after", "version", "reads", "fromCount", "toCount", "pkgCount",
        // beta.49: window list of an observation that had no readable root (w0..w7), the sensitive
        // guard's decision (why / hit / cls / rid / flags / depth / win) and the adopted picker.
        "w0", "w1", "w2", "w3", "w4", "w5", "w6", "w7",
        "why", "hit", "cls", "rid", "flags", "depth", "win"
    )
    private val ring = DiagRing(LIMIT)
    private val lock = Any()
    private val version = AtomicLong(0)
    private val sentVersion = AtomicLong(-1)
    @Volatile private var file: File? = null
    @Volatile var sender: ((String) -> Boolean)? = null
    @Volatile private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            initialized = true
            try {
                val f = File(context.applicationContext.filesDir, "diag-log.jsonl")
                file = f
                if (f.exists()) {
                    val lines = runCatching { f.readLines() }.getOrDefault(emptyList()).filter { it.isNotBlank() }
                    ring.load(lines.takeLast(LIMIT))
                    if (lines.size > LIMIT * 2) runCatching { f.writeText(ring.toList().joinToString("\n") + "\n") }
                }
            } catch (_: Throwable) { }
        }
    }

    /** Records one event. Only whitelisted keys and short, digit-masked scalar values are kept. */
    fun record(event: String, vararg fields: Pair<String, Any?>) {
        val entry = JSONObject()
        runCatching {
            entry.put("at", System.currentTimeMillis())
            entry.put("event", clean(event))
            for ((key, value) in fields) {
                if (key !in SAFE_KEYS) continue
                when (value) {
                    null -> {}
                    is Boolean -> entry.put(key, value)
                    is Int -> entry.put(key, value)
                    is Long -> entry.put(key, value)
                    is Number -> entry.put(key, value.toLong())
                    else -> entry.put(key, clean(value.toString()))
                }
            }
        }
        val text = entry.toString()
        val dropped: String?
        synchronized(lock) {
            dropped = ring.add(text)
            runCatching { file?.appendText(text + "\n") }
            if (dropped != null) runCatching {
                val f = file ?: return@runCatching
                if (f.length() > 48_000) f.writeText(ring.toList().joinToString("\n") + "\n")
            }
        }
        version.incrementAndGet()
    }

    fun snapshot(): List<String> = synchronized(lock) { ring.toList() }

    fun currentVersion(): Long = version.get()

    /** Sends the newest entries when anything was recorded since the last send. */
    fun flushIfChanged(): Boolean {
        val frame = frameIfChanged() ?: return false
        val send = sender ?: return false
        return runCatching { send(frame) }.getOrDefault(false)
    }

    fun flushNow() {
        sentVersion.set(-1)
        flushIfChanged()
    }

    /** The frame the phone sends over its device socket; null when there is nothing new to send. */
    fun frameIfChanged(): String? {
        val now = version.get()
        if (now == sentVersion.get()) return null
        val frame = frame() ?: return null
        sentVersion.set(now)
        return frame
    }

    fun frame(): String? {
        val items = snapshot()
        if (items.isEmpty()) return null
        val array = JSONArray()
        var size = 64
        for (line in items.asReversed()) {
            if (size + line.length > MAX_FRAME && array.length() > 0) break
            runCatching { array.put(JSONObject(line)) }
            size += line.length + 1
        }
        val list = JSONArray()
        for (i in 0 until array.length()) list.put(array.get(array.length() - 1 - i))
        return JSONObject().put("type", "DIAG_LOG").put("entries", list).toString()
    }

    private val controlChars = Regex("[\u0000-\u001f\u007f]")
    // Card / account / phone-like digit runs (10+ digits, possibly separated) and explicit secrets.
    private val longDigits = Regex("""\d(?:[\d -]?\d){9,}""")
    private val secretish = Regex("""(?i)(password|passwd|비밀번호|비밀 번호|카드\s*번호|계좌\s*번호|card number|account number)[:\s]*\S+""")

    private fun clean(value: String): String {
        val noControl = value.replace(controlChars, " ")
        val masked = noControl.replace(secretish, "[…]").replace(longDigits, "#")
        return masked.trim().take(MAX_VALUE)
    }
}
