package com.bettergi.pocket.capture

internal class CaptureReaderSlot<T : Any>(
    private val closeResource: (T) -> Unit,
) {
    var current: T? = null
        private set

    fun adopt(resource: T) {
        val previous = current
        current = resource
        if (previous != null && previous !== resource) closeQuietly(previous)
    }

    fun replace(
        timeline: CaptureSessionTimeline,
        width: Int,
        height: Int,
        reason: CaptureStopReason,
        create: () -> T,
        install: (T) -> Unit,
    ): List<CaptureLivenessEvent>? {
        if (current == null) return null
        val replacement = try {
            create()
        } catch (_: Throwable) {
            return null
        }
        return try {
            install(replacement)
            val events = ArrayList<CaptureLivenessEvent>(2)
            timeline.stop(reason)?.let(events::add)
            events += timeline.start(width, height)
            val previous = current
            current = replacement
            if (previous != null) closeQuietly(previous)
            events
        } catch (_: Throwable) {
            closeQuietly(replacement)
            null
        }
    }

    fun closeCurrent() {
        val resource = current ?: return
        current = null
        closeQuietly(resource)
    }

    private fun closeQuietly(resource: T) {
        try {
            closeResource(resource)
        } catch (_: Throwable) {
        }
    }
}
