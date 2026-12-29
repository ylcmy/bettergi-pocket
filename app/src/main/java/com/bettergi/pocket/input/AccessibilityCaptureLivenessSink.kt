package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureLivenessEvent
import com.bettergi.pocket.capture.CaptureLivenessSink

internal class AccessibilityCaptureLivenessSink(
    private val deliver: (CaptureLivenessEvent) -> Boolean,
    private val onBridgeLost: () -> Unit,
) : CaptureLivenessSink {
    private var available = true

    @Synchronized
    override fun onEvent(event: CaptureLivenessEvent) {
        if (!available) return
        val delivered = try {
            deliver(event)
        } catch (_: RuntimeException) {
            false
        }
        if (delivered) return
        available = false
        onBridgeLost()
    }

    @Synchronized
    fun reset() {
        available = true
    }
}
