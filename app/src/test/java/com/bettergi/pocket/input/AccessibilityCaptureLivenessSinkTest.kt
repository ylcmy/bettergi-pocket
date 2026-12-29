package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureLivenessEvent
import com.bettergi.pocket.capture.CaptureSessionInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class AccessibilityCaptureLivenessSinkTest {
    @Test
    fun `bridge failure stops deliveries and reports loss once until reset`() {
        val attempted = ArrayList<CaptureLivenessEvent>()
        var failures = 0
        val sink = AccessibilityCaptureLivenessSink(
            deliver = { event ->
                attempted += event
                false
            },
            onBridgeLost = { failures += 1 },
        )

        sink.onEvent(CaptureLivenessEvent.SessionStarted(CaptureSessionInfo(1L, 100, 200, 10L)))
        sink.onEvent(CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 1L, 20L, 100, 200)))

        assertEquals(1, attempted.size)
        assertEquals(1, failures)
        sink.reset()
        sink.onEvent(CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 2L, 30L, 100, 200)))
        assertEquals(2, attempted.size)
        assertEquals(2, failures)
    }

    @Test
    fun `bridge exception is treated as connection loss`() {
        var failures = 0
        val sink = AccessibilityCaptureLivenessSink(
            deliver = { error("binder died") },
            onBridgeLost = { failures += 1 },
        )

        sink.onEvent(CaptureLivenessEvent.SessionStarted(CaptureSessionInfo(1L, 100, 200, 10L)))

        assertEquals(1, failures)
    }
}
