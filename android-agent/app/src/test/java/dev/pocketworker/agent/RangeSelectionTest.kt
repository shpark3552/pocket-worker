package dev.pocketworker.agent

import dev.pocketworker.agent.core.accessibility.RangeSelectionIo
import dev.pocketworker.agent.core.accessibility.TextMatchPlan
import dev.pocketworker.agent.core.accessibility.TextWindow
import dev.pocketworker.agent.core.accessibility.executeSelection
import dev.pocketworker.agent.core.accessibility.planPhraseSelection
import dev.pocketworker.agent.core.accessibility.planRangeSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeSelectionTest {
    private class FakeIo(
        var text: String,
        var offset: Int = 0,
        var selStart: Int = 0,
        var selEnd: Int = 0,
        val acceptSelection: Boolean = true,
        val selectThrows: Throwable? = null,
        val sampleThrows: Throwable? = null,
        var windowNull: Boolean = false,
        val windowThrows: Throwable? = null,
        val sampleNull: Boolean = false
    ) : RangeSelectionIo {
        val selections = mutableListOf<Pair<Int, Int>>()
        override fun window(): TextWindow? {
            windowThrows?.let { throw it }
            if (windowNull) return null
            return TextWindow(text, offset, selStart, selEnd)
        }
        override fun select(startAbs: Int, endAbs: Int) {
            selectThrows?.let { throw it }
            selections.add(startAbs to endAbs)
            if (acceptSelection) { selStart = startAbs - offset; selEnd = endAbs - offset }
        }
        override fun sample(): TextWindow? {
            sampleThrows?.let { throw it }
            if (sampleNull) return null
            return TextWindow(text, offset, selStart, selEnd)
        }
        override fun pause() {}
    }

    private fun ready(plan: TextMatchPlan): TextMatchPlan.Ready {
        assertTrue("expected Ready but was $plan", plan is TextMatchPlan.Ready)
        return plan as TextMatchPlan.Ready
    }

    private fun failed(plan: TextMatchPlan): TextMatchPlan.Failed {
        assertTrue("expected Failed but was $plan", plan is TextMatchPlan.Failed)
        return plan as TextMatchPlan.Failed
    }

    @Test fun aRangeInsideOneParagraphSelectsFromStartThroughEnd() {
        val text = "머리말 한눈 요약 첫 줄 · 장소 : 커피고 꼬리말"
        val plan = ready(planRangeSelection(TextWindow(text, 0, 5, 5), "한눈 요약", "커피고"))
        assertEquals(text.indexOf("한눈 요약"), plan.startAbs)
        assertEquals(text.indexOf("커피고") + "커피고".length, plan.endAbs)
        assertTrue(plan.detail.contains("lines=1"))
    }

    @Test fun aRangeCanSpanSeveralParagraphsWithAnyLineBreakStyle() {
        val unix = "한눈 요약\n· 장소 : 커피고\n· 메뉴 : 아이스 아메리카노\n끝"
        val plan = ready(planRangeSelection(TextWindow(unix, 0, 0, 0), "한눈 요약", "아이스 아메리카노"))
        assertEquals(0, plan.startAbs)
        assertEquals(unix.indexOf("아이스 아메리카노") + "아이스 아메리카노".length, plan.endAbs)
        assertTrue(plan.detail.contains("lines=3"))

        val windows = "한눈 요약\r\n· 장소 : 커피고\r\n· 메뉴 : 아이스 아메리카노\r\n끝"
        val crlf = ready(planRangeSelection(TextWindow(windows, 0, 0, 0), "한눈 요약\n· 장소 : 커피고", "메뉴 : 아이스 아메리카노"))
        assertEquals(0, crlf.startAbs)
        // the range ends after the last character of the phrase, before the CRLF that follows it
        assertEquals(windows.indexOf("아이스 아메리카노") + "아이스 아메리카노".length, crlf.endAbs)

        val unicode = "한눈 요약\u2028· 장소 : 커피고\u2028· 메뉴 : 아이스 아메리카노\u2028끝"
        val sep = ready(planRangeSelection(TextWindow(unicode, 0, 0, 0), "한눈 요약", "아이스 아메리카노"))
        assertEquals(0, sep.startAbs)
        assertEquals(unicode.indexOf("아이스 아메리카노") + "아이스 아메리카노".length, sep.endAbs)
        assertTrue(sep.detail.contains("lines=3"))
    }

    @Test fun offsetsAreAbsoluteInsideAShortSurroundingWindow() {
        // getSurroundingText(4000, 4000) only returns the text near the cursor, with an offset.
        val window = "· 장소 : 커피고\n· 메뉴 : 아메리카노"
        val plan = ready(planRangeSelection(TextWindow(window, 1200, 5, 5), "장소 : 커피고", "메뉴 : 아메리카노"))
        assertEquals(1200 + window.indexOf("장소 : 커피고"), plan.startAbs)
        assertEquals(1200 + window.indexOf("아메리카노") + "아메리카노".length, plan.endAbs)
    }

    @Test fun missingReversedAndEmptyPhrasesFailWithTheirOwnReason() {
        val text = "한눈 요약\n· 장소 : 커피고\n· 메뉴 : 아메리카노"
        val window = TextWindow(text, 0, 0, 0)
        assertEquals("from_not_found", failed(planRangeSelection(window, "없는 문구", "아메리카노")).reason)
        assertEquals("to_not_found", failed(planRangeSelection(window, "한눈 요약", "없는 문구")).reason)
        assertEquals("to_before_from", failed(planRangeSelection(window, "메뉴 : 아메리카노", "한눈 요약")).reason)
        assertEquals("phrase_empty", failed(planRangeSelection(window, "   ", "아메리카노")).reason)
        assertTrue(failed(planRangeSelection(window, "한눈 요약", "없는 문구")).detail.contains("window=${text.length}"))

        // a window that is too short (the phrase sits outside of the sampled text)
        val shortWindow = TextWindow("· 메뉴 : 아메리카노", 900, 0, 0)
        assertEquals("from_not_found", failed(planRangeSelection(shortWindow, "한눈 요약", "아메리카노")).reason)
        assertEquals("phrase_not_found", failed(planPhraseSelection(shortWindow, "한눈 요약")).reason)
    }

    @Test fun theOccurrenceClosestToTheCaretWins() {
        val text = "메뉴\nA구간 시작\n끝1\nA구간 시작\n끝2"
        val caretNearSecond = text.indexOf("끝2")
        val plan = ready(planRangeSelection(TextWindow(text, 0, caretNearSecond, caretNearSecond), "A구간 시작", "끝"))
        assertEquals(text.lastIndexOf("A구간 시작"), plan.startAbs)
        assertEquals(text.indexOf("끝2") + 1, plan.endAbs)
        // without a caret the first complete pair is used
        val first = ready(planRangeSelection(TextWindow(text, 0, 0, 0), "A구간 시작", "끝"))
        assertEquals(text.indexOf("A구간 시작"), first.startAbs)
    }

    @Test fun theSamePhraseForStartAndEndSelectsJustThatPhrase() {
        val text = "앞 한눈 요약 뒤"
        val plan = ready(planRangeSelection(TextWindow(text, 0, 0, 0), "한눈 요약", "한눈 요약"))
        assertEquals(text.indexOf("한눈 요약"), plan.startAbs)
        assertEquals(text.indexOf("한눈 요약") + "한눈 요약".length, plan.endAbs)
    }

    @Test fun aPhraseSelectionMatchesAcrossLineBreaksForSelectTextToo() {
        val text = "한눈 요약\r\n· 장소 : 커피고\r\n· 메뉴 : 아메리카노"
        val find = "한눈 요약\n· 장소 : 커피고"
        val plan = ready(planPhraseSelection(TextWindow(text, 0, 0, 0), find))
        assertEquals(0, plan.startAbs)
        assertEquals(text.indexOf("커피고") + "커피고".length, plan.endAbs)
    }

    @Test fun aSuccessfulSelectionIsVerifiedThroughTheEditorReadBack() {
        val text = "한눈 요약\n· 장소 : 커피고\n· 메뉴 : 아메리카노"
        val io = FakeIo(text)
        val window = TextWindow(text, 0, 0, 0)
        val outcome = executeSelection(io) { planRangeSelection(it, "한눈 요약", "아이스") }
        assertFalse(outcome.ok)
        assertEquals("to_not_found", outcome.reason)

        val ok = executeSelection(io) { planRangeSelection(it, "한눈 요약", "아메리카노") }
        assertTrue(ok.reason, ok.ok)
        assertEquals("ok", ok.reason)
        assertEquals(0, ok.startAbs)
        assertEquals(text.length, ok.endAbs)
        assertEquals(0 to text.length, io.selections.first())
    }

    @Test fun aRejectedSelectionReturnsTheReasonInsteadOfThrowing() {
        val text = "한눈 요약\n· 장소 : 커피고\n· 메뉴 : 아메리카노"
        // the editor ignores the range (for example it refuses a selection over paragraph boundaries)
        val ignoring = FakeIo(text, acceptSelection = false)
        val rejected = executeSelection(ignoring, reads = 2) { planRangeSelection(it, "한눈 요약", "아메리카노") }
        assertFalse(rejected.ok)
        assertEquals("selection_not_applied", rejected.reason)
        assertTrue(rejected.detail.contains("got=0..0"))
        // the caret was left at the range end (no text change) as the last fallback
        assertEquals(text.length to text.length, ignoring.selections.last())
    }

    @Test fun editorExceptionsNeverEscape() {
        val text = "한눈 요약\n· 장소 : 커피고\n· 메뉴 : 아메리카노"
        val throwingSelect = FakeIo(text, selectThrows = IllegalStateException("editor rejected"))
        val selectFailed = executeSelection(throwingSelect) { planRangeSelection(it, "한눈 요약", "아메리카노") }
        assertFalse(selectFailed.ok)
        assertEquals("select_exception:IllegalStateException", selectFailed.reason)

        val throwingSample = FakeIo(text, sampleThrows = SecurityException("denied"))
        val sampleFailed = executeSelection(throwingSample) { planRangeSelection(it, "한눈 요약", "아메리카노") }
        assertFalse(sampleFailed.ok)
        assertEquals("sample_exception:SecurityException", sampleFailed.reason)

        val throwingWindow = FakeIo(text, windowThrows = IndexOutOfBoundsException("bad index"))
        assertEquals("window_exception:IndexOutOfBoundsException",
            executeSelection(throwingWindow) { planRangeSelection(it, "한눈 요약", "아메리카노") }.reason)

        val noWindow = FakeIo(text, windowNull = true)
        assertEquals("window_unavailable", executeSelection(noWindow) { planRangeSelection(it, "한눈 요약", "아메리카노") }.reason)

        val noSample = FakeIo(text, sampleNull = true)
        val unavailable = executeSelection(noSample, reads = 2) { planRangeSelection(it, "한눈 요약", "아메리카노") }
        assertFalse(unavailable.ok)
        assertEquals("sample_unavailable", unavailable.reason)
    }

    @Test fun anInvalidReadBackWindowIsTreatedAsUnavailable() {
        // selection indexes outside the returned text (a broken editor answer) must not crash.
        val io = FakeIo("short", selStart = 99, selEnd = 120, acceptSelection = false)
        val outcome = executeSelection(io, reads = 1) { TextMatchPlan.Ready(0, 4, "forced") }
        assertFalse(outcome.ok)
        assertEquals("sample_unavailable", outcome.reason)
    }
}
