package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureSessionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureHoldWatchdogTest {
    @Test
    fun `hold expires only after five hundred milliseconds without a true new frame`() {
        val watchdog = CaptureHoldWatchdog()
        watchdog.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_000L))
        watchdog.setHoldActive(true)

        assertEquals(1_500L, watchdog.deadlineElapsedMs())
        assertTrue(watchdog.isLiveForHold(1_500L))
        assertFalse(watchdog.shouldExpire(1_500L))
        assertTrue(watchdog.shouldExpire(1_501L))
    }

    @Test
    fun `continuous true frames keep an active hold alive without consumer reads`() {
        val watchdog = CaptureHoldWatchdog()
        watchdog.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_000L))
        assertTrue(watchdog.onFrame(metadata(1L, 1L, 1_050L)))
        watchdog.setHoldActive(true)
        assertEquals(1_550L, watchdog.deadlineElapsedMs())
        assertFalse(watchdog.shouldExpire(1_549L))

        assertTrue(watchdog.onFrame(metadata(1L, 2L, 1_540L)))
        assertEquals(2_040L, watchdog.deadlineElapsedMs())
        assertFalse(watchdog.shouldExpire(1_700L))
        assertFalse(watchdog.shouldExpire(2_040L))
        assertTrue(watchdog.shouldExpire(2_041L))
    }

    @Test
    fun `duplicate late and old-session frames cannot refresh liveness`() {
        val watchdog = CaptureHoldWatchdog()
        watchdog.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_000L))
        watchdog.setHoldActive(true)
        assertTrue(watchdog.onFrame(metadata(1L, 1L, 1_100L)))

        assertFalse(watchdog.onFrame(metadata(1L, 1L, 1_490L)))
        assertFalse(watchdog.onFrame(metadata(1L, 2L, 1_090L)))
        assertFalse(watchdog.onFrame(metadata(99L, 3L, 1_500L)))
        assertEquals(1_600L, watchdog.deadlineElapsedMs())
        assertTrue(watchdog.shouldExpire(1_601L))
    }

    @Test
    fun `session switch clears baseline and rejects old session frames`() {
        val watchdog = CaptureHoldWatchdog()
        watchdog.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_000L))
        watchdog.onFrame(metadata(1L, 5L, 1_050L))
        watchdog.setHoldActive(true)

        assertTrue(watchdog.onSessionStopped(1L))
        assertNull(watchdog.deadlineElapsedMs())
        assertFalse("old session frame after stop is ignored", watchdog.onFrame(metadata(1L, 6L, 1_100L)))
        assertFalse(watchdog.shouldExpire(9_000L))

        watchdog.onSessionStarted(CaptureSessionInfo(2L, 200, 100, 2_000L))
        assertFalse(
            "late start from prior session cannot replace the current session",
            watchdog.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 1_500L)),
        )
        assertFalse(
            "retired session cannot be revived even with a non-decreasing timestamp",
            watchdog.onSessionStarted(CaptureSessionInfo(1L, 100, 200, 2_100L)),
        )
        assertFalse("stale frame from prior session is ignored", watchdog.onFrame(metadata(1L, 7L, 2_100L)))
        watchdog.setHoldActive(true)
        assertEquals(2_500L, watchdog.deadlineElapsedMs())
        assertTrue(watchdog.onFrame(metadata(2L, 1L, 2_300L)))
        assertEquals(2_800L, watchdog.deadlineElapsedMs())
    }

    @Test
    fun `no active capture session preserves standalone gesture testing`() {
        val watchdog = CaptureHoldWatchdog()
        watchdog.setHoldActive(true)

        assertNull(watchdog.deadlineElapsedMs())
        assertTrue(watchdog.isLiveForHold(10_000L))
        assertFalse(watchdog.shouldExpire(10_000L))
    }

    private fun metadata(sessionId: Long, sequence: Long, arrival: Long) =
        CaptureFrameMetadata(sessionId, sequence, arrival, 100, 200)
}
