package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureSessionInfo

internal fun interface CaptureDeadlineScheduler {
    fun post(delayMs: Long, task: () -> Unit): CaptureScheduledTask
}

internal fun interface CaptureScheduledTask {
    fun cancel()
}

internal class CaptureLivenessCoordinator(
    private val nowElapsedMs: () -> Long,
    private val scheduler: CaptureDeadlineScheduler,
    private val onStalled: (String) -> Unit,
    private val watchdog: CaptureHoldWatchdog = CaptureHoldWatchdog(),
) {
    private var scheduled: CaptureScheduledTask? = null
    private var deadlineGeneration = 0L

    @Synchronized
    fun onSessionStarted(info: CaptureSessionInfo): Boolean {
        if (!watchdog.onSessionStarted(info)) return false
        cancelLocked()
        return true
    }

    @Synchronized
    fun onFrame(metadata: CaptureFrameMetadata): Boolean {
        if (!watchdog.onFrame(metadata)) return false
        scheduleLocked()
        return true
    }

    @Synchronized
    fun onSessionStopped(sessionId: Long): Boolean {
        if (!watchdog.onSessionStopped(sessionId)) return false
        cancelLocked()
        return true
    }

    @Synchronized
    fun onHoldChanged(active: Boolean) {
        watchdog.setHoldActive(active)
        if (active) scheduleLocked() else cancelLocked()
    }

    @Synchronized
    fun isLive(): Boolean = watchdog.isLiveForHold(nowElapsedMs())

    @Synchronized
    fun allowsRealtimeAction(
        envelope: RealtimeActionEnvelope,
        nowElapsedMs: Long,
    ): Boolean = watchdog.allowsRealtimeAction(envelope, nowElapsedMs) &&
        envelope.grant?.allows(envelope) == true

    @Synchronized
    fun reset() {
        cancelLocked()
        watchdog.reset()
    }

    @Synchronized
    fun deadlineElapsedMs(): Long? = watchdog.deadlineElapsedMs()

    @Synchronized
    private fun onDeadline(generation: Long) {
        if (generation != deadlineGeneration) return
        scheduled = null
        val now = nowElapsedMs()
        if (!watchdog.shouldExpire(now)) {
            scheduleLocked()
            return
        }
        watchdog.setHoldActive(false)
        onStalled("屏幕采集超时")
    }

    private fun scheduleLocked() {
        cancelLocked()
        val deadline = watchdog.deadlineElapsedMs() ?: return
        val now = nowElapsedMs()
        val delay = if (now > deadline) 0L else deadline - now + 1L
        val generation = deadlineGeneration
        scheduled = scheduler.post(delay.coerceAtLeast(0L)) { onDeadline(generation) }
    }

    private fun cancelLocked() {
        deadlineGeneration += 1L
        scheduled?.cancel()
        scheduled = null
    }
}
