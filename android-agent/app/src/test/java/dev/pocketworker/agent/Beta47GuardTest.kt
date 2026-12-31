package dev.pocketworker.agent

import dev.pocketworker.agent.core.accessibility.ControlRisk
import dev.pocketworker.agent.core.accessibility.buttonRisk
import dev.pocketworker.agent.core.accessibility.isAmountOnlyLabel
import dev.pocketworker.agent.core.accessibility.isFinalMoneyAction
import dev.pocketworker.agent.core.accessibility.looksLikeUrl
import dev.pocketworker.agent.core.accessibility.nodeAncestorPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Beta47GuardTest {
    @Test fun urlDomainAndAddressBarTextIsNotAPaymentButton() {
        // beta.47: Chrome url_bar suggestions and Google result labels carry "pay.naver.com ...".
        for (label in listOf("pay.naver.com/pc/history", "point.pay.naver.com", "https://point.pay.naver.com/pc/main",
            "네이버페이 포인트 적립 내역 - pay.naver.com/pc/history", "Npay 포인트 - https://point.pay.naver.com",
            "www.naver.com", "blog.naver.com/psh3552", "/pc/history?tab=pay")) {
            assertTrue(label, looksLikeUrl(label))
            assertFalse(label, isFinalMoneyAction(label))
            assertNull(label, buttonRisk(label, confirm = false))
        }
        // Real payment/transfer captions keep the minimum safety line.
        for (label in listOf("Pay", "Pay now", "Payment", "Checkout", "Place order", "Buy now", "Purchase", "Transfer", "Withdraw",
            "N Pay 결제", "결제하기", "송금하기", "이체", "바로구매", "주문확정", "결제")) {
            assertFalse(label, looksLikeUrl(label))
            assertEquals(label, ControlRisk.PROTECTED, buttonRisk(label, confirm = false))
        }
        // Ordinary captions are not URLs.
        for (label in listOf("결제하기", "N Pay 결제", "3,280원에 산 립밤 후기", "15,000원", "크리에이터 되기", "보러가기")) {
            assertFalse(label, looksLikeUrl(label))
        }
    }

    @Test fun bareNumbersAndNoticeTextAreNotAmounts() {
        // beta.47: the blog draft count button "5" and the 24-slot drop-zone labels ("1", "01") are numbers, not prices.
        for (label in listOf("5", "01", "24", "1 ~ 24", "드롭존", "여기에 파일을 끌어다 놓으세요", "스티커 24칸 안내")) {
            assertFalse(label, isAmountOnlyLabel(label))
            assertNull(label, buttonRisk(label, confirm = false))
        }
        // A label with an explicit money unit stays an AMOUNT control.
        for (label in listOf("15,000원", "₩15,000", "$5", "5 USD", "USD 5", "1,200원", "40C")) {
            assertTrue(label, isAmountOnlyLabel(label))
            assertEquals(label, ControlRisk.AMOUNT, buttonRisk(label, confirm = false))
        }
        // Prices inside a longer sentence are not an amount-only button.
        for (label in listOf("팩당 2495원 외갓집 부대찌개 4팩 내돈내산", "3,280원에 산 블리스텍스 립밤 후기", "40C로 빠른 심사 등록")) {
            assertFalse(label, isAmountOnlyLabel(label))
        }
    }

    @Test fun ogqPaidCreditRegistrationStaysProtected() {
        for (label in listOf("빠른 심사 등록 40C", "40C 빠른 심사 등록", "빠른 심사 등록 1,200C", "심사 등록 40C")) {
            assertTrue(label, isFinalMoneyAction(label))
            assertEquals(label, ControlRisk.PROTECTED, buttonRisk(label, confirm = false))
        }
        // No credit amount: the ordinary registration label is not a money action by itself.
        assertFalse(isFinalMoneyAction("스티커 등록"))
        assertNull(buttonRisk("스티커 등록", confirm = false))
    }

    @Test fun observationTreePathsGiveAncestorsWithoutLiveNodeWalk() {
        assertEquals(listOf("r.1.2.3", "r.1.2", "r.1", "r"), nodeAncestorPaths("r.1.2.3"))
        assertEquals(listOf("r~2.0.1", "r~2.0", "r~2"), nodeAncestorPaths("r~2.0.1"))
        assertEquals(listOf("r"), nodeAncestorPaths("r"))
    }
}
