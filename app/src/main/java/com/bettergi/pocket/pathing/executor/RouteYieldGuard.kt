package com.bettergi.pocket.pathing.executor

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.pathing.common.Point2f
import com.bettergi.pocket.pathing.input.GameInput
import com.bettergi.pocket.pathing.model.RouteAbortException
import com.bettergi.pocket.pathing.vision.AnomalyCloseTarget
import com.bettergi.pocket.pathing.vision.PathingVision
import org.opencv.core.Mat

internal enum class RouteScene {
    World,
    Protection,
    Dialogue,
    Unknown,
}

internal data class RouteObservation(
    val scene: RouteScene,
    val bigMap: Boolean = false,
    val closeTarget: AnomalyCloseTarget? = null,
)

internal data class GuardedFrame(
    val frame: CapturedBgrFrame,
    val observation: RouteObservation,
    val yielded: Boolean,
    val groundFix: Point2f? = null,
)

/** 路线动作前按保护界面、剧情、主界面的顺序判断；命中后先撤销并确认释放输入。 */
internal class RouteYieldGuard(
    private val runtime: PathingRuntime,
    private val input: GameInput,
    private val vision: PathingVision,
    private val log: (String) -> Unit,
    private val nowMs: () -> Long,
) {
    private var segmentCloseRequests = 0

    fun beginSegment() {
        segmentCloseRequests = 0
    }

    fun observe(frame: Mat): RouteObservation {
        if (vision.isInBigMap(frame)) return RouteObservation(RouteScene.Protection, bigMap = true)
        val close = vision.anomalyCloseTarget(frame)
        if (close != null) {
            return RouteObservation(RouteScene.Protection, closeTarget = close)
        }
        if (vision.inDialogue(frame)) return RouteObservation(RouteScene.Dialogue)
        if (!vision.isInMainUi(frame)) return RouteObservation(RouteScene.Unknown)
        return RouteObservation(RouteScene.World)
    }

    fun nextGuardedFrame(): GuardedFrame = checkNotNull(nextGuardedFrame(LocationReport.FRESH_FRAME_TIMEOUT_MS, false))

    fun nextGuardedFrame(timeoutMs: Long, allowTimeout: Boolean): GuardedFrame? {
        var current = revokeOnFailure {
            val frame = runtime.nextFrameInSession(timeoutMs, rejectStale = true)
            if (frame == null) {
                runtime.checkActive()
                if (!allowTimeout || !runtime.isCapturing()) {
                    throw RouteAbortException("路线执行时取帧失败，地图追踪已终止。")
                }
            }
            frame
        } ?: return null
        var yielded = false
        var closeAttempts = 0
        var lastClose: AnomalyCloseTarget? = null
        while (true) {
            val observation = observe(current.bgr)
            when (observation.scene) {
                RouteScene.World -> return GuardedFrame(current, observation, yielded)
                RouteScene.Unknown -> {
                    revokeAndRelease(current)
                    throw RouteAbortException("当前页面无法确认，地图追踪已终止。")
                }
                RouteScene.Protection -> {
                    revokeAndRelease(current)
                    if (observation.bigMap || observation.closeTarget == null) {
                        throw RouteAbortException("当前为大地图或受保护界面，地图追踪已终止。")
                    }
                    if (segmentCloseRequests >= MAX_SEGMENT_REQUESTS || closeAttempts >= MAX_CLOSE_ATTEMPTS ||
                        lastClose?.sameRegion(observation.closeTarget) == true
                    ) {
                        throw RouteAbortException("异常界面未关闭，地图追踪已终止。")
                    }
                    val close = confirmTarget(observation.closeTarget, lastClose)
                    closeAttempts++
                    lastClose = close
                    yielded = true
                    log("检测到异常界面，已释放路线输入，点击关闭")
                    current = withReopenedPermit {
                        runtime.checkActive()
                        segmentCloseRequests++
                        val tapped = input.tapNative(close.x, close.y)
                        if (!tapped.succeeded) {
                            throw RouteAbortException("关闭异常界面失败，地图追踪已终止。")
                        }
                        input.releaseAll()
                        afterClose()
                    }
                }
                RouteScene.Dialogue -> {
                    revokeAndRelease(current)
                    yielded = true
                    log("进入剧情，已释放路线输入，自动点击直到结束")
                    current = withReopenedPermit {
                        val next = autoSkip()
                        try {
                            input.releaseAll()
                        } catch (error: Throwable) {
                            next.bgr.release()
                            throw error
                        }
                        next
                    }
                }
            }
        }
    }

    private fun afterClose(): CapturedBgrFrame {
        val settledAt = nowMs() + SETTLE_MS
        val deadline = settledAt + VERIFY_MS
        runtime.delay(SETTLE_MS)
        while (true) {
            runtime.checkActive()
            val remaining = deadline - nowMs()
            if (remaining <= 0) break
            val frame = runtime.nextFrameInSession(remaining) ?: break
            val now = nowMs()
            if (now <= deadline && frame.arrivalElapsedMs in settledAt..now) return frame
            frame.bgr.release()
            if (now >= deadline) break
            runtime.delay(minOf(LocationReport.FRAME_INTERVAL_MS, deadline - now))
        }
        throw RouteAbortException("异常界面关闭后核验超时，地图追踪已终止。")
    }

    private fun confirmTarget(expected: AnomalyCloseTarget, previous: AnomalyCloseTarget?): AnomalyCloseTarget {
        val releasedAt = nowMs()
        fun readTarget(earliest: Long, first: AnomalyCloseTarget? = null): Pair<AnomalyCloseTarget, Long> {
            val deadline = nowMs() + LocationReport.FRESH_FRAME_TIMEOUT_MS
            while (true) {
                val remaining = deadline - nowMs()
                if (remaining <= 0) break
                val frame = nextFrame("确认异常界面时", remaining)
                try {
                    val now = nowMs()
                    if (now > deadline || frame.arrivalElapsedMs > now) break
                    val target = observe(frame.bgr).closeTarget ?: break
                    if (!expected.sameRegion(target) || previous?.sameRegion(target) == true ||
                        first?.sameRegion(target) == false
                    ) break
                    if (frame.arrivalElapsedMs >= earliest) return target to frame.arrivalElapsedMs
                } finally {
                    frame.bgr.release()
                }
                runtime.delay(minOf(LocationReport.FRAME_INTERVAL_MS, deadline - nowMs()))
            }
            throw RouteAbortException("异常关闭目标无法确认，地图追踪已终止。")
        }
        val (first, arrival) = readTarget(releasedAt + 1)
        runtime.delay(CONFIRM_MS)
        val (second) = readTarget(arrival + CONFIRM_MS, first)
        return second
    }

    private fun AnomalyCloseTarget.sameRegion(other: AnomalyCloseTarget) =
        kind == other.kind && kotlin.math.abs(x - other.x) <= REGION_PX && kotlin.math.abs(y - other.y) <= REGION_PX

    private fun autoSkip(): CapturedBgrFrame {
        var missed = 0
        while (!runtime.cancelled && missed <= 10) {
            val frame = nextFrame("剧情处理期间")
            val observation = observe(frame.bgr)
            if (observation.scene == RouteScene.Protection) return frame
            try {
                if (observation.scene == RouteScene.Unknown) {
                    throw RouteAbortException("剧情处理期间页面无法确认，地图追踪已终止。")
                }
                if (observation.scene == RouteScene.Dialogue) {
                    missed = 0
                    val option = vision.lastDialogueOption(frame.bgr)
                    runtime.checkActive()
                    if (option != null && !input.tapNative(option.first, option.second).succeeded) {
                        throw RouteAbortException("剧情选项点击失败，地图追踪已终止。")
                    }
                } else {
                    missed++
                }
            } finally {
                frame.bgr.release()
            }
            runtime.delay(210)
        }
        return nextFrame("剧情处理结束后")
    }

    private fun nextFrame(reason: String, timeoutMs: Long = LocationReport.FRESH_FRAME_TIMEOUT_MS): CapturedBgrFrame {
        return runtime.nextFrameInSession(timeoutMs)
            ?: throw RouteAbortException("${reason}取帧失败，地图追踪已终止。")
    }

    private fun revokeAndRelease(frame: CapturedBgrFrame) {
        try {
            input.revokeOrFail()
        } finally {
            frame.bgr.release()
        }
    }

    private inline fun withReopenedPermit(action: () -> CapturedBgrFrame): CapturedBgrFrame {
        runtime.checkActive()
        if (!input.reopenRouteActions()) {
            throw RouteAbortException("无法恢复输入许可，地图追踪已终止。")
        }
        return revokeOnFailure(action)
    }

    private inline fun <T> revokeOnFailure(action: () -> T): T =
        try {
            action()
        } catch (error: Throwable) {
            input.revokeOrFail()
            throw error
        }

    private companion object {
        // 待手机样本标定，生产识别默认关闭。
        const val REGION_PX = 16
        const val CONFIRM_MS = 200L
        const val SETTLE_MS = 500L
        const val VERIFY_MS = 1500L
        const val MAX_CLOSE_ATTEMPTS = 2
        const val MAX_SEGMENT_REQUESTS = 3
    }
}
