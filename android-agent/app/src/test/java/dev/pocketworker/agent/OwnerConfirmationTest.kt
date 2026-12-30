package dev.pocketworker.agent

import dev.pocketworker.agent.core.accessibility.isRewardAction
import dev.pocketworker.agent.core.accessibility.needsOwnerForButton
import dev.pocketworker.agent.core.accessibility.protectedPane
import dev.pocketworker.agent.core.accessibility.protectedResource
import dev.pocketworker.agent.core.accessibility.buttonRisk
import dev.pocketworker.agent.core.accessibility.ControlRisk
import dev.pocketworker.agent.core.accessibility.verifiedRewardRow
import dev.pocketworker.agent.core.accessibility.ordinaryNavigation
import dev.pocketworker.agent.core.accessibility.canCheckRewardPrompt
import dev.pocketworker.agent.core.accessibility.hidePopup
import dev.pocketworker.agent.core.accessibility.offerWarning
import dev.pocketworker.agent.core.accessibility.isExecutionButton
import dev.pocketworker.agent.core.accessibility.isBlogContentLabel
import dev.pocketworker.agent.core.accessibility.isBlogContentScreen
import dev.pocketworker.agent.core.accessibility.BLOG_APP_PACKAGE
import dev.pocketworker.agent.core.accessibility.isDraftDeleteLabel
import dev.pocketworker.agent.core.accessibility.isDraftDeleteScreen
import org.junit.Assert.*
import org.junit.Test

class OwnerConfirmationTest {
    @Test fun aPromotionIsNotAPurchaseOrAFreeCredit() {
        val ad = "네스프레소 / 버쥬으 업 구매하면 / 혜택보기"
        // beta.46: OFFER/READOUT tap guards were removed; the promotion is simply not a reward.
        assertNull(buttonRisk(ad,true))
        assertFalse(isRewardAction(ad))
        assertFalse(verifiedRewardRow(ad+" 15원",emptyList(),true))
        assertNull(buttonRisk("구매하고 15원 받기",true))
        assertNull(buttonRisk("구매하면 15원 혜택보기",true))
        assertTrue(offerWarning("보험 구매하면 혜택보기"))
        for (action in listOf("구매하기","바로 구매","결제","송금")) {
            val label = "$action 구매하면 혜택보기"
            assertFalse(offerWarning(label))
            assertEquals(label,ControlRisk.PROTECTED,buttonRisk(label,true))
        }
        for (action in listOf("개인 정보 입력","본인 인증","로그인","회원 가입","약관 동의")) {
            val label = "$action 구매하면 혜택보기"
            assertFalse(offerWarning(label))
            assertNull(label, buttonRisk(label,true))
        }
    }

    @Test fun promptRequiresClearCouponEvidenceInTheSameCard() {
        assertTrue(verifiedRewardRow("쿠폰\n15 원",listOf("확인"),true,true))
        assertTrue(verifiedRewardRow("15원",listOf("쿠폰","확인"),true,true))
        for (text in listOf("15원", "클릭 15원", "쿠폰 15원 가입","쿠폰 15원 구매","쿠폰 15원 50원")) {
            assertFalse(text,verifiedRewardRow(text,listOf("확인"),true,true))
        }
        assertFalse(verifiedRewardRow("쿠폰 15원",listOf("확인"),false,true))
        assertFalse(canCheckRewardPrompt("신청"))
        assertTrue(canCheckRewardPrompt("확인하기"))
    }

    @Test fun coinBadgeAndActionMustAgreeInTheSameBenefitRow() {
        for (action in listOf("혜택보기","보러가기","클릭","확인하기")) {
            val row = "[~54%]올해 마지막 먹기 / $action"
            assertTrue(row, verifiedRewardRow(row,listOf("코인 15원",action),true,action=="확인하기"))
            assertTrue(verifiedRewardRow("코인 15 원\n$row",listOf(action),true))
        }
        val notice = "알림받기 추가 혜택 / 확인하기"
        assertTrue(verifiedRewardRow(notice,listOf("코인 15원","확인하기"),true,true))
        assertTrue(verifiedRewardRow("코인 15원",listOf("알림받기 추가 혜택","확인하기"),true,true))
        for (bad in listOf("결제","알림받기","약관 동의","신청","가입","구독","보험","코인 25원","구매")) {
            assertFalse(bad,verifiedRewardRow(notice,listOf("코인 15원",bad),true,true))
        }
        assertFalse(verifiedRewardRow(notice,emptyList(),true,true))
        assertFalse(verifiedRewardRow("알림받기 15원 확인하기",emptyList(),true,true))
        assertFalse(verifiedRewardRow("상품 30 혜택보기",listOf("코인 15원"),true))
        assertFalse(verifiedRewardRow(notice,listOf("코인 15원"),false,true))
        assertFalse(verifiedRewardRow("확인",listOf("코인 15원"),true,true))
    }

    @Test fun aDetailsPromptNeedsItsOwnSmallRewardRegardlessOfHeadlineNumbers() {
        val headline = "N페이 최대 1.5만원 / 확인하기"
        val notice = "알림받기 추가 혜택 / 확인하기"
        for (row in listOf(headline,notice)) {
            for (credit in listOf(1,15,100)) {
                assertTrue(verifiedRewardRow(row,listOf("코인 $credit 원"),true,true))
                assertTrue(verifiedRewardRow("$row\n$credit 원",listOf("확인하기"),true,true))
                assertTrue(verifiedRewardRow("$row\n$credit",listOf("코인 $credit 원"),true,true))
            }
            for (extra in listOf("0원","101원","150원","15원 25원","15원 송금","15원 알림받기","15원 가입","15원 결제")) {
                assertFalse(extra,verifiedRewardRow(row,listOf(extra),true,true))
            }
            assertFalse(verifiedRewardRow(row,listOf("확인하기"),true,true))
            assertFalse(verifiedRewardRow("$row 25",listOf("코인 15원"),true,true))
            assertFalse(verifiedRewardRow("$row 30원",listOf("코인 15원"),true,true))
            assertFalse(verifiedRewardRow(row,listOf("코인 15원"),false,true))
        }
        assertTrue(verifiedRewardRow("N 15원",listOf("확인하기"),true,true))
        assertFalse(verifiedRewardRow("15원",listOf("확인하기"),true,true))
        assertFalse(verifiedRewardRow("N페이 최대 1.5만원 / 신청하기",listOf("코인 15원"),true,true))
    }

    @Test fun payBrandCannotClearAnOrdinaryPaymentButton() {
        // Final money-out controls stay PROTECTED.
        for (label in listOf("N Pay 결제", "N Pay 15원 송금", "Pay"))
            assertEquals(label,ControlRisk.PROTECTED,buttonRisk(label,false))
        // beta.46: plain N Pay/consent/identity words without a final money action are no longer blocked.
        for (label in listOf("N Pay","N Pay 구매 쿠폰 15원","N Pay 보험 보러가기",
            "N Pay 쿠폰 15원 본인 인증","N Pay 쿠폰 15원 개인정보","N Pay 쿠폰","N Pay 15원 보러가기"))
            assertNull(label,buttonRisk(label,true))
    }

    @Test fun rewardsOnCouponAndVisitCardsNeedOneSmallCreditAndNoCommitment() {
        for (label in listOf("쿠폰 15원", "N Pay 쿠폰 카드 15원", "코인 1원", "🪙 15 원", "15원\n보러가기", "보러 가기 100원")) {
            assertTrue(label,verifiedRewardRow(label,emptyList(),benefits=true))
            assertFalse(label,verifiedRewardRow(label,emptyList()))
        }
        assertTrue(verifiedRewardRow("15원",listOf("쿠폰"),benefits=true))
        assertTrue(verifiedRewardRow("보러가기",listOf("15원"),benefits=true))
        assertTrue(verifiedRewardRow("15원",listOf("N Pay 쿠폰 15원"),benefits=true))
        assertNull(buttonRisk("N Pay 쿠폰 15원",true))
        for (label in listOf("쿠폰 0원","쿠폰 101원","쿠폰 1,015원","쿠폰 1.5원","쿠폰 -15원","15원","쿠폰 15원 30원",
            "가입 후 쿠폰 15원","쿠폰 15원 결제","보험 15원 보러가기","무료 보험 쿠폰 15원","차량 구매 15원 보러가기",
            "15원 할인 쿠폰","15원 보러가기 가격","동의 쿠폰 15원","개인정보 입력 15원 보러가기","쿠폰 15원 사용")) {
            assertFalse(label,verifiedRewardRow(label,emptyList(),benefits=true))
        }
        for (other in listOf("보험","결제","포인트 사용","30원","구매","개인정보 수집","로그인","인증")) {
            assertFalse(other,verifiedRewardRow("쿠폰 15원",listOf(other),benefits=true))
        }
    }

    @Test fun aClickPillMayPrecedeFollowOrSplitOneRewardLine() {
        for (row in listOf("클릭하고\n15원 받기\n클릭","클릭\n클릭하고 15원 받기",
            "클릭하고 클릭 15원 받기","15원 받기 클릭","클릭하고 100원 받기 클릭")) {
            assertTrue(row, verifiedRewardRow(row, emptyList()))
        }
        for (label in listOf("클릭하고 15원 받기 N 클릭","N 클릭하고 5원 받기 N 클릭")) {
            assertTrue(label, isRewardAction(label))
            assertNull(label, buttonRisk(label, true))
        }
        for (label in listOf("클릭하고 150원 받기 N 클릭","결제하고 클릭하고 15원 받기 N 클릭","알림받기 클릭하고 15원 받기 N 클릭")) {
            assertFalse(label, isRewardAction(label))
        }
        assertTrue(verifiedRewardRow("클릭",listOf("클릭하고","15원 받기","클릭")))
        assertTrue(verifiedRewardRow("",listOf("클릭하고 15원 받기")))
        for (row in listOf("클릭하고 101원 받기 클릭","클릭하고 15원 받기 클릭 10원",
            "구매하고 15원 받기 클릭","클릭하고 15원 받기 클릭 알림받기","포인트 사용 15원 받기 클릭")) {
            assertFalse(row,verifiedRewardRow(row,emptyList()))
        }
        assertFalse(verifiedRewardRow("클릭",listOf("상품 15원")))
        assertFalse(verifiedRewardRow("결제",listOf("클릭하고 15원 받기")))
        assertFalse(verifiedRewardRow("클릭 30",listOf("클릭하고 15원 받기")))
        assertFalse(verifiedRewardRow("클릭하고 15원 받기 클릭",listOf("클릭하고 30원 받기")))
    }

    @Test fun navigationRequiresAnExactNameOrIdAndTabsBelongAtTheBottom() {
        assertTrue(hidePopup("다시 보지 않기 체크박스"))
        for (label in listOf("닫기","X","×","팝업 닫기 버튼","Close","취소","Cancel","오늘 하루 보지 않기",
            "다시 보지 않기","7일간 보지 않기","오늘은 그만 보기","Don't show again"))
            assertTrue(label,ordinaryNavigation(label,null,false))
        assertFalse(ordinaryNavigation("구매 취소",null,false))
        assertFalse(ordinaryNavigation("다시 보지 않기 및 가입",null,false))
        assertFalse(ordinaryNavigation("로그인 취소",null,false))
        assertTrue(ordinaryNavigation(null,"btn_close",false))
        assertTrue(ordinaryNavigation("혜택 탭",null,true))
        assertFalse(ordinaryNavigation("혜택 탭",null,false))
        assertFalse(ordinaryNavigation("주문 취소",null,true))
        assertFalse(ordinaryNavigation("결제하기","btn_close",true))
        assertFalse(ordinaryNavigation("취소","btn_payment",true))
        assertFalse(ordinaryNavigation("클릭",null,true))
    }

    @Test fun onlyRecognizedRewardCaptionsExemptAmounts() {
        for (label in listOf("혜택보기", "혜택 보기 버튼", "포인트 적립", "네이버페이 포인트 적립하기",
            "N Pay 10원 적립 혜택보기", "10P 적립", "10원 적립", "포인트 10원 적립", "혜택보기\n+10원",
            "10원 혜택 보기", "1,000원 받기", "포인트 모으기", "혜택 보기 10원 적립")) {
            assertTrue(label, isRewardAction(label))
            assertFalse(label, needsOwnerForButton(label, confirm = true))
        }
        assertFalse(protectedPane("N Pay 혜택"))
        assertTrue(protectedPane("N Pay 결제"))
        assertTrue(protectedPane("Pay"))
        assertTrue(needsOwnerForButton("10원", confirm = true))
        assertFalse(needsOwnerForButton("10원", confirm = true, rewardGroup = true))
    }

    @Test fun ordinaryPromptsFollowTheSwitch() {
        for (label in listOf("확인", "신청하기", "제출", "등록", "OK", "YES", "Confirm", "Submit")) {
            assertTrue(label, needsOwnerForButton(label, confirm = true))
            assertFalse(label, needsOwnerForButton(label, confirm = false))
        }
        // beta.46: the owner-confirmation switch no longer turns every 확인 into a prompt; only a
        // final-payment/delete/publish dialog prompt does (confirm argument set by dialog context).
        for (label in listOf("확인", "적용", "완료", "저장", "선택", "변경", "수정", "예약"))
            assertFalse(label, needsOwnerForButton(label, confirm = false))
    }

    @Test fun sponsorNamesCanPrecedeClickCreditsWithoutHidingConditions() {
        for (label in listOf("테스트 상점 · N 클릭 15원 혜택보기", "클릭 15원", "N 클릭 10원 혜택 보기", "클릭 100원")) {
            assertTrue(label, isRewardAction(label))
            assertNull(buttonRisk(label, true))
        }
        for (label in listOf("결제하고 N 클릭 15원 혜택보기", "송금 후 클릭 15원")) {
            assertFalse(label, isRewardAction(label))
            assertEquals(label, ControlRisk.PROTECTED, buttonRisk(label, false))
        }
        for (label in listOf("클릭 15원 포인트 사용", "알림받기 클릭 15원 혜택보기", "가입 후 클릭 15원",
            "클릭 1500원 혜택보기", "상품 90원 N 클릭 15원")) {
            assertFalse(label, isRewardAction(label))
            assertNull(label, buttonRisk(label, false))
        }
    }

    @Test fun visualProofNeedsOneConsistentCreditAndAnUnconditionalRewardCue() {
        assertTrue(verifiedRewardRow("N 클릭 15원\n혜택 보기", emptyList()))
        assertTrue(verifiedRewardRow("15 원", listOf("포인트 받기")))
        assertTrue(verifiedRewardRow("N 클릭 15원", listOf("15원")))
        assertTrue(verifiedRewardRow("포인트 받기 100원", emptyList()))
        for (label in listOf("15원", "0원 혜택보기", "포인트 받기 101원", "클릭 1,000원", "포인트 15원 사용하기",
            "10원 15원 혜택보기", "클릭하고 15원 결제", "송금 후 15원 적립", "회원가입 후 15원 적립",
            "클릭 15원 알림 받기", "혜택보기", "혜택보기 1.5원", "-15원 포인트 받기", "포인트 보내기 15원 적립",
            "클릭 15원 결제", "포인트 15원 사용 혜택보기", "클릭 15원 알 수 없는 조건")) {
            assertFalse(label, verifiedRewardRow(label, emptyList()))
        }
        for (hint in listOf("30원","구매하기","포인트 사용","혜택 보기 약관 동의","Login","Transfer","카드 등록")) {
            assertFalse(hint, verifiedRewardRow("클릭 15원 혜택보기", listOf(hint)))
        }
    }

    @Test fun benefitFeedsSeparateLabelsFromPricesAndOptIns() {
        for (label in listOf("테스트 상점 - 마음을 전하는 연말선물은 혜택보기", "클릭하고 15원 받기", "클릭 시 10원 적립")) {
            assertTrue(label, isRewardAction(label))
            assertNull(buttonRisk(label, true))
        }
        for (label in listOf("포인트 1,234원 · 머니 500원", "N Pay 포인트 2,000원", "스토어 알림받고 100원 받기")) {
            assertFalse(label, isRewardAction(label))
            assertNull(label, buttonRisk(label, false))
        }
        assertNull(buttonRisk("상품 1,000원", false))
        assertEquals(ControlRisk.AMOUNT, buttonRisk("15,000원", false))
        assertFalse(protectedResource("naver_pay_benefits"))
        assertTrue(protectedResource("naver_pay_payment_confirm"))
        assertTrue(protectedResource("btn_pay"))
        assertEquals(ControlRisk.PROTECTED, buttonRisk("구매하기", false))
        for (label in listOf("약관 동의하고 혜택보기", "로그인 후 혜택보기", "유료 가입하고 혜택보기")) {
            assertFalse(label, isRewardAction(label))
            assertNull(label, buttonRisk(label, false))
        }
    }

    @Test fun rewardWordsNeverExcuseATransactionOrAuthorization() {
        for (label in listOf("1,000원 결제 후 10원 적립", "송금", "결제하기", "구매하기", "Pay", "Transfer", "Place order")) {
            assertTrue(label, needsOwnerForButton(label, confirm = false, rewardGroup = true))
        }
        // beta.46: login/consent/permission/points words no longer block a button by themselves.
        for (label in listOf("포인트 사용", "포인트 전환", "머니 충전", "포인트 보내기", "로그인하고 혜택보기",
            "권한 허용", "카드 등록", "삭제", "인증 후 적립", "허용", "승인", "동의", "Use points", "Allow", "Sign in")) {
            assertFalse(label, needsOwnerForButton(label, confirm = false, rewardGroup = true))
        }
    }

    @Test fun smallFreeClickAndWatchCreditsAreRecognizedButPaymentsAreNot() {
        for (label in listOf("클릭 15원 아이허브 혜택보기", "클릭 15원 · NOL 혜택보기", "N 클릭 15원 롯데마트 제타 혜택보기",
            "클릭 100원 GS25 혜택보기", "쇼핑라이브 5초 보면 +5원", "5초 보면 5원", "쇼핑 라이브 10초 보면 100원 혜택보기",
            "영상 10초 시청하고 5원 받기")) {
            assertTrue(label, isRewardAction(label))
            assertNull(label, buttonRisk(label, true))
        }
        for (label in listOf("클릭 15원 결제하기", "클릭 15원 송금 혜택보기", "5초 보면 5원 구매하기")) {
            assertFalse(label, isRewardAction(label))
            assertEquals(label, ControlRisk.PROTECTED, buttonRisk(label, false))
        }
        for (label in listOf("클릭 15원 구매 혜택보기", "클릭 150원 아이허브 혜택보기",
            "쇼핑라이브 5초 보면 +150원", "쇼핑라이브 5초 보면 +5원 충전", "결제 5초 보면 5원",
            "클릭 15원 알림받기 혜택보기")) {
            assertFalse(label, isRewardAction(label))
            if (label != "결제 5초 보면 5원") assertNull(label, buttonRisk(label, false))
        }
        assertEquals(ControlRisk.PROTECTED, buttonRisk("결제 5초 보면 5원", false))
        assertTrue(verifiedRewardRow("쇼핑라이브 5초 보면 +5원", emptyList()))
        assertTrue(verifiedRewardRow("쇼핑 라이브 5초 보면 +5원", emptyList(), benefits = true))
        assertTrue(verifiedRewardRow("아이허브 클릭 15원 혜택보기", emptyList(), benefits = true))
        for (label in listOf("쇼핑라이브 5초 보면 +150원", "쇼핑라이브 5초 보면 +5원 결제", "쇼핑라이브 5초 보면 +5원 10원",
            "쇼핑라이브 5초 보면 +5원 송금")) {
            assertFalse(label, verifiedRewardRow(label, emptyList()))
        }
    }

    @Test fun blogPostCardsAreContentButCheckoutControlsStayProtected() {
        for (label in listOf("테무 양털 타월 4장 극세사 수건 흡수력 보풀 솔직 후기", "테무 양털 타월 4장 12,000원 구매 후기",
            "REVIEW 9개", "태그", "양털 타월 검색결과")) {
            assertFalse(label, isExecutionButton(label))
            assertTrue(label, isBlogContentLabel(label))
        }
        for (label in listOf("결제하기", "구매하기", "주문하기", "송금", "송금하기", "이체", "N Pay 결제", "네이버 로그인",
            "삭제", "삭제하기", "탈퇴", "권한 허용", "충전하기", "바로구매", "장바구니 담기", "회원가입", "본인 인증", "등록")) {
            assertTrue(label, isExecutionButton(label))
            assertFalse(label, isBlogContentLabel(label))
        }
        assertTrue(isBlogContentScreen(BLOG_APP_PACKAGE, listOf("테무 양털 타월 4장 12,000원 구매 후기", "태그"), guarded = false))
        assertFalse(isBlogContentScreen(BLOG_APP_PACKAGE, listOf("구매하기"), guarded = false))
        assertFalse(isBlogContentScreen(BLOG_APP_PACKAGE, listOf("확인", "취소"), guarded = false))
        assertFalse(isBlogContentScreen(BLOG_APP_PACKAGE, listOf("양털 타월"), guarded = true))
        assertFalse(isBlogContentScreen("com.android.chrome", listOf("양털 타월"), guarded = false))
    }

    @Test fun onlyTheNaverBlogDraftCleanupDeleteIsAllowed() {
        // The owner asked for the 임시저장 목록의 선택 삭제 cleanup to be allowed.
        for (label in listOf("선택 삭제", "선택 삭제 영역", "삭제", "삭제하기", "확인", "확인하기")) assertTrue(label, isDraftDeleteLabel(label))
        for (label in listOf("등록", "발행", "결제", "송금", "이체", "구매", "주문", "포인트 사용", "삭제 취소", "전체 삭제", "취소")) {
            assertFalse(label, isDraftDeleteLabel(label))
        }
        val list = listOf("임시 저장된 글 9", "스끼다시 14접시 고성 봉포회가 모둠회 12만원 2026.12.27 10:39 작성중", "편집", "선택 삭제")
        assertTrue(isDraftDeleteScreen(BLOG_APP_PACKAGE, list))
        // Same button outside the Naver Blog app, or on a screen without draft cues: still protected.
        assertFalse(isDraftDeleteScreen("com.nhn.android.search", list))
        assertFalse(isDraftDeleteScreen(BLOG_APP_PACKAGE, listOf("내 글 목록", "편집", "선택 삭제")))
        // A payment word anywhere on the screen keeps the guard on.
        assertFalse(isDraftDeleteScreen(BLOG_APP_PACKAGE, list + "결제"))
        assertFalse(isDraftDeleteScreen(BLOG_APP_PACKAGE, listOf("임시 저장된 글", "쿠팡 구매 후기", "선택 삭제")))
        // A bare 삭제/확인 button needs the delete confirmation prompt; 선택 삭제 itself does not.
        assertFalse(isDraftDeleteScreen(BLOG_APP_PACKAGE, listOf("임시 저장된 글", "편집", "삭제")))
        assertTrue(isDraftDeleteScreen(BLOG_APP_PACKAGE, listOf("임시 저장된 글", "선택한 글을 삭제하시겠습니까?", "취소", "삭제")))
        // beta.46: a plain 삭제/선택 삭제 outside the allowance is no longer blocked (only account/
        // permanent delete is); 확인 with confirm=true is still a prompt unless the allowance applies.
        assertNull(buttonRisk("선택 삭제", confirm = true))
        assertFalse(needsOwnerForButton("선택 삭제", confirm = true))
        assertNull(buttonRisk("선택 삭제", confirm = true, allowDraftDelete = true))
        assertNull(buttonRisk("삭제", confirm = true, allowDraftDelete = true))
        for (label in listOf("결제하기", "송금", "이체", "구매하기", "주문하기", "전체 삭제", "결제", "구매")) {
            assertEquals(label, ControlRisk.PROTECTED, buttonRisk(label, confirm = true, allowDraftDelete = true))
            assertEquals(label, ControlRisk.PROTECTED, buttonRisk(label, confirm = false, allowDraftDelete = true))
        }
        assertNotNull(buttonRisk("등록", confirm = true, allowDraftDelete = true))
        assertNull(buttonRisk("포인트 사용", confirm = true, allowDraftDelete = true))
    }
}
