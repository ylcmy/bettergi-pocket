package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureLivenessEvent
import com.bettergi.pocket.capture.CaptureLivenessSink

internal enum class CaptureLivenessDelivery {
    DELIVERED,
    RETRYABLE_FAILURE,
    CONNECTION_LOST,
}

internal class AccessibilityCaptureLivenessSink(
    private val deliver: (CaptureLivenessEvent) -> CaptureLivenessDelivery,
    private val onBridgeLost: () -> Unit,
) : CaptureLivenessSink {
    private var connectionLost = false

    @Synchronized
    override fun onEvent(event: CaptureLivenessEvent) {
        val delivery = try {
            deliver(event)
        } catch (_: RuntimeException) {
            CaptureLivenessDelivery.RETRYABLE_FAILURE
        }
        when (delivery) {
            CaptureLivenessDelivery.DELIVERED -> connectionLost = false
            CaptureLivenessDelivery.RETRYABLE_FAILURE -> Unit
            CaptureLivenessDelivery.CONNECTION_LOST -> {
                if (!connectionLost) {
                    connectionLost = true
                    onBridgeLost()
                }
            }
        }
    }

    @Synchronized
    fun reset() {
        connectionLost = false
    }
}
