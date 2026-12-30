package dev.pocketworker.agent

import dev.pocketworker.agent.core.accessibility.BLOG_APP_PACKAGE
import dev.pocketworker.agent.core.accessibility.ControlRisk
import dev.pocketworker.agent.core.accessibility.TextMatchPlan
import dev.pocketworker.agent.core.accessibility.buttonRisk
import dev.pocketworker.agent.core.accessibility.editDialogEvidence
import dev.pocketworker.agent.core.accessibility.isEditConfirmLabel
import dev.pocketworker.agent.core.accessibility.isInertWebText
import dev.pocketworker.agent.core.accessibility.isPublishLabel
import dev.pocketworker.agent.core.accessibility.isWebBrowserPackage
import dev.pocketworker.agent.core.accessibility.isWebContentBlock
import dev.pocketworker.agent.core.accessibility.planRangeSelectionInText
import dev.pocketworker.agent.core.accessibility.publishPanelOpen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Beta46GuardTest {
    private val longArticle = "귀여워서 갖고 다니는 붕어빵 손난로 보조배터리 후기 ".repeat(6) +
        "구매 전에 확인하세요 · 예약 없이 바로 사용 · 25,900원"

    @Test fun chromeFullPageTextBlockIsPageContentNotAProtectedButton() {
        // The Chrome desktop smart editor exposes the article as one TextView covering [0,327][2560,1498]
        // whose aggregated text contains 예약 / 확인 / 25,900원.
        assertTrue(isWebContentBlock(web = true, role = "android.widget.TextView", input = false, password = false,
            childCount = 0, labelLength = longArticle.length, boundsWidth = 2560, boundsHeight = 1171,
            windowWidth = 2560, windowHeight = 1600))
        // A clickable View container over the same page area is the page surface (cursor placement), not a button.
        assertTrue(isWebContentBlock(web = true, role = "android.view.View", input = false, password = false,
            childCount = 8, labelLength = 40, boundsWidth = 2560, boundsHeight = 1171,
            windowWidth = 2560, windowHeight = 1600))
        // A real control inside the page keeps its guard even when its text mentions a protected word.
        assertFalse(isWebContentBlock(web = true, role = "android.widget.Button", input = false, password = false,
            childCount = 0, labelLength = 20, boundsWidth = 2560, boundsHeight = 1171,
            windowWidth = 2560, windowHeight = 1600))
        assertFalse(isWebContentBlock(web = true, role = "android.widget.EditText", input = true, password = false,
            childCount = 0, labelLength = 200, boundsWidth = 2560, boundsHeight = 1171,
            windowWidth = 2560, windowHeight = 1600))
        assertFalse(isWebContentBlock(web = true, role = "android.widget.TextView", input = false, password = true,
            childCount = 0, labelLength = 200, boundsWidth = 2560, boundsHeight = 1171,
            windowWidth = 2560, windowHeight = 1600))
        // A normal small button-sized text keeps its guard.
        assertFalse(isWebContentBlock(web = true, role = "android.widget.TextView", input = false, password = false,
            childCount = 0, labelLength = longArticle.length, boundsWidth = 400, boundsHeight = 100,
            windowWidth = 2560, windowHeight = 1600))
        // A native app screen is never treated as web content.
        assertFalse(isWebContentBlock(web = false, role = "android.widget.TextView", input = false, password = false,
            childCount = 0, labelLength = 300, boundsWidth = 2560, boundsHeight = 1171,
            windowWidth = 2560, windowHeight = 1600))
        assertTrue(isWebBrowserPackage("com.android.chrome"))
        assertTrue(isWebBrowserPackage("com.sec.android.app.sbrowser"))
        assertFalse(isWebBrowserPackage(BLOG_APP_PACKAGE))
    }

    @Test fun inertWebTextIsNotAnActionButTextInAClickableRowStillIs() {
        assertTrue(isInertWebText(web = true, role = "android.widget.TextView", interactive = false,
            hasClickAction = false, hasClickableAncestor = false, input = false, password = false))
        // Text inside a clickable row/button keeps the row's guard.
        assertFalse(isInertWebText(web = true, role = "android.widget.TextView", interactive = false,
            hasClickAction = false, hasClickableAncestor = true, input = false, password = false))
        // A clickable link or ACTION_CLICK node is a control.
        assertFalse(isInertWebText(web = true, role = "android.widget.TextView", interactive = true,
            hasClickAction = false, hasClickableAncestor = false, input = false, password = false))
        assertFalse(isInertWebText(web = true, role = "android.widget.TextView", interactive = false,
            hasClickAction = true, hasClickableAncestor = false, input = false, password = false))
        // Native apps keep the old rule.
        assertFalse(isInertWebText(web = false, role = "android.widget.TextView", interactive = false,
            hasClickAction = false, hasClickableAncestor = false, input = false, password = false))
        assertFalse(isInertWebText(web = true, role = "android.widget.EditText", interactive = false,
            hasClickAction = false, hasClickableAncestor = false, input = true, password = false))
    }

    @Test fun blogAppEditDialogConfirmIsAllowedOnlyWithTheEditingCueAndNoFinalWord() {
        val tagScreen = listOf("취소", "태그 편집", "확인", "#태그 입력 (최대 30개)", "+ 추가", "#참붕어빵손난로")
        val category = listOf("카테고리", "FOOD", "REVIEW", "DAILY", "취소", "확인")
        assertTrue(isEditConfirmLabel("확인"))
        assertTrue(isEditConfirmLabel("확인하기"))
        assertFalse(isEditConfirmLabel("발행"))
        assertFalse(isEditConfirmLabel("등록"))
        val tag = editDialogEvidence(BLOG_APP_PACKAGE, tagScreen)
        assertTrue(tag.allowed)
        assertEquals("ok", tag.reason)
        assertTrue(editDialogEvidence(BLOG_APP_PACKAGE, category).allowed)
        assertEquals("other_app", editDialogEvidence("com.android.chrome", tagScreen).reason)
        assertEquals("no_edit_cue", editDialogEvidence(BLOG_APP_PACKAGE, listOf("취소", "확인")).reason)
        assertEquals("no_confirm", editDialogEvidence(BLOG_APP_PACKAGE, listOf("카테고리", "REVIEW")).reason)
        // Final, payment and delete-confirm dialogs stay blocked.
        assertEquals("unsafe_word", editDialogEvidence(BLOG_APP_PACKAGE, listOf("카테고리", "발행", "확인")).reason)
        assertEquals("unsafe_word", editDialogEvidence(BLOG_APP_PACKAGE, listOf("태그 편집", "등록", "확인")).reason)
        assertEquals("unsafe_word", editDialogEvidence(BLOG_APP_PACKAGE, listOf("카테고리", "결제", "확인")).reason)
        assertEquals("unsafe_word", editDialogEvidence(BLOG_APP_PACKAGE, listOf("태그 편집", "삭제하시겠습니까?", "확인")).reason)
        assertEquals("unsafe_word", editDialogEvidence(BLOG_APP_PACKAGE, listOf("태그 편집", "이 태그를 삭제하시겠습니까?", "확인")).reason)

        // With the editing-dialog evidence, 확인 is not a prompt; without it 확인 stays a prompt.
        assertNull(buttonRisk("확인", confirm = true, allowEditConfirm = true))
        assertNull(buttonRisk("확인하기", confirm = true, allowEditConfirm = true))
        assertEquals(ControlRisk.PROMPT, buttonRisk("확인", confirm = true, allowEditConfirm = false))
        // Other final labels are untouched by the allowance.
        for (label in listOf("등록", "결제", "송금", "주문하기", "탈퇴", "영구 삭제")) {
            assertNotNull(label, buttonRisk(label, confirm = true, allowEditConfirm = true))
        }
        // beta.46 relaxation: a plain 삭제 is no longer blocked everywhere; account/permanent delete is.
        assertNull(buttonRisk("삭제", confirm = true, allowEditConfirm = true))
        assertTrue(isPublishLabel("발행"))
        assertTrue(isPublishLabel("게시"))
        assertNotNull(buttonRisk("등록", confirm = true, allowEditConfirm = true))
        assertEquals(ControlRisk.PROTECTED, buttonRisk("결제", confirm = true, allowEditConfirm = true))
        assertEquals(ControlRisk.PROTECTED, buttonRisk("영구 삭제", confirm = true, allowEditConfirm = true))
        assertEquals(ControlRisk.PROTECTED, buttonRisk("탈퇴", confirm = true, allowEditConfirm = true))
        // Final publish is PROTECTED when the caller marks the blog/Chrome editor context.
        assertEquals(ControlRisk.PROTECTED, buttonRisk("발행", confirm = false, finalPublish = true))
        assertEquals(ControlRisk.PROTECTED, buttonRisk("등록", confirm = false, finalPublish = true))
    }

    @Test fun ordinaryWordsNoLongerBlockAndOnlyTheMinimumSafetyLineStaysProtected() {
        // Owner request 2026-12-30: 확인/예약/적용/완료/저장/선택/변경/수정 and similar ordinary words
        // must not block a button by themselves (no final-confirm prompt context here).
        for (label in listOf("확인", "확인하기", "예약", "예약하기", "적용", "적용하기", "완료", "저장", "임시저장",
            "선택", "변경", "수정", "삭제", "삭제하기", "동의", "허용", "승인", "취소")) {
            assertNull(label, buttonRisk(label, confirm = false))
        }
        for (label in listOf("결제", "결제하기", "송금", "송금하기", "이체", "출금", "구매하기", "바로구매",
            "주문하기", "주문확정", "탈퇴", "회원 탈퇴", "계정 삭제", "영구 삭제", "전체 삭제")) {
            assertEquals(label, ControlRisk.PROTECTED, buttonRisk(label, confirm = false))
        }
        // A price-only button stays an AMOUNT control; long text that merely contains a price does not.
        assertEquals(ControlRisk.AMOUNT, buttonRisk("15,000원", confirm = false))
        assertNull(buttonRisk("팩당 2495원 외갓집 부대찌개 4팩 내돈내산", confirm = false))
        assertNull(buttonRisk("3,280원에 산 블리스텍스 립밤 후기", confirm = false))
    }

    @Test fun finalPublishIsGuardedOnlyWhenThePublishPanelOrConfirmDialogIsOpen() {
        // Chrome editor with the publish panel closed: the top 발행 opens the panel, so it is not final.
        val closed = listOf("발행", "임시저장", "저장", "글꼴", "크기", "굵게", "인용구",
            "귤여워서 갖고 다니는 붕어빵 손난로 보조배터리", "버튼 구분 팁", "태그: #참붕어빵손난로")
        assertFalse(publishPanelOpen(closed))
        // Panel open (2026-12-30 publish panel screenshot labels).
        val open = closed + listOf("카테고리", "FOOD", "공개 설정", "전체공개", "이웃공개", "태그 편집",
            "발행 시간", "현재", "예약", "댓글허용", "공감허용", "발행")
        assertTrue(publishPanelOpen(open))
        // A final publish confirm dialog is always a publish context.
        assertTrue(publishPanelOpen(listOf("이 글을 발행하시겠습니까?", "취소", "확인")))
    }

    @Test fun rangeSelectionCanBePlannedAgainstOneEditorNodeText() {
        val text = "한눈 요약\n· 구성 : 본체 · 파우치\n· 크기 : 80mm\n버튼 구분 팁\n· 전원 : 길게 누르기"
        val plan = planRangeSelectionInText(text, "한눈 요약", "· 크기 : 80mm")
        assertTrue("expected Ready but was $plan", plan is TextMatchPlan.Ready)
        val ready = plan as TextMatchPlan.Ready
        assertEquals(0, ready.startAbs)
        assertEquals(text.indexOf("· 크기 : 80mm") + "· 크기 : 80mm".length, ready.endAbs)
        val missing = planRangeSelectionInText("버튼 구분 팁만 있는 블록", "한눈 요약", "· 크기 : 80mm")
        assertTrue(missing is TextMatchPlan.Failed)
        assertEquals("from_not_found", (missing as TextMatchPlan.Failed).reason)
    }
}
