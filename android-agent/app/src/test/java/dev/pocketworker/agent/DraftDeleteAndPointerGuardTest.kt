package dev.pocketworker.agent

import dev.pocketworker.agent.core.accessibility.BLOG_APP_PACKAGE
import dev.pocketworker.agent.core.accessibility.ControlRisk
import dev.pocketworker.agent.core.accessibility.buttonRisk
import dev.pocketworker.agent.core.accessibility.draftDeleteEvidence
import dev.pocketworker.agent.core.accessibility.guardedTapRisk
import dev.pocketworker.agent.core.accessibility.isDraftDeleteLabel
import dev.pocketworker.agent.core.accessibility.isDraftDeleteScreen
import dev.pocketworker.agent.core.accessibility.isPublishLabel
import dev.pocketworker.agent.core.accessibility.layoutOnlyContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftDeleteAndPointerGuardTest {
    private fun draftRows(count: Int): List<String> = (1..count).map { i ->
        "초안 ${i}번째 제목 스끼다시 14접시 고성 봉포회가 모둠회 2026.12.27 10:39 작성중"
    }

    @Test fun theDraftListBottomBarIsFoundEvenWhenTheSummaryStoppedAt240Nodes() {
        // What the summary-based check used to see on the phone: a node summary cut at 240 entries,
        // so the bottom bar (선택 삭제) was never in the list.
        val summary = listOf("임시 저장된 글 9", "편집", "완료") + draftRows(8)
        assertFalse(isDraftDeleteScreen(BLOG_APP_PACKAGE, summary))
        assertEquals("no_delete_label", draftDeleteEvidence(BLOG_APP_PACKAGE, summary).reason)

        // The raw tree walk keeps reading labels after the summary cut and reaches the bottom bar,
        // with more than 240 labels in front of it.
        val raw = listOf("임시 저장된 글 9", "편집", "완료") + draftRows(8) + List(300) { "초안 항목 라벨 $it" } +
            listOf("전체 삭제", "선택 삭제 영역", "취소")
        assertTrue(raw.size > 240)
        assertTrue(isDraftDeleteScreen(BLOG_APP_PACKAGE, raw))
        val evidence = draftDeleteEvidence(BLOG_APP_PACKAGE, raw)
        assertTrue(evidence.allowed)
        assertEquals("ok", evidence.reason)
        assertTrue(evidence.cue)
        assertTrue(evidence.primary)
        assertTrue(evidence.texts > 240)
    }

    @Test fun theDeleteConfirmationDialogPassesWithTheSameCondition() {
        val dialog = listOf("임시 저장된 글 9", "선택한 글을 삭제하시겠습니까?", "취소", "삭제")
        assertTrue(isDraftDeleteScreen(BLOG_APP_PACKAGE, dialog))
        val confirm = listOf("임시 저장된 글 9", "삭제하시겠습니까?", "취소", "확인")
        assertTrue(isDraftDeleteScreen(BLOG_APP_PACKAGE, confirm))
        // a bare 삭제/확인 without the prompt on a draft screen is not enough
        assertFalse(isDraftDeleteScreen(BLOG_APP_PACKAGE, listOf("임시 저장된 글 9", "편집", "삭제")))
        assertFalse(isDraftDeleteScreen(BLOG_APP_PACKAGE, listOf("임시 저장된 글 9", "편집", "확인")))
        assertEquals("no_primary_or_prompt", draftDeleteEvidence(BLOG_APP_PACKAGE, listOf("임시 저장된 글 9", "삭제")).reason)
    }

    @Test fun theDraftExceptionNeedsTheBlogAppTheDraftCueAndNoPaymentWord() {
        val list = listOf("임시 저장된 글 9", "스끼다시 14접시 작성중", "편집", "선택 삭제")
        assertEquals("other_app", draftDeleteEvidence("com.nhn.android.search", list).reason)
        assertEquals("no_draft_cue", draftDeleteEvidence(BLOG_APP_PACKAGE, listOf("내 글 목록", "편집", "선택 삭제")).reason)
        assertEquals("payment_word", draftDeleteEvidence(BLOG_APP_PACKAGE, list + "구매").reason)
        assertEquals("payment_word", draftDeleteEvidence(BLOG_APP_PACKAGE, listOf("임시 저장된 글", "쿠팡 구매 후기", "선택 삭제")).reason)
        assertEquals("payment_word", draftDeleteEvidence(BLOG_APP_PACKAGE, list + "주문").reason)
        assertEquals("transaction_title", draftDeleteEvidence(BLOG_APP_PACKAGE, list + "결제").reason)
        assertEquals("transaction_title", draftDeleteEvidence(BLOG_APP_PACKAGE, list + "송금").reason)
        assertEquals("transaction_title", draftDeleteEvidence(BLOG_APP_PACKAGE, list + "이체").reason)
        assertEquals("transaction_title", draftDeleteEvidence(BLOG_APP_PACKAGE, listOf("임시 저장된 글", "포인트 사용", "선택 삭제")).reason)
        // 전체 삭제 is never part of the allowed labels
        assertFalse(isDraftDeleteLabel("전체 삭제"))
        assertEquals("no_delete_label",
            draftDeleteEvidence(BLOG_APP_PACKAGE, listOf("임시 저장된 글 9", "작성중", "전체 삭제")).reason)
    }

    @Test fun irreversibleAndMoneyGuardsStayProtectedWithTheDraftAllowance() {
        // beta.46: the guard keeps only the minimum safety line -- final money-out and account or
        // permanent delete. Ordinary 삭제/확인/포인트 사용/본인 인증 no longer block.
        val mustStayProtected = listOf("결제", "결제하기", "송금", "송금하기", "이체", "구매", "구매하기",
            "주문하기", "주문확정", "전체 삭제", "탈퇴", "영구 삭제", "계정 삭제")
        for (label in mustStayProtected) {
            for (allow in listOf(false, true)) {
                assertEquals("$label allow=$allow", ControlRisk.PROTECTED, buttonRisk(label, confirm = true, allowDraftDelete = allow))
                assertEquals("$label allow=$allow", ControlRisk.PROTECTED, buttonRisk(label, confirm = false, allowDraftDelete = allow))
            }
        }
        for (label in listOf("삭제", "삭제하기", "선택 삭제", "삭제 취소", "포인트 사용", "본인 인증", "확인")) {
            assertNull("$label", buttonRisk(label, confirm = false, allowDraftDelete = false))
        }
        // 등록/발행 are publish controls: still recognised as publish labels, never a draft-delete label,
        // and 등록 still raises the confirmation prompt even with the draft allowance on.
        for (label in listOf("등록", "발행", "게시", "올리기")) {
            assertTrue(label, isPublishLabel(label))
            assertFalse(label, isDraftDeleteLabel(label))
        }
        assertNotNull(buttonRisk("등록", confirm = true, allowDraftDelete = false))
        assertNotNull(buttonRisk("등록", confirm = true, allowDraftDelete = true))
        // 확인 is a prompt when confirm=true; the draft allowance clears it.
        for (label in listOf("확인", "확인하기")) {
            assertNotNull(label, buttonRisk(label, confirm = true, allowDraftDelete = false))
        }
        for (label in listOf("선택 삭제", "선택 삭제 영역", "삭제", "삭제하기", "확인", "확인하기")) {
            assertNull(label, buttonRisk(label, confirm = true, allowDraftDelete = true))
        }
    }

    @Test fun aLayoutOnlyContainerDoesNotBlockTheWholeNpayMenu() {
        // NAVER Npay 전체메뉴: a full-screen non-clickable View whose aggregated description lists
        // menu words such as 포인트 사용 / 송금. It only lays out its children, so tapping inside
        // it (for example 포인트 홈) must not be rejected as a protected button.
        val menuRisk = ControlRisk.PROTECTED
        assertTrue(layoutOnlyContainer(interactive = false, childCount = 12, hasClickableAncestor = false))
        assertNull(guardedTapRisk(menuRisk, interactive = false, childCount = 12, hasClickableAncestor = false))

        // a real button (clickable/checkable/input) keeps its guard
        assertEquals(menuRisk, guardedTapRisk(menuRisk, interactive = true, childCount = 3, hasClickableAncestor = false))
        // a clickable ViewGroup with no label inside a protected area keeps its guard
        assertEquals(menuRisk, guardedTapRisk(menuRisk, interactive = true, childCount = 0, hasClickableAncestor = true))
        // a text node (leaf) with a protected label keeps its guard even when it is not clickable
        assertEquals(menuRisk, guardedTapRisk(menuRisk, interactive = false, childCount = 0, hasClickableAncestor = false))
        // text that sits inside a clickable row is guarded over the row's bounds as before
        assertEquals(menuRisk, guardedTapRisk(menuRisk, interactive = false, childCount = 0, hasClickableAncestor = true))

        // amounts, prompts and readouts on real controls are untouched
        for (risk in listOf(ControlRisk.AMOUNT, ControlRisk.PROMPT, ControlRisk.READOUT, ControlRisk.OFFER)) {
            assertEquals(risk, guardedTapRisk(risk, interactive = true, childCount = 2, hasClickableAncestor = false))
            assertEquals(risk, guardedTapRisk(risk, interactive = false, childCount = 0, hasClickableAncestor = false))
        }
        // password-like input fields are interactive, so they were never layout-only
        assertFalse(layoutOnlyContainer(interactive = true, childCount = 0, hasClickableAncestor = false))
    }
}
