package dev.pocketworker.agent

import dev.pocketworker.agent.core.network.NetworkPolicy
import dev.pocketworker.agent.core.network.RelayDiagnostics
import dev.pocketworker.agent.core.network.SocketClosed
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class NetworkPolicyTest {
    @Test fun relayDiagnosticsKeepTheCauseButRemoveCredentialsAndLineBreaks() {
        val error = SocketClosed(1011, "transport error\nhttps://user:pass@example.org/x?secret=abc 123456")
        error.initCause(SocketTimeoutException("timeout (oldtoken) Authorization: Bearer private"))
        val text = RelayDiagnostics.describe(error,"oldtoken")
        assertTrue(text.contains("close=1011 reason=transport error"))
        assertTrue(text.contains("SocketTimeoutException timeout"))
        for (secret in listOf("oldtoken","private","123456","pass","abc","\n")) assertFalse(text.contains(secret))
        assertFalse(RelayDiagnostics.clean("refresh_token=short").contains("short"))
        assertFalse(RelayDiagnostics.clean("bad abcdefg12345678901234567890.signature").contains("abcdefg"))
        assertTrue(RelayDiagnostics.clean("x ".repeat(1000)).length <= 180)
    }
    @Test fun pollingSlowsAndRespectsServerHints() {
        assertEquals(15_000L,NetworkPolicy.poll(0,1))
        assertEquals(30_000L,NetworkPolicy.poll(1,15))
        assertEquals(60_000L,NetworkPolicy.poll(3,15))
        assertEquals(60_000L,NetworkPolicy.poll(0,60))
    }
    @Test fun reconnectHasJitterAndABoundedDelay() {
        val rng=Random(7)
        assertEquals(2000L,NetworkPolicy.reconnect(0,rng))
        assertTrue((0..100).all { NetworkPolicy.reconnect(3,rng) in 8000L..16000L })
        assertTrue((0..100).all { NetworkPolicy.reconnect(4,rng) in 16000L..32000L })
        val capped=(0..50).map { NetworkPolicy.reconnect(100,rng) }
        assertTrue(capped.all { it in 22500L..45000L })
        assertTrue(capped.distinct().size>1)
    }
    @Test fun aDroppedWorkerSocketComesBackWithinAMinute() {
        val rng=Random(11)
        for (attempt in 0..20) assertTrue(NetworkPolicy.reconnect(attempt,rng) <= NetworkPolicy.MAX_RECONNECT)
        assertTrue(NetworkPolicy.MAX_RECONNECT in 30_000L..60_000L)
    }
    @Test fun aSocketTheRelayClosedOnPurposeComesBackAtOnce() {
        val rng=Random(5)
        for (i in 0..50) {
            val wait=NetworkPolicy.quickReconnect(rng)
            assertTrue(wait in 300L..899L)
            assertTrue(wait < NetworkPolicy.reconnect(0,rng))
        }
    }
}
