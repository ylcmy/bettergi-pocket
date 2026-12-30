package com.bettergi.pocket.pathing.executor

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.pathing.common.Point2f
import com.bettergi.pocket.pathing.input.GameInput
import com.bettergi.pocket.pathing.input.TouchReleaseException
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
) {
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

    fun guard(initial: CapturedBgrFrame): GuardedFrame {
        var current = initial
        var yielded = false
        var closeAttempts = 0
        var lastCloseTarget: Pair<Int, Int>? = null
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
                    val close = observation.closeTarget
                    val point = close.x to close.y
                    if (point == lastCloseTarget || closeAttempts >= MAX_CLOSE_ATTEMPTS) {
                        throw RouteAbortException("异常界面未关闭，地图追踪已终止。")
                    }
                    closeAttempts++
                    lastCloseTarget = point
                    yielded = true
                    log("检测到异常界面，已释放路线输入，点击关闭")
                    runtime.checkActive()
                    if (!input.reopenRouteActions()) {
                        throw RouteAbortException("无法恢复输入许可，地图追踪已终止。")
                    }
                    try {
                        runtime.checkActive()
                        val tapped = input.tapNative(close.x, close.y)
                        if (!tapped.succeeded) {
                            throw RouteAbortException("关闭异常界面失败，地图追踪已终止。")
                        }
                        input.releaseAll()
                        runtime.delay(1000)
                        current = nextFrame("异常界面处理")
                    } catch (error: Throwable) {
                        abortReopenedPermit(error)
                    }
                }
                RouteScene.Dialogue -> {
                    revokeAndRelease(current)
                    yielded = true
                    log("进入剧情，已释放路线输入，自动点击直到结束")
                    runtime.checkActive()
                    if (!input.reopenRouteActions()) {
                        throw RouteAbortException("无法恢复输入许可，地图追踪已终止。")
                    }
                    val next = try {
                        autoSkip()
                    } catch (error: Throwable) {
                        abortReopenedPermit(error)
                    }
                    try {
                        input.releaseAll()
                    } catch (error: Throwable) {
                        next.bgr.release()
                        abortReopenedPermit(error)
                    }
                    current = next
                }
            }
        }
    }

    private fun autoSkip(): CapturedBgrFrame {
        var missed = 0
        while (!runtime.cancelled && missed <= 10) {
            val frame = runtime.nextFrameInSession(LocationReport.FRESH_FRAME_TIMEOUT_MS)
                ?: throw RouteAbortException("剧情处理期间取帧失败，地图追踪已终止。")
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
        return runtime.nextFrameInSession(LocationReport.FRESH_FRAME_TIMEOUT_MS)
            ?: throw RouteAbortException("剧情处理结束后取帧失败，地图追踪已终止。")
    }

    private fun nextFrame(reason: String): CapturedBgrFrame {
        return runtime.nextFrameInSession(LocationReport.FRESH_FRAME_TIMEOUT_MS)
            ?: throw RouteAbortException("${reason}后取帧失败，地图追踪已终止。")
    }

    private fun revokeAndRelease(frame: CapturedBgrFrame) {
        try {
            if (!input.revokeRouteActions()) throw TouchReleaseException()
        } finally {
            frame.bgr.release()
        }
    }

    private fun abortReopenedPermit(error: Throwable): Nothing {
        if (!input.revokeRouteActions()) throw TouchReleaseException()
        throw error
    }

    private companion object {
        const val MAX_CLOSE_ATTEMPTS = 2
    }
}
