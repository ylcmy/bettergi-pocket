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

    private var pendingVeto: CaptureLivenessEvent.Visibility? = null

    @Synchronized
    override fun onEvent(event: CaptureLivenessEvent) {
        // 旧的可见性否决必须先送达，后续心跳不能刷新旧的前台证据。
        if (event is CaptureLivenessEvent.Frame || event is CaptureLivenessEvent.Visibility) {
            pendingVeto?.let { if (!send(it)) return }
        }
        send(event)
    }

    private fun send(event: CaptureLivenessEvent): Boolean {
        val delivery = try {
            deliver(event)
        } catch (_: RuntimeException) {
            CaptureLivenessDelivery.RETRYABLE_FAILURE
        }
        if (delivery == CaptureLivenessDelivery.DELIVERED) {
            connectionLost = false
            pendingVeto = null
            return true
        }
        if (event is CaptureLivenessEvent.Visibility && !event.visible) pendingVeto = event
        if (!connectionLost && (pendingVeto != null || delivery == CaptureLivenessDelivery.CONNECTION_LOST)) {
            connectionLost = true
            onBridgeLost()
        }
        return false
    }

    @Synchronized
    fun reset() {
        connectionLost = false
    }
}
