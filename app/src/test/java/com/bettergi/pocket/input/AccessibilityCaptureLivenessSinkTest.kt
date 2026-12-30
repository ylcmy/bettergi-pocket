package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureLivenessEvent
import com.bettergi.pocket.capture.CaptureSessionInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class AccessibilityCaptureLivenessSinkTest {
    @Test
    fun `failed visibility veto stops immediately and precedes later heartbeats`() {
        val veto = CaptureLivenessEvent.Visibility(1L, false)
        val frame = CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 2L, 20L, 100, 200))
        val delivered = mutableListOf<CaptureLivenessEvent>()
        var losses = 0
        var blocked = true
        val sink = AccessibilityCaptureLivenessSink(
            deliver = {
                if (blocked && it == veto) CaptureLivenessDelivery.RETRYABLE_FAILURE
                else CaptureLivenessDelivery.DELIVERED.also { _ -> delivered += it }
            },
            onBridgeLost = { losses++ },
        )
        sink.onEvent(veto)
        assertEquals(1, losses)
        sink.onEvent(frame)
        assertEquals(emptyList<CaptureLivenessEvent>(), delivered)
        blocked = false
        sink.onEvent(frame)
        assertEquals(listOf(veto, frame), delivered)
        assertEquals(1, losses)
    }

    @Test
    fun `transient rpc failure does not suppress the next liveness frame`() {
        val attempted = ArrayList<CaptureLivenessEvent>()
        val results = ArrayDeque(
            listOf(
                CaptureLivenessDelivery.RETRYABLE_FAILURE,
                CaptureLivenessDelivery.DELIVERED,
            ),
        )
        var losses = 0
        val sink = AccessibilityCaptureLivenessSink(
            deliver = { event ->
                attempted += event
                results.removeFirst()
            },
            onBridgeLost = { losses += 1 },
        )

        sink.onEvent(CaptureLivenessEvent.SessionStarted(CaptureSessionInfo(1L, 100, 200, 10L)))
        sink.onEvent(CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 1L, 20L, 100, 200)))

        assertEquals(2, attempted.size)
        assertEquals(0, losses)
    }

    @Test
    fun `connection loss is reported once and a successful frame restores delivery`() {
        val attempted = ArrayList<CaptureLivenessEvent>()
        val results = ArrayDeque(
            listOf(
                CaptureLivenessDelivery.CONNECTION_LOST,
                CaptureLivenessDelivery.CONNECTION_LOST,
                CaptureLivenessDelivery.DELIVERED,
                CaptureLivenessDelivery.CONNECTION_LOST,
            ),
        )
        val lossCounts = ArrayList<Int>()
        var losses = 0
        val sink = AccessibilityCaptureLivenessSink(
            deliver = { event ->
                attempted += event
                results.removeFirst()
            },
            onBridgeLost = { lossCounts += ++losses },
        )

        sink.onEvent(CaptureLivenessEvent.SessionStarted(CaptureSessionInfo(1L, 100, 200, 10L)))
        assertEquals(listOf(1), lossCounts)
        sink.onEvent(CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 1L, 20L, 100, 200)))
        assertEquals("still-lost attempts must not repeat the loss callback", listOf(1), lossCounts)
        sink.onEvent(CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 2L, 30L, 100, 200)))
        sink.onEvent(CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 3L, 40L, 100, 200)))

        assertEquals(4, attempted.size)
        assertEquals(listOf(1, 2), lossCounts)
    }

    @Test
    fun `delivery exception is retryable and the next frame can recover`() {
        var failOnce = true
        var attempts = 0
        var losses = 0
        val sink = AccessibilityCaptureLivenessSink(
            deliver = {
                attempts += 1
                if (failOnce) {
                    failOnce = false
                    error("transient binder failure")
                }
                CaptureLivenessDelivery.DELIVERED
            },
            onBridgeLost = { losses += 1 },
        )

        sink.onEvent(CaptureLivenessEvent.SessionStarted(CaptureSessionInfo(1L, 100, 200, 10L)))
        sink.onEvent(CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 1L, 20L, 100, 200)))

        assertEquals(2, attempts)
        assertEquals(0, losses)
    }

    @Test
    fun `reset allows a fresh loss notification after forced reconnect handling`() {
        var attempts = 0
        var losses = 0
        val sink = AccessibilityCaptureLivenessSink(
            deliver = {
                attempts += 1
                CaptureLivenessDelivery.CONNECTION_LOST
            },
            onBridgeLost = { losses += 1 },
        )

        sink.onEvent(CaptureLivenessEvent.SessionStarted(CaptureSessionInfo(1L, 100, 200, 10L)))
        sink.onEvent(CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 1L, 20L, 100, 200)))
        assertEquals(1, losses)
        sink.reset()
        sink.onEvent(CaptureLivenessEvent.Frame(CaptureFrameMetadata(1L, 2L, 30L, 100, 200)))

        assertEquals(3, attempts)
        assertEquals(2, losses)
    }
}
