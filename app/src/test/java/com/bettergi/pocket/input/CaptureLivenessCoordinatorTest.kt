package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureSessionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureLivenessCoordinatorTest {
    private class FakeScheduler {
        var now = 0L
        private var nextId = 0L
        private val pending = ArrayList<Pair<Long, Pair<Long, () -> Unit>>>()

        val scheduler = CaptureDeadlineScheduler { delayMs, task ->
            val id = ++nextId
            pending += (now + delayMs) to (id to task)
            CaptureScheduledTask { pending.removeAll { it.second.first == id } }
        }

        fun advanceTo(target: Long) {
            while (true) {
                val due = pending.filter { it.first <= target }.minByOrNull { it.first } ?: break
                pending.remove(due)
                now = maxOf(now, due.first)
                due.second.second()
            }
            now = target
        }
    }

    @Test
    fun `stalled hold fires after the 500ms boundary and only once`() {
        val scheduler = FakeScheduler().apply { now = 1_000L }
        val stalls = ArrayList<String>()
        val coordinator = CaptureLivenessCoordinator(
            nowElapsedMs = { scheduler.now },
            scheduler = scheduler.scheduler,
            onStalled = { stalls += it },
        )
        coordinator.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_000L))
        scheduler.now = 1_100L
        coordinator.onHoldChanged(true)

        scheduler.advanceTo(1_500L)
        assertTrue(stalls.isEmpty())
        scheduler.advanceTo(1_501L)
        assertEquals(1, stalls.size)
        scheduler.advanceTo(3_000L)
        assertEquals(1, stalls.size)
    }

    @Test
    fun `true frames keep a hold alive even when no frame is consumed`() {
        val scheduler = FakeScheduler().apply { now = 1_000L }
        val stalls = ArrayList<String>()
        val coordinator = CaptureLivenessCoordinator(
            nowElapsedMs = { scheduler.now },
            scheduler = scheduler.scheduler,
            onStalled = { stalls += it },
        )
        coordinator.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_000L))
        coordinator.onHoldChanged(true)

        scheduler.now = 1_490L
        assertTrue(coordinator.onFrame(metadata(1L, 1L, 1_490L)))
        scheduler.advanceTo(1_900L)
        assertTrue(stalls.isEmpty())

        scheduler.now = 1_900L
        assertTrue(coordinator.onFrame(metadata(1L, 2L, 1_900L)))
        scheduler.advanceTo(2_400L)
        assertTrue(stalls.isEmpty())
        scheduler.advanceTo(2_401L)
        assertEquals(1, stalls.size)
    }

    @Test
    fun `duplicate and old-session frames do not extend the deadline`() {
        val scheduler = FakeScheduler().apply { now = 1_000L }
        var stalls = 0
        val coordinator = CaptureLivenessCoordinator(
            nowElapsedMs = { scheduler.now },
            scheduler = scheduler.scheduler,
            onStalled = { stalls += 1 },
        )
        coordinator.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_000L))
        coordinator.onHoldChanged(true)
        scheduler.now = 1_100L
        assertTrue(coordinator.onFrame(metadata(1L, 1L, 1_100L)))

        scheduler.now = 1_450L
        assertFalse(coordinator.onFrame(metadata(1L, 1L, 1_450L)))
        assertFalse(coordinator.onFrame(metadata(9L, 2L, 1_450L)))
        scheduler.advanceTo(1_601L)
        assertEquals(1, stalls)
    }

    @Test
    fun `session stop cancels the watchdog and revision rejects old timestamps`() {
        val scheduler = FakeScheduler().apply { now = 1_000L }
        var stalls = 0
        val coordinator = CaptureLivenessCoordinator(
            nowElapsedMs = { scheduler.now },
            scheduler = scheduler.scheduler,
            onStalled = { stalls += 1 },
        )
        coordinator.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_000L))
        coordinator.onHoldChanged(true)
        assertTrue(coordinator.onSessionStopped(1L))
        scheduler.advanceTo(5_000L)
        assertEquals(0, stalls)

        coordinator.onSessionStarted(CaptureSessionInfo(2L, 200, 100, 5_000L))
        assertFalse(coordinator.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 4_000L)))
        coordinator.onHoldChanged(true)
        scheduler.now = 5_100L
        assertFalse(coordinator.onFrame(metadata(1L, 1L, 5_100L)))
        assertTrue(coordinator.onFrame(metadata(2L, 1L, 5_100L)))
        scheduler.advanceTo(5_600L)
        assertEquals(0, stalls)
        scheduler.advanceTo(5_601L)
        assertEquals(1, stalls)
    }

    @Test
    fun `already dequeued old deadline task cannot disturb a newer schedule`() {
        var now = 1_000L
        val posted = ArrayList<() -> Unit>()
        val coordinator = CaptureLivenessCoordinator(
            nowElapsedMs = { now },
            scheduler = CaptureDeadlineScheduler { _, task ->
                posted += task
                CaptureScheduledTask {}
            },
            onStalled = {},
        )
        coordinator.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_000L))
        coordinator.onHoldChanged(true)
        val staleTask = posted.single()

        now = 1_100L
        assertTrue(coordinator.onFrame(metadata(1L, 1L, 1_100L)))
        assertEquals(2, posted.size)
        staleTask()
        assertEquals("stale task must not post another deadline", 2, posted.size)
    }

    @Test
    fun `realtime action requires the exact live capture session frame and freshness`() {
        var now = 1_000L
        val coordinator = CaptureLivenessCoordinator(
            nowElapsedMs = { now },
            scheduler = CaptureDeadlineScheduler { _, _ -> CaptureScheduledTask {} },
            onStalled = {},
        )
        coordinator.onSessionStarted(CaptureSessionInfo(7L, 100, 200, 1_000L))
        assertTrue(coordinator.onFrame(metadata(7L, 1L, 1_100L)))
        val envelope = RealtimeActionEnvelope(
            captureSessionId = 7L,
            captureSequence = 1L,
            taskGateEpoch = 4L,
            featureKey = "AutoSkip",
            capturedAtElapsedMs = 1_100L,
            batch = InputBatch("conn", 1L),
            grant = RealtimeGrant(4L, "AutoSkip") { true },
        )

        now = 1_600L
        assertTrue(coordinator.allowsRealtimeAction(envelope, now))
        assertTrue(!coordinator.allowsRealtimeAction(envelope.copy(grant = null), now))
        assertTrue(!coordinator.allowsRealtimeAction(envelope.copy(taskGateEpoch = 5L), now))
        assertTrue(!coordinator.allowsRealtimeAction(envelope.copy(featureKey = "AutoPick"), now))
        assertTrue(!coordinator.allowsRealtimeAction(envelope.copy(captureSessionId = 8L), now))
        assertTrue(!coordinator.allowsRealtimeAction(envelope.copy(captureSequence = 2L), now))

        assertTrue(coordinator.onFrame(metadata(7L, 2L, 1_200L)))
        assertTrue(
            "a newer frame invalidates the source frame before actual dispatch",
            !coordinator.allowsRealtimeAction(envelope, 1_250L),
        )

        val fresh = envelope.copy(captureSequence = 2L, capturedAtElapsedMs = 1_200L)
        assertTrue(coordinator.allowsRealtimeAction(fresh, 1_700L))
        assertTrue(!coordinator.allowsRealtimeAction(fresh, 1_701L))
    }

    private fun metadata(sessionId: Long, sequence: Long, arrival: Long) =
        CaptureFrameMetadata(sessionId, sequence, arrival, 100, 200)
}
