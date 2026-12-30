package com.bettergi.pocket.pathing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskGateTest {
    @Test
    fun `entering and exiting exclusive both advance the epoch`() {
        val initial = TaskGate.snapshot()
        TaskGate.exitExclusive(nowElapsedMs = 100L)
        val base = TaskGate.snapshot()
        assertFalse(base.exclusiveRunning)

        TaskGate.enterExclusive(nowElapsedMs = 200L)
        val entered = TaskGate.snapshot()
        assertTrue(entered.exclusiveRunning)
        assertEquals(base.epoch + 1L, entered.epoch)

        TaskGate.exitExclusive(nowElapsedMs = 300L)
        val exited = TaskGate.snapshot()
        assertFalse(exited.exclusiveRunning)
        assertEquals(entered.epoch + 1L, exited.epoch)
        assertEquals(300L, exited.exclusiveExitedAtElapsedMs)

        TaskGate.enterExclusive(nowElapsedMs = 400L)
        TaskGate.exitExclusive(nowElapsedMs = 500L)
        val next = TaskGate.snapshot()
        assertEquals(exited.epoch + 2L, next.epoch)
        assertEquals(500L, next.exclusiveExitedAtElapsedMs)
        assertTrue(initial.epoch >= 0L)
    }

    @Test
    fun `repeated state assignments do not create phantom transitions`() {
        TaskGate.exitExclusive(nowElapsedMs = 600L)
        TaskGate.exclusiveRunning = false
        val base = TaskGate.snapshot()

        TaskGate.exclusiveRunning = true
        TaskGate.exclusiveRunning = true
        val entered = TaskGate.snapshot()
        assertEquals(base.epoch + 1L, entered.epoch)

        TaskGate.exclusiveRunning = false
        TaskGate.exclusiveRunning = false
        val exited = TaskGate.snapshot()
        assertEquals(entered.epoch + 1L, exited.epoch)
    }
}
