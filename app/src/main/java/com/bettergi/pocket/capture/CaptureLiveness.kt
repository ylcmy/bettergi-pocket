package com.bettergi.pocket.capture

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

data class CaptureSessionInfo(
    val sessionId: Long,
    val width: Int,
    val height: Int,
    val startedElapsedMs: Long,
)

data class CaptureFrameMetadata(
    val sessionId: Long,
    val sequence: Long,
    val arrivalElapsedMs: Long,
    val width: Int,
    val height: Int,
)

enum class CaptureStopReason {
    STOPPED,
    EXTERNAL,
    RESIZED,
    ROTATED,
    QUEUE_RECOVERED,
    RECONNECTED,
    FAILED,
}

sealed interface CaptureLivenessEvent {
    data class SessionStarted(val session: CaptureSessionInfo) : CaptureLivenessEvent
    data class Visibility(val sessionId: Long, val visible: Boolean) : CaptureLivenessEvent
    data class Frame(val metadata: CaptureFrameMetadata) : CaptureLivenessEvent
    data class SessionStopped(
        val sessionId: Long,
        val reason: CaptureStopReason,
        val stoppedElapsedMs: Long,
    ) : CaptureLivenessEvent
}

data class CaptureSessionSnapshot(
    val session: CaptureSessionInfo? = null,
    val lastFrame: CaptureFrameMetadata? = null,
) {
    val running: Boolean get() = session != null
}

fun interface CaptureLivenessSink {
    fun onEvent(event: CaptureLivenessEvent)

    companion object {
        val NONE = CaptureLivenessSink {}
    }
}

internal class CaptureSessionTimeline(
    private val nowElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val newSessionId: () -> Long = defaultSessionIds(),
) {
    private var session: CaptureSessionInfo? = null
    private var lastFrame: CaptureFrameMetadata? = null
    private var lastSourceTimestampNanos: Long? = null
    private var latestElapsedMs = Long.MIN_VALUE

    fun start(width: Int, height: Int): CaptureLivenessEvent.SessionStarted {
        val started = CaptureSessionInfo(
            sessionId = newSessionId(),
            width = width,
            height = height,
            startedElapsedMs = monotonicNow(),
        )
        session = started
        lastFrame = null
        lastSourceTimestampNanos = null
        return CaptureLivenessEvent.SessionStarted(started)
    }

    fun acceptSourceFrame(
        sourceTimestampNanos: Long,
        width: Int,
        height: Int,
    ): CaptureLivenessEvent.Frame? {
        val current = session ?: return null
        if (width <= 0 || height <= 0) return null
        val previousTimestamp = lastSourceTimestampNanos
        // A zero timestamp carries no identity; rely on the sole ImageReader callback in that case.
        if (sourceTimestampNanos > 0L && previousTimestamp != null &&
            sourceTimestampNanos <= previousTimestamp
        ) {
            return null
        }
        val metadata = CaptureFrameMetadata(
            sessionId = current.sessionId,
            sequence = (lastFrame?.sequence ?: 0L) + 1L,
            arrivalElapsedMs = monotonicNow(),
            width = width,
            height = height,
        )
        lastFrame = metadata
        if (sourceTimestampNanos > 0L) lastSourceTimestampNanos = sourceTimestampNanos
        return CaptureLivenessEvent.Frame(metadata)
    }

    fun stop(
        reason: CaptureStopReason,
        stoppedElapsedMs: Long = monotonicNow(),
    ): CaptureLivenessEvent.SessionStopped? {
        val current = session ?: return null
        val stoppedAt = maxOf(stoppedElapsedMs, latestElapsedMs)
        latestElapsedMs = stoppedAt
        session = null
        lastFrame = null
        lastSourceTimestampNanos = null
        return CaptureLivenessEvent.SessionStopped(
            sessionId = current.sessionId,
            reason = reason,
            stoppedElapsedMs = stoppedAt,
        )
    }

    fun currentSession(): CaptureSessionInfo? = session

    fun currentFrame(): CaptureFrameMetadata? = lastFrame

    fun snapshot(): CaptureSessionSnapshot = CaptureSessionSnapshot(session, lastFrame)

    private fun monotonicNow(): Long {
        val observed = nowElapsedMs()
        if (observed > latestElapsedMs) latestElapsedMs = observed
        return latestElapsedMs
    }

    private companion object {
        val nextSessionId = AtomicLong(SystemClock.elapsedRealtimeNanos())

        fun defaultSessionIds(): () -> Long = { nextSessionId.getAndIncrement() }
    }
}
