package dev.pocketworker.agent.core.accessibility

/** A snapshot of editor text around the selection, without any Android type (unit-testable). */
internal data class TextWindow(val text: String, val offset: Int, val selectionStart: Int, val selectionEnd: Int) {
    val caretAbs: Int?
        get() = if (offset >= 0 && selectionStart in 0..text.length && selectionEnd in 0..text.length) offset + selectionEnd else null
    val selectionAbsStart: Int get() = offset + minOf(selectionStart, selectionEnd)
    val selectionAbsEnd: Int get() = offset + maxOf(selectionStart, selectionEnd)
    val valid: Boolean get() = offset >= 0 && selectionStart in 0..text.length && selectionEnd in 0..text.length
}

internal sealed class TextMatchPlan {
    data class Ready(val startAbs: Int, val endAbs: Int, val detail: String) : TextMatchPlan()
    data class Failed(val reason: String, val detail: String) : TextMatchPlan()
}

internal data class RangeOutcome(
    val ok: Boolean, val startAbs: Int, val endAbs: Int, val reason: String, val detail: String, val reads: Int
)

/** The blocking editor calls a selection needs; the real one talks to the keyboard connection. */
internal interface RangeSelectionIo {
    fun window(): TextWindow?
    fun select(startAbs: Int, endAbs: Int)
    fun sample(): TextWindow?
    fun pause() {}
}

private fun isLineBreak(c: Char) = c == '\n' || c == '\r' || c == '\u2028' || c == '\u2029' || c == '\u000B' || c == '\u000C' || c == '\u0085'

/**
 * Text with every line separator folded to '\n' (CRLF counts once), plus the original index range
 * of every folded character. The blog editor stores line breaks in its own way (\\n, \\r\\n or
 * U+2028), so a phrase typed with ordinary line breaks still has to match.
 */
private class FoldedText(source: String) {
    val text: String
    private val starts: IntArray
    private val ends: IntArray

    init {
        val out = StringBuilder(source.length)
        val s = ArrayList<Int>(source.length)
        val e = ArrayList<Int>(source.length)
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                c == '\r' && i + 1 < source.length && source[i + 1] == '\n' -> { out.append('\n'); s.add(i); e.add(i + 2); i += 2 }
                isLineBreak(c) -> { out.append('\n'); s.add(i); e.add(i + 1); i++ }
                else -> { out.append(c); s.add(i); e.add(i + 1); i++ }
            }
        }
        text = out.toString()
        starts = s.toIntArray()
        ends = e.toIntArray()
    }

    fun originalStart(index: Int) = starts[index]
    fun originalEnd(indexExclusive: Int) = ends[indexExclusive - 1]
}

private fun foldPhrase(value: String): String {
    val trimmed = value.trim()
    val folded = FoldedText(trimmed).text
    return folded
}

internal fun rangeDetail(window: TextWindow?, from: String, to: String): String =
    "window=${window?.text?.length ?: -1},offset=${window?.offset ?: -1},caret=${window?.caretAbs ?: -1}," +
        "sel=${window?.selectionStart ?: -1}..${window?.selectionEnd ?: -1},fromLen=${from.length},toLen=${to.length}"

private fun occurrences(haystack: String, needle: String): List<Int> {
    if (needle.isEmpty() || needle.length > haystack.length) return emptyList()
    val out = ArrayList<Int>()
    var at = haystack.indexOf(needle)
    while (at >= 0) {
        out.add(at)
        at = haystack.indexOf(needle, at + 1)
    }
    return out
}

private fun pickNearest(candidates: List<Int>, caretIndex: Int?): Int =
    if (caretIndex == null) candidates.first()
    else candidates.minWithOrNull(compareBy<Int> { kotlin.math.abs(it - caretIndex) }.thenBy { it }) ?: candidates.first()

/** Full folded-index -> absolute range for one candidate start of [fromFolded]. */
private fun spanFrom(folded: FoldedText, fromStart: Int, fromLen: Int, toFolded: String, offset: Int, samePhrase: Boolean): Pair<Int, Int>? {
    val fromOrigStart = folded.originalStart(fromStart)
    val fromOrigEnd = folded.originalEnd(fromStart + fromLen)
    if (samePhrase || toFolded.isEmpty()) return (offset + fromOrigStart) to (offset + fromOrigEnd)
    val searchFrom = fromStart + fromLen
    if (searchFrom > folded.text.length) return null
    val endAt = folded.text.indexOf(toFolded, searchFrom)
    if (endAt < 0) return null
    val toOrigEnd = folded.originalEnd(endAt + toFolded.length)
    return (offset + fromOrigStart) to (offset + toOrigEnd)
}

/** Finds one phrase in the window (nearest to the caret) for SELECT_TEXT. */
internal fun planPhraseSelection(window: TextWindow, find: String): TextMatchPlan {
    val detail = rangeDetail(window, find, find)
    if (!window.valid) return TextMatchPlan.Failed("window_invalid", detail)
    val folded = FoldedText(window.text)
    val needle = foldPhrase(find)
    if (needle.isEmpty()) return TextMatchPlan.Failed("phrase_empty", detail)
    val all = occurrences(folded.text, needle)
    if (all.isEmpty()) return TextMatchPlan.Failed("phrase_not_found", detail)
    val caretIndex = window.caretAbs?.let { (it - window.offset).coerceIn(0, folded.text.length) }
    val start = pickNearest(all, caretIndex)
    val startAbs = window.offset + folded.originalStart(start)
    val endAbs = window.offset + folded.originalEnd(start + needle.length)
    return TextMatchPlan.Ready(startAbs, endAbs, detail + ",found=${all.size},at=${startAbs - window.offset}")
}

/**
 * Finds everything from [from] through [to] (inclusive) in the sampled window. The occurrence of
 * [from] closest to the caret that still has a [to] after it wins; without a caret the first one is
 * used. A reversed pair (to before from) and missing phrases fail with their own reason code.
 */
internal fun planRangeSelection(window: TextWindow, from: String, to: String): TextMatchPlan {
    val detail = rangeDetail(window, from, to)
    if (!window.valid) return TextMatchPlan.Failed("window_invalid", detail)
    val folded = FoldedText(window.text)
    val fromFolded = foldPhrase(from)
    val toFolded = foldPhrase(to)
    if (fromFolded.isEmpty() || toFolded.isEmpty()) return TextMatchPlan.Failed("phrase_empty", detail)
    val starts = occurrences(folded.text, fromFolded)
    if (starts.isEmpty()) return TextMatchPlan.Failed("from_not_found", detail)
    val caretIndex = window.caretAbs?.let { (it - window.offset).coerceIn(0, folded.text.length) }
    val toStarts = occurrences(folded.text, toFolded)
    val samePhrase = fromFolded == toFolded
    val toEndsBeforeFrom = !samePhrase && toStarts.any { it + toFolded.length <= starts.first() } && starts.none { s ->
        folded.text.indexOf(toFolded, s + fromFolded.length) >= 0
    }
    val valid = ArrayList<Pair<Int, Pair<Int, Int>>>()
    for (s in starts) {
        val span = spanFrom(folded, s, fromFolded.length, toFolded, window.offset, samePhrase) ?: continue
        if (span.second <= span.first) continue
        valid.add(s to span)
    }
    if (valid.isEmpty()) {
        val reason = when {
            toStarts.isEmpty() -> "to_not_found"
            toEndsBeforeFrom -> "to_before_from"
            else -> "to_after_from_not_found"
        }
        return TextMatchPlan.Failed(reason, detail + ",fromCount=${starts.size},toCount=${toStarts.size}")
    }
    val chosen = if (caretIndex == null) valid.first()
    else valid.minWithOrNull(compareBy<Pair<Int, Pair<Int, Int>>> { kotlin.math.abs(it.first - caretIndex) }.thenBy { it.first }) ?: valid.first()
    val (startAbs, endAbs) = chosen.second
    if (endAbs <= startAbs) return TextMatchPlan.Failed("empty_range", detail)
    val endIndex = if (samePhrase) chosen.first + fromFolded.length else folded.text.indexOf(toFolded, chosen.first + fromFolded.length) + toFolded.length
    val lines = folded.text.substring(chosen.first, endIndex).count { it == '\n' } + 1
    return TextMatchPlan.Ready(startAbs, endAbs, detail + ",fromAt=${chosen.first},span=${endAbs - startAbs},lines=$lines")
}

/** The same plan against one editor node's full text (offsets from the start of that text). */
internal fun planRangeSelectionInText(text: String, from: String, to: String): TextMatchPlan =
    planRangeSelection(TextWindow(text, 0, 0, 0), from, to)

/**
 * Runs one selection on [io] and verifies the editor reported exactly that range back. Every call
 * into the editor is guarded: a rejected selection, a missing window or an exception of the app
 * never escapes as a crash; it comes back as a reason code and the text stays unchanged.
 */
internal fun executeSelection(io: RangeSelectionIo, reads: Int = 6, plan: (TextWindow) -> TextMatchPlan): RangeOutcome {
    val window = try { io.window() } catch (t: Throwable) { return RangeOutcome(false, -1, -1, "window_exception:" + t.javaClass.simpleName, "", 0) }
        ?: return RangeOutcome(false, -1, -1, "window_unavailable", "", 0)
    return when (val planned = plan(window)) {
        is TextMatchPlan.Failed -> RangeOutcome(false, -1, -1, planned.reason, planned.detail, 0)
        is TextMatchPlan.Ready -> executePlan(io, planned, reads)
    }
}

internal fun executePlan(io: RangeSelectionIo, plan: TextMatchPlan.Ready, reads: Int = 6): RangeOutcome {
    val detail = plan.detail + ",want=${plan.startAbs}..${plan.endAbs}"
    try {
        io.select(plan.startAbs, plan.endAbs)
    } catch (t: Throwable) {
        return RangeOutcome(false, plan.startAbs, plan.endAbs, "select_exception:" + t.javaClass.simpleName, detail, 0)
    }
    var lastReason = "selection_not_applied"
    var lastDetail = detail
    for (i in 1..reads) {
        try { io.pause() } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
        val sample = try { io.sample() } catch (t: Throwable) {
            return RangeOutcome(false, plan.startAbs, plan.endAbs, "sample_exception:" + t.javaClass.simpleName, detail, i)
        }
        if (sample == null || !sample.valid) { lastReason = "sample_unavailable"; continue }
        val start = sample.selectionAbsStart
        val end = sample.selectionAbsEnd
        if (start == plan.startAbs && end == plan.endAbs) return RangeOutcome(true, plan.startAbs, plan.endAbs, "ok", detail, i)
        lastReason = "selection_not_applied"
        lastDetail = "$detail,got=$start..$end,window=${sample.text.length},offset=${sample.offset}"
    }
    // Leave the caret at the end of the requested range (no text changes) so the next attempt
    // works from a known place, then report exactly what the editor answered.
    runCatching { io.select(plan.endAbs, plan.endAbs) }
    return RangeOutcome(false, plan.startAbs, plan.endAbs, lastReason, lastDetail, reads)
}
