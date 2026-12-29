package com.bettergi.pocket.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureReaderSlotTest {
    private class FakeReader(val label: String) {
        var closed = false
    }

    @Test
    fun `failed installation closes only the candidate and preserves the active session`() {
        var now = 1_000L
        val ids = ArrayDeque(listOf(1L, 2L))
        val timeline = CaptureSessionTimeline(
            nowElapsedMs = { now },
            newSessionId = { ids.removeFirst() },
        )
        timeline.start(100, 200)
        now = 1_010L
        val originalFrame = timeline.acceptSourceFrame(10L, 100, 200) as CaptureLivenessEvent.Frame
        val active = FakeReader("active")
        val candidate = FakeReader("candidate")
        val slot = CaptureReaderSlot<FakeReader> { it.closed = true }
        slot.adopt(active)

        val events = slot.replace(
            timeline = timeline,
            width = 200,
            height = 100,
            reason = CaptureStopReason.RESIZED,
            create = { candidate },
            install = {
                assertSame("active ownership stays unchanged until install succeeds", active, slot.current)
                error("surface replacement failed")
            },
        )

        assertNull("failed replacement must not report a new session", events)
        assertTrue("candidate must be closed on install failure", candidate.closed)
        assertFalse("active reader stays owned until capture is stopped", active.closed)
        assertSame(active, slot.current)
        assertEquals(1L, timeline.currentSession()?.sessionId)
        assertEquals(originalFrame.metadata, timeline.currentFrame())

        val failureEvents = ArrayList<CaptureLivenessEvent>()
        timeline.stop(CaptureStopReason.FAILED)?.let(failureEvents::add)
        slot.closeCurrent()

        assertTrue(active.closed)
        assertEquals(1, failureEvents.size)
        assertTrue(failureEvents.single() is CaptureLivenessEvent.SessionStopped)
        assertTrue(failureEvents.none { it is CaptureLivenessEvent.SessionStarted })
    }

    @Test
    fun `successful installation swaps ownership and emits only stop then start`() {
        var now = 2_000L
        val ids = ArrayDeque(listOf(10L, 11L))
        val timeline = CaptureSessionTimeline(
            nowElapsedMs = { now },
            newSessionId = { ids.removeFirst() },
        )
        timeline.start(100, 200)
        now = 2_010L
        timeline.acceptSourceFrame(20L, 100, 200)
        val active = FakeReader("active")
        val candidate = FakeReader("candidate")
        val slot = CaptureReaderSlot<FakeReader> { it.closed = true }
        slot.adopt(active)

        val events = slot.replace(
            timeline = timeline,
            width = 100,
            height = 200,
            reason = CaptureStopReason.RECONNECTED,
            create = { candidate },
            install = { assertSame("swap happens only after installation", active, slot.current) },
        )!!

        assertEquals(2, events.size)
        assertEquals(10L, (events[0] as CaptureLivenessEvent.SessionStopped).sessionId)
        assertEquals(11L, (events[1] as CaptureLivenessEvent.SessionStarted).session.sessionId)
        assertSame(candidate, slot.current)
        assertTrue(active.closed)
        assertFalse(candidate.closed)
        assertEquals(11L, timeline.currentSession()?.sessionId)
        assertNull("new session starts without an inherited frame", timeline.currentFrame())
    }
}
