package com.bettergi.pocket.pathing.executor

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.input.ForegroundReason
import com.bettergi.pocket.input.ForegroundState
import com.bettergi.pocket.input.ForegroundStatus
import com.bettergi.pocket.pathing.common.Point2f
import com.bettergi.pocket.pathing.input.GameInput
import com.bettergi.pocket.pathing.input.TouchReleaseException
import com.bettergi.pocket.pathing.model.RouteAbortException
import com.bettergi.pocket.pathing.navigation.Navigation
import java.util.concurrent.CancellationException

/** 一次路线批次共用，路径段重试和换路线均不重置。 */
class ForegroundReview(
    private val client: String,
    private val connection: String,
    private val now: () -> Long,
    private val foreground: () -> ForegroundState,
) {
    private var walkingSince: Long? = null
    @Volatile
    private var firstUnknown: Long? = null

    @Synchronized
    fun notifyUnknown(at: Long): Boolean {
        val since = walkingSince ?: return false
        if (at !in since..now()) return false
        firstUnknown = minOf(firstUnknown ?: at, at)
        return true
    }

    internal fun observeUnknown(state: ForegroundState) = canWait(state) && notifyUnknown(state.observedAtElapsedMs)

    internal fun afterWalk(
        runtime: PathingRuntime,
        input: GameInput,
        previous: CapturedBgrFrame,
        interval: Long,
        eligible: Boolean,
        locateGround: (CapturedBgrFrame) -> Point2f?,
    ): GuardedFrame? {
        if (!eligible || firstUnknown != null) {
            if (!matches(foreground())) abort()
            runtime.delay(interval)
            if (!matches(foreground())) abort()
            return null
        }
        synchronized(this) { walkingSince = now() }
        try {
            fun observe() {
                val state = foreground()
                if (!matches(state) && !observeUnknown(state)) abort()
            }
            observe()
            if (firstUnknown == null) runtime.delay(interval)
            observe()
            synchronized(this) {
                if (firstUnknown == null) {
                    walkingSince = null
                    return null
                }
            }
            return recover(runtime, input, previous, locateGround)
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            abort()
        } finally {
            synchronized(this) { walkingSince = null }
        }
    }

    private fun recover(
        runtime: PathingRuntime,
        input: GameInput,
        previous: CapturedBgrFrame,
        locateGround: (CapturedBgrFrame) -> Point2f?,
    ): GuardedFrame {
        fun remaining(): Long {
            runtime.delay(0)
            val elapsed = now() - checkNotNull(firstUnknown)
            if (elapsed !in 0L until 1000L) abort()
            return 1000L - elapsed
        }
        if (!input.revokeRouteActions(remaining())) throw TouchReleaseException()
        while (true) {
            val left = remaining()
            val state = foreground()
            if (matches(state)) break
            if (!canWait(state)) abort()
            runtime.delay(minOf(left, 25L))
        }
        // 前台恢复后再失焦必须终止批次，不能沿用本次复核。
        synchronized(this) { walkingSince = null }
        Navigation.reset()
        val baseline = now()
        var sequence = previous.sequence
        repeat(2) { index ->
            val frame = runtime.nextFrame(remaining()) ?: abort()
            var retained = false
            try {
                if (frame.sessionId != previous.sessionId || frame.sequence <= sequence ||
                    frame.arrivalElapsedMs <= baseline || frame.arrivalElapsedMs > now() ||
                    !matches(foreground())) abort()
                sequence = frame.sequence
                val point = locateGround(frame) ?: abort()
                if (!matches(foreground())) abort()
                remaining()
                if (index == 1) {
                    if (!input.reopenRouteActions()) abort()
                    try {
                        if (!matches(foreground())) abort()
                        remaining()
                    } catch (e: Exception) {
                        if (!input.revokeRouteActions()) throw TouchReleaseException()
                        throw e
                    }
                    retained = true
                    return GuardedFrame(frame, RouteObservation(RouteScene.World), true, point)
                }
            } finally {
                if (!retained) frame.bgr.release()
            }
        }
        abort()
    }

    private fun matches(state: ForegroundState) = state.connectionId == connection &&
        state.status == ForegroundStatus.FOREGROUND && state.packageName == client

    private fun canWait(state: ForegroundState) = state.connectionId == connection &&
        state.status == ForegroundStatus.UNKNOWN && state.reasonCode != ForegroundReason.LOCK_SCREEN &&
        state.reasonCode != ForegroundReason.NOT_CONNECTED

    private fun abort(): Nothing = throw RouteAbortException("前台复核失败，地图追踪已终止。")
}
