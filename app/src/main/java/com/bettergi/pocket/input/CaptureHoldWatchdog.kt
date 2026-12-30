package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureSessionInfo

internal class CaptureHoldWatchdog(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private data class Session(
        val sessionId: Long,
        val startedElapsedMs: Long,
        val lastFrameElapsedMs: Long? = null,
        val lastSequence: Long = 0L,
    )

    private var session: Session? = null
    private var holdActive = false
    private val retiredSessionIds = LinkedHashSet<Long>()

    @Synchronized
    fun onSessionStarted(info: CaptureSessionInfo): Boolean {
        val current = session
        if (info.sessionId in retiredSessionIds) return false
        if (current != null &&
            current.sessionId != info.sessionId &&
            info.startedElapsedMs < current.startedElapsedMs
        ) {
            return false
        }
        if (current != null && current.sessionId != info.sessionId) {
            retire(current.sessionId)
        }
        session = Session(info.sessionId, info.startedElapsedMs)
        holdActive = false
        return true
    }

    @Synchronized
    fun onFrame(metadata: CaptureFrameMetadata): Boolean {
        val current = session ?: return false
        if (metadata.sessionId != current.sessionId) return false
        if (metadata.sequence <= current.lastSequence) return false
        if (metadata.arrivalElapsedMs < current.startedElapsedMs) return false
        val previous = current.lastFrameElapsedMs
        if (previous != null && metadata.arrivalElapsedMs < previous) return false
        session = current.copy(
            lastFrameElapsedMs = metadata.arrivalElapsedMs,
            lastSequence = metadata.sequence,
        )
        return true
    }

    @Synchronized
    fun onSessionStopped(sessionId: Long): Boolean {
        if (session?.sessionId != sessionId) return false
        retire(sessionId)
        session = null
        holdActive = false
        return true
    }

    @Synchronized
    fun setHoldActive(active: Boolean) {
        holdActive = active
    }

    @Synchronized
    fun deadlineElapsedMs(): Long? {
        val current = session ?: return null
        if (!holdActive) return null
        return (current.lastFrameElapsedMs ?: current.startedElapsedMs) + timeoutMs
    }

    @Synchronized
    fun isLiveForHold(nowElapsedMs: Long): Boolean {
        val current = session ?: return true
        val base = current.lastFrameElapsedMs ?: current.startedElapsedMs
        return nowElapsedMs <= base + timeoutMs
    }

    @Synchronized
    fun shouldExpire(nowElapsedMs: Long): Boolean {
        return session != null && holdActive && !isLiveForHold(nowElapsedMs)
    }

    @Synchronized
    fun allowsRealtimeAction(
        envelope: RealtimeActionEnvelope,
        nowElapsedMs: Long,
    ): Boolean {
        val current = session ?: return false
        if (envelope.captureSequence <= 0L) return false
        if (current.sessionId != envelope.captureSessionId) return false
        if (current.lastSequence != envelope.captureSequence) return false
        if (current.lastFrameElapsedMs != envelope.capturedAtElapsedMs) return false
        if (envelope.capturedAtElapsedMs > nowElapsedMs) return false
        return nowElapsedMs - envelope.capturedAtElapsedMs <= timeoutMs
    }

    @Synchronized
    fun reset() {
        session = null
        holdActive = false
        retiredSessionIds.clear()
    }

    private fun retire(sessionId: Long) {
        retiredSessionIds += sessionId
        while (retiredSessionIds.size > MAX_RETIRED_SESSIONS) {
            retiredSessionIds.remove(retiredSessionIds.first())
        }
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 500L
        const val MAX_RETIRED_SESSIONS = 32
    }
}
