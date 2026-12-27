package dev.pocketworker.agent

import dev.pocketworker.agent.core.accessibility.ObserveBudget
import dev.pocketworker.agent.core.diag.DiagRing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObserveBudgetAndDiagRingTest {
    @Test fun aWebViewPageGetsAShortHardBudgetFromTheMomentItIsReached() {
        var now = 1_000L
        val budget = ObserveBudget(generalMs = 3_000, webMs = 1_800) { now }
        assertFalse(budget.webSeen)
        now = 2_000
        assertFalse(budget.expired())
        budget.enterWeb()
        assertTrue(budget.webSeen)
        // 1_799 ms after entering the WebView: still inside the budget
        now = 2_000 + 1_799
        assertFalse(budget.expired())
        // 1_800 ms: cut, even though the general budget has not run out
        now = 2_000 + 1_800
        assertTrue(budget.expired())
        // a second WebView does not restart or extend the WebView clock
        now = 1_500
        budget.enterWeb()
        now = 2_000 + 1_900
        assertTrue(budget.expired())
    }

    @Test fun anOrdinaryScreenUsesTheGeneralBudget() {
        var now = 0L
        val budget = ObserveBudget(generalMs = 3_000, webMs = 1_800) { now }
        now = 2_999
        assertFalse(budget.expired())
        now = 3_000
        assertTrue(budget.expired())
        assertEquals(3_000, budget.elapsed())
    }

    @Test fun theDiagnosticRingKeepsOnlyTheNewestEntries() {
        val ring = DiagRing(50)
        for (i in 1..60) assertNull(ring.add("entry-$i").takeIf { i <= 50 })
        assertEquals(50, ring.size())
        assertEquals("entry-11", ring.toList().first())
        assertEquals("entry-60", ring.toList().last())
        val evicted = ring.add("entry-61")
        assertEquals("entry-11", evicted)
        assertEquals(50, ring.size())
        assertEquals("entry-12", ring.toList().first())
        assertEquals("entry-61", ring.toList().last())
    }

    @Test fun loadingAPersistedRingKeepsTheNewestFifty() {
        val ring = DiagRing(50)
        ring.load((1..80).map { "old-$it" })
        assertEquals(50, ring.size())
        assertEquals("old-31", ring.toList().first())
        assertEquals("old-80", ring.toList().last())
        ring.load(emptyList())
        assertEquals(0, ring.size())
    }
}
