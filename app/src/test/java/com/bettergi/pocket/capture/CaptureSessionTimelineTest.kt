package com.bettergi.pocket.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureSessionTimelineTest {
    @Test
    fun `half turn renews capture even when dimensions remain identical`() {
        var rotation = 0
        var id = 0L
        val timeline = CaptureSessionTimeline({ 10L }, { ++id })
        timeline.start(100, 200)
        timeline.acceptSourceFrame(10, 100, 200)
        val listener = CaptureRotationListener({ rotation }) { timeline.start(100, 200) }
        rotation = 2
        listener.onDisplayChanged(1)
        assertEquals(1L, timeline.currentSession()?.sessionId)
        listener.onDisplayChanged(0)
        listener.onDisplayChanged(0)
        assertEquals(2L, timeline.currentSession()?.sessionId)
        assertNull(timeline.currentFrame())
    }

    @Test
    fun `only true source frames advance arrival time and sequence`() {
        var now = 1_000L
        val timeline = CaptureSessionTimeline(
            nowElapsedMs = { now },
            newSessionId = { 7L },
        )

        val started = timeline.start(100, 200)
        assertEquals(7L, started.session.sessionId)
        assertEquals(1_000L, started.session.startedElapsedMs)

        now = 1_010L
        val first = timeline.acceptSourceFrame(
            sourceTimestampNanos = 100L,
            width = 100,
            height = 200,
        ) as CaptureLivenessEvent.Frame
        assertEquals(1L, first.metadata.sequence)
        assertEquals(1_010L, first.metadata.arrivalElapsedMs)

        now = 1_020L
        assertNull(
            "the same source frame must not refresh liveness",
            timeline.acceptSourceFrame(100L, 100, 200),
        )

        now = 1_030L
        val cached = timeline.snapshot().lastFrame!!
        assertEquals(1L, cached.sequence)
        assertEquals(1_010L, cached.arrivalElapsedMs)

        now = 1_040L
        val second = timeline.acceptSourceFrame(200L, 100, 200) as CaptureLivenessEvent.Frame
        assertEquals(2L, second.metadata.sequence)
        assertEquals(1_040L, second.metadata.arrivalElapsedMs)
    }

    @Test
    fun `stopping and restarting resets sequence and rejects old or late sources`() {
        var now = 1_000L
        val ids = ArrayDeque(listOf(10L, 11L))
        val timeline = CaptureSessionTimeline(
            nowElapsedMs = { now },
            newSessionId = { ids.removeFirst() },
        )
        timeline.start(100, 200)
        now = 1_010L
        val oldFrame = timeline.acceptSourceFrame(100L, 100, 200) as CaptureLivenessEvent.Frame
        assertEquals(10L, oldFrame.metadata.sessionId)

        now = 1_020L
        val stopped = timeline.stop(CaptureStopReason.RESIZED)!!
        assertEquals(10L, stopped.sessionId)
        assertEquals(CaptureStopReason.RESIZED, stopped.reason)
        assertNull("stopped session cannot accept images", timeline.acceptSourceFrame(200L, 100, 200))
        assertFalse(timeline.snapshot().running)

        val restarted = timeline.start(200, 100)
        assertEquals(11L, restarted.session.sessionId)
        assertNull("new session does not inherit old frame", timeline.currentFrame())

        now = 1_030L
        val fresh = timeline.acceptSourceFrame(50L, 200, 100) as CaptureLivenessEvent.Frame
        assertEquals(11L, fresh.metadata.sessionId)
        assertEquals("sequence restarts for a new session", 1L, fresh.metadata.sequence)
        assertEquals(200, fresh.metadata.width)
        assertEquals(100, fresh.metadata.height)

        now = 1_040L
        assertNull(
            "source timestamp rollback is late and cannot refresh liveness",
            timeline.acceptSourceFrame(40L, 200, 100),
        )
        val snapshot = timeline.snapshot()
        assertTrue(snapshot.running)
        assertEquals(fresh.metadata, snapshot.lastFrame)
    }

    @Test
    fun `recorded arrival timestamps never move backwards`() {
        var now = 500L
        val timeline = CaptureSessionTimeline(
            nowElapsedMs = { now },
            newSessionId = { 12L },
        )
        timeline.start(100, 200)
        now = 510L
        val first = timeline.acceptSourceFrame(10L, 100, 200) as CaptureLivenessEvent.Frame
        now = 505L
        val second = timeline.acceptSourceFrame(11L, 100, 200) as CaptureLivenessEvent.Frame

        assertEquals(510L, first.metadata.arrivalElapsedMs)
        assertEquals(510L, second.metadata.arrivalElapsedMs)
    }
}
