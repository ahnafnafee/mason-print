package dev.ahnafnafee.masonprint.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshGateTest {

    @Test
    fun `requests during a refresh buy exactly one more pass`() {
        val gate = RefreshGate()
        val ticket = gate.request()!!
        var epoch = gate.beginPass()
        repeat(5) { assertNull(gate.request()) }
        assertTrue(gate.wantsAnotherPass(ticket, epoch))

        epoch = gate.beginPass()
        assertFalse(gate.wantsAnotherPass(ticket, epoch))
        gate.finish(ticket)
        assertNotNull(gate.request())
    }

    @Test
    fun `a read that began before a write is discarded and repeated`() {
        val gate = RefreshGate()
        val ticket = gate.request()!!
        val epoch = gate.beginPass()
        gate.wrote()
        assertFalse(gate.isCurrent(epoch))
        assertTrue(gate.wantsAnotherPass(ticket, epoch))
        assertTrue(gate.isCurrent(gate.beginPass()))
    }

    @Test
    fun `a cancelled refresh cannot end the one that replaced it`() {
        val gate = RefreshGate()
        val old = gate.request()!!
        gate.abandon()
        val fresh = gate.request()!!
        gate.finish(old)
        assertNull("the new refresh is still running", gate.request())
        assertFalse(gate.wantsAnotherPass(old, gate.epoch))
        assertTrue(gate.wantsAnotherPass(fresh, gate.epoch))
    }

    @Test
    fun `returning to the app reads only an old or doubtful queue`() {
        val gate = RefreshGate(freshForMs = 30_000L)
        assertFalse(gate.isDue(loadedAt = 100_000L, stale = false, now = 129_999L))
        assertTrue(gate.isDue(loadedAt = 100_000L, stale = false, now = 130_000L))
        assertTrue(gate.isDue(loadedAt = 100_000L, stale = true, now = 100_001L))
        assertTrue(gate.isDue(loadedAt = 0L, stale = false, now = 1L))
    }

    @Test
    fun `a time in the future is not fresh`() {
        assertFalse(isFresh(loadedAt = 2_000L, now = 1_000L, ttlMs = 60_000L))
        assertEquals(true, isFresh(loadedAt = 1_000L, now = 1_000L, ttlMs = 60_000L))
    }
}
