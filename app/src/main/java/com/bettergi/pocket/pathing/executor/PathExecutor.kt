package com.bettergi.pocket.pathing.executor

import android.os.SystemClock
import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.GadgetTap
import com.bettergi.pocket.pathing.GameButton
import com.bettergi.pocket.pathing.common.Point2f
import com.bettergi.pocket.pathing.input.CameraControl
import com.bettergi.pocket.pathing.input.GameInput
import com.bettergi.pocket.pathing.input.InputResult
import com.bettergi.pocket.pathing.input.TouchReleaseException
import com.bettergi.pocket.pathing.map.SceneMap
import com.bettergi.pocket.pathing.map.MapManager
import com.bettergi.pocket.pathing.minimap.MiniMapLocator
import com.bettergi.pocket.pathing.model.HandledException
import com.bettergi.pocket.pathing.model.TeleportAbortException
import com.bettergi.pocket.pathing.model.MoveMode
import com.bettergi.pocket.pathing.model.NormalEndException
import com.bettergi.pocket.pathing.model.PathAction
import com.bettergi.pocket.pathing.model.PathingResult
import com.bettergi.pocket.pathing.model.PathingRoute
import com.bettergi.pocket.pathing.model.PathingRoutes
import com.bettergi.pocket.pathing.model.RetryException
import com.bettergi.pocket.pathing.model.RetryNoCountException
import com.bettergi.pocket.pathing.model.RouteAbortException
import com.bettergi.pocket.pathing.model.WaypointForTrack
import com.bettergi.pocket.pathing.model.WaypointKind
import com.bettergi.pocket.pathing.navigation.Navigation
import com.bettergi.pocket.pathing.settings.PathingSettings
import com.bettergi.pocket.pathing.tp.PathingTeleport
import com.bettergi.pocket.pathing.vision.GadgetState
import com.bettergi.pocket.pathing.vision.MotionStatus
import com.bettergi.pocket.pathing.vision.PathingVision
import com.bettergi.pocket.pathing.party.PathingParty
import java.math.BigDecimal
import java.util.concurrent.CancellationException
import kotlin.math.abs
import org.opencv.core.Mat

/**
 * 路线主循环。早期删除项（切队、回血、赶路、月卡、结束条件）不再进入循环；现已恢复队伍内切人和生存位战技。
 * 来源：BGI `PathExecutor`。
 */
class PathExecutor(
    private val runtime: PathingRuntime,
    private val input: GameInput,
    private val locator: MiniMapLocator,
    private val settings: PathingSettings,
    private val vision: PathingVision,
    private val teleport: PathingTeleport,
    private val log: (String) -> Unit,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val party: PathingParty? = null,
    /** Debug 入口只请求一次实际脱离，正常路线默认关闭；仍在同一条路线线程内执行。 */
    private val requestRecovery: () -> Boolean = { false },
    private val map: SceneMap? = null,
    private val setTeleportPosition: (Float, Float) -> Unit = Navigation::setPrevPosition,
    private val positionProbe: ((CapturedBgrFrame, WaypointForTrack) -> Point2f)? = null,
) {
    private val rotate = CameraRotateTask(runtime, input, locator, log)
    private val trap = TrapEscaper({ input.releaseAll() }, log)
    private val routeGuard = RouteYieldGuard(runtime, input, vision, log, nowMs)

    private var inTrap = 0
    private var skipping = false
    private var resumeSegment = -1
    private var resumePoint = -1
    private var activePoint = 0
    private var activeWaypoint: WaypointForTrack? = null
    private var previousPosition: Point2f? = null
    private var lastTakeoffMs: Long? = null
    var lastGadgetAtMs: Long? = null
        private set
    private val gadgetSkipReasons = mutableSetOf<String>()
    private var lastPickupAtMs = 0L
    private var pickupWarned = false
    private var routeActions: Set<PathAction> = emptySet()

    init {
        party?.nextWorldFrame = { timeout, allowTimeout ->
            routeGuard.nextGuardedFrame(timeout, allowTimeout)?.let { checkWaypointWorld(checkNotNull(activeWaypoint), it) }
        }
    }

    fun execute(route: PathingRoute): PathingResult = input.withReleasedInput {
        try {
            executeRoute(route)
        } catch (e: TeleportAbortException) {
            PathingResult(false, e.message)
        } catch (e: RouteAbortException) {
            PathingResult(false, e.message ?: "地图追踪已终止。", abortBatch = true)
        }
    }

    private fun executeRoute(route: PathingRoute): PathingResult {
        if (route.waypoints.isEmpty()) {
            return PathingResult(false, "路线没有路径点，未执行。")
        }
        PathingRoutes.rejectionReason(route)?.let { return PathingResult(false, it) }
        gadgetSkipReasons.clear()
        routeActions = route.waypoints.mapNotNull { it.action }.toSet()
        if (routeActions.any { PathingParty.elementFor(it) != null } && party == null) {
            return PathingResult(false, "元素采集需要启用队伍识别")
        }

        val resolvedRoute = route.withMatchingMethod(settings.mapMatchingMethod)
        log("小地图匹配方式：${resolvedRoute.mapMatchMethod}")
        runtime.delay(100)
        val resolvedMap = map ?: run {
            // BGI 只在第一次加载，之后只重置上一位置。地图数据由调用方在整个任务结束时释放
            Navigation.warmUp(resolvedRoute.mapMatchMethod)
            MapManager.getMap(resolvedRoute.mapName, resolvedRoute.mapMatchMethod)
        }
        val segments = PathingRoutes.segment(resolvedRoute, resolvedMap)
        return runSegments(segments, resolvedMap)
    }

    private fun runSegments(
        segments: List<List<WaypointForTrack>>,
        map: SceneMap,
    ): PathingResult {
        var allCompleted = true
        var firstFailure: String? = null
        for (segmentIndex in segments.indices) {
            routeGuard.beginSegment()
            val gadgetRequests = mutableSetOf<Int>()
            var completed = false
            var segmentError: String? = null
            var attempt = 0
            while (attempt < PathingSettings.RETRY_TIMES && !runtime.cancelled) {
                try {
                    input.releaseAll()
                    activePoint = 0
                    val segment = segments[segmentIndex]
                    if (segment.first().kind != WaypointKind.Teleport) {
                        Navigation.setPrevPosition(segment.first().imageX.toFloat(), segment.first().imageY.toFloat())
                    }
                    for (pointIndex in segment.indices) {
                        activePoint = pointIndex
                        val waypoint = segment[pointIndex]
                        activeWaypoint = waypoint
                        closeSkipIfResumed(segmentIndex, pointIndex)
                        input.withReleasedInput {
                            if (waypoint.kind == WaypointKind.Teleport) {
                                if (segmentIndex > 0) {
                                    val previous = segments[segmentIndex - 1].last()
                                    val noDelay = previous.kind == WaypointKind.Teleport ||
                                        previous.action == PathAction.Fight ||
                                        previous.action == PathAction.NahidaCollect ||
                                        previous.action == PathAction.PickAround
                                    if (!noDelay) runtime.delay(1000)
                                }
                                withWaypointWorld(waypoint) { teleportTo(waypoint, map) }
                            } else {
                                if (party != null) {
                                    withWaypointWorld(waypoint) { party.prepare(routeActions) }
                                    party.consumeYielded()
                                }
                                beforeMove(waypoint)
                                if (waypoint.kind == WaypointKind.Orientation) {
                                    faceTo(waypoint)
                                } else if (waypoint.action != PathAction.UpDownGrabLeaf) {
                                    moveTo(waypoint, segment.getOrNull(pointIndex - 1))
                                }
                                if (waypoint.action == PathAction.StopFlying) {
                                    stopFlying(waypoint)
                                }
                                if (PathingRoutes.isTargetPoint(waypoint)) {
                                    moveCloseTo(waypoint)
                                    pickup(waypoint)
                                }
                                if (!waypoint.actionCode.isNullOrBlank() && !skipping) {
                                    afterMove(waypoint, gadgetRequests)
                                }
                            }
                        }
                    }
                    if (segment.last().kind != WaypointKind.Teleport) {
                        input.releaseAll()
                        log("路径段结束，停留拾取")
                        val endpoint = segment.last()
                        EndpointPickup.collect(runtime::delay) { pickup(endpoint) }
                    }
                    completed = true
                    break
                } catch (e: HandledException) {
                    segmentError = e.message
                    break
                } catch (e: NormalEndException) {
                    segmentError = e.message
                    log(e.message ?: "路线结束")
                    break
                } catch (e: RetryNoCountException) {
                    segmentError = e.message
                    startSkip(segmentIndex, activePoint)
                    log(e.message ?: "重试")
                } catch (e: RetryException) {
                    segmentError = e.message
                    startSkip(segmentIndex, activePoint)
                    log(e.message ?: "重试")
                    attempt++
                } finally {
                    input.releaseAll()
                }
            }
            allCompleted = allCompleted && completed
            if (!completed) {
                firstFailure = firstFailure ?: segmentError ?: "重试耗尽，当前路径段未完整执行。"
            }
        }
        val success = allCompleted && segments.isNotEmpty() && !runtime.cancelled
        return PathingResult(
            isSuccess = success,
            errorMessage = if (success) null else firstFailure ?: "地图追踪路线未完整执行。",
        )
    }

    private fun teleportTo(waypoint: WaypointForTrack, map: com.bettergi.pocket.pathing.map.SceneMap) {
        val arrived = teleport.tp(
            waypoint.gameX,
            waypoint.gameY,
            waypoint.mapName,
            force = waypoint.action == PathAction.ForceTp,
        )
        val image = map.convertGenshinMapCoordinatesToImageCoordinates(arrived)
        setTeleportPosition(image.x, image.y)
        runtime.delay(500)
        party?.invalidate()
    }

    private fun guardedTurn(waypoint: WaypointForTrack): Float? {
        val guarded = routeGuard.nextGuardedFrame()
        val miniMap = locator.extract(guarded.frame.bgr)
        try {
            val position = positionAndTime(guarded, miniMap, waypoint).point
            if (miniMap == null) return null
            val target = Navigation.getTargetOrientation(waypoint.imageX, waypoint.imageY, position)
            return rotate.rotateToApproach(target, miniMap)
        } finally {
            miniMap?.release()
            guarded.frame.bgr.release()
        }
    }

    private fun faceTo(waypoint: WaypointForTrack) {
        log("朝向点 ${format(waypoint.gameX)}, ${format(waypoint.gameY)}")
        var attempts = 0
        try {
            while (!runtime.cancelled && attempts <= 160) {
                val diff = guardedTurn(waypoint)
                if (diff == null || abs(diff) < 2f) {
                    runtime.delay(500)
                    return
                }
                attempts++
                runtime.delay(CameraControl.SWIPE_MS + 50)
            }
        } finally {
            input.releaseView()
        }
        log("视角转动到目标角度超时，停止转动")
        runtime.delay(500)
    }

    private fun checkMovementActive() {
        try {
            runtime.checkActive()
        } catch (e: CancellationException) {
            input.revokeOrFail()
            throw e
        }
    }

    private fun sprint(hold: Boolean) {
        checkMovementActive()
        val result = if (hold) input.holdButton(GameButton.Sprint) else input.tapButton(GameButton.Sprint)
        if (!result.succeeded) {
            input.revokeOrFail()
            throw RouteAbortException("冲刺派发失败，地图追踪已终止。")
        }
    }

    private fun moveTo(waypoint: WaypointForTrack, previousWaypoint: WaypointForTrack?) {
        log("走向 ${format(waypoint.gameX)}, ${format(waypoint.gameY)}")
        var position = Point2f.DEFAULT
        var extraMs = 0
        var started = nowMs()
        var lastRecord = started
        var sprintHeld = false
        var lastSprintAt = 0L
        val history = ArrayList<Point2f>()
        var stablePosition = Point2f.DEFAULT
        var farCount = 0
        var frame = 0
        var offAngleFrames = 0
        var offAngleSince = 0L
        var aligned = false
        var alignmentFrames = 0
        var walkPrepared = false
        var reviewed: GuardedFrame? = null
        val groundConfirmation = GroundConfirmation()
        var unknownSince: Long? = null
        fun releaseSprint() {
            if (!sprintHeld) return
            sprintHeld = false
            if (!input.releaseButton(GameButton.Sprint).succeeded) {
                input.revokeOrFail()
                throw TouchReleaseException()
            }
        }

        var recoveryInterrupted = false
        fun recoveryFix(guarded: GuardedFrame, miniMap: Mat?): Point2f? {
            if (guarded.yielded) {
                previousPosition = null
                groundConfirmation.invalidate()
            }
            if (vision.motionAvailable && !groundConfirmation.observe(guarded.frame, vision)) {
                // 让行后即使暂停回退，也必须先验证恢复帧的定位。
                if (guarded.yielded) positionAndTime(guarded, miniMap, waypoint)
                recoveryInterrupted = true
                return null
            }
            val sample = positionAndTime(guarded, miniMap, waypoint)
            checkMovementActive()
            if (vision.motionAvailable && !runtime.isLatestFrame(guarded.frame)) {
                recoveryInterrupted = true
                return null
            }
            return sample.point
        }

        fun resetAfterYield() {
            walkPrepared = false
            unknownSince = null
            groundConfirmation.invalidate()
            previousPosition = null
            history.clear()
            lastRecord = nowMs()
            started = lastRecord
            lastSprintAt = 0L
            sprintHeld = false
            offAngleFrames = 0
            offAngleSince = 0L
            alignmentFrames = 0
            aligned = false
            frame = 0
            farCount = 0
            extraMs = 0
            stablePosition = Point2f.DEFAULT
            position = Point2f.DEFAULT
        }
        while (true) {
            val guarded = reviewed ?: routeGuard.nextGuardedFrame()
            reviewed = null
            val screen = guarded.frame
            val miniMap = locator.extract(screen.bgr)
            try {
                runtime.delay(0)
                if (guarded.yielded) resetAfterYield()
                val confirmedGround = groundConfirmation.observe(screen, vision)
                if (waypoint.moveMode == MoveMode.Fly) checkMovementActive()
                if (waypoint.moveMode == MoveMode.Fly && vision.motionAvailable &&
                    groundConfirmation.status == MotionStatus.Unknown) {
                    val now = nowMs()
                    val since = unknownSince ?: now
                    unknownSince = since
                    if (now - since > 3000L) throw RetryException("起跳时运动状态持续未知，重试路径段")
                } else {
                    unknownSince = null
                }
                var groundAllowed = !vision.motionAvailable || confirmedGround
                if (!groundAllowed) {
                    history.clear()
                    releaseSprint()
                }
                if (!walkPrepared && confirmedGround && party != null &&
                    waypoint.moveMode !in listOf(MoveMode.Fly, MoveMode.Climb, MoveMode.Swim)) {
                    walkPrepared = party.walk()
                    if (party.consumeYielded()) {
                        resetAfterYield()
                        continue
                    }
                    if (!walkPrepared) groundConfirmation.invalidate()
                }
                // 与 BGI 相同：同一帧既定位又算视角，小地图只裁一次
                val sample = guarded.groundFix?.let { PositionSample(it, 0) }
                    ?: positionAndTime(guarded, miniMap, waypoint)
                checkMovementActive()
                position = sample.point
                extraMs = sample.extraMs
                if (!sample.reliable || !runtime.isLatestFrame(screen)) {
                    groundConfirmation.invalidate()
                    if (vision.motionAvailable) {
                        groundAllowed = false
                        history.clear()
                        releaseSprint()
                    }
                }
                frame++
                val distance = Navigation.getDistance(waypoint.imageX, waypoint.imageY, position)
                if (distance < 4) {
                    log("到达路径点附近")
                    break
                }
                val target = Navigation.getTargetOrientation(waypoint.imageX, waypoint.imageY, position)
                val diff = if (miniMap != null) rotate.rotateToApproach(target, miniMap) else 0f
                if (!aligned) {
                    if (miniMap != null && abs(diff) >= 5f) {
                        alignmentFrames++
                        if (alignmentFrames > 160) throw HandledException("视角转动到目标角度超时，停止转动")
                        runtime.delay(CameraControl.SWIPE_MS + 50)
                        continue
                    }
                    aligned = true
                    alignmentFrames = 0
                    input.releaseView()
                }
                if (nowMs() - started > 240_000L) {
                    throw RetryException("路径点执行超时，放弃整条路径")
                }
                if (!input.holdForward().succeeded) {
                    if (waypoint.moveMode == MoveMode.Fly) abortFlight("摇杆")
                    throw HandledException("摇杆手势派发失败，停止当前任务")
                }
                if (extraMs > 0) extraMs += 1000
                if (distance > 500) {
                    farCount++
                    if (farCount > 50) {
                        throw HandledException(
                            if (position.isDefault) "重试多次后，当前点位无法被识别，放弃此路径！"
                            else "目标距离过远，可能是当前点位无法识别，放弃此路径！",
                        )
                    }
                    if (farCount % 5 == 0) {
                        log("距离过远 ${format(distance)}，重试")
                    }
                    if (farCount % 10 == 0) {
                        Navigation.setPrevPosition(stablePosition.x, stablePosition.y)
                        runtime.delay(500)
                    }
                    runtime.delay(50)
                    continue
                } else {
                    stablePosition = position
                }
                if (groundAllowed && waypoint.moveMode != MoveMode.Climb && nowMs() - lastRecord > 1000L + extraMs) {
                    lastRecord = nowMs()
                    history += position
                    val forcedRecovery = previousWaypoint != null &&
                        Navigation.getDistance(previousWaypoint.imageX, previousWaypoint.imageY, position) >= 4.0 &&
                        requestRecovery()
                    if (history.size > 8 || forcedRecovery) {
                        val newest = history.last()
                        val older = history.getOrElse(history.size - 8) { newest }
                        if (forcedRecovery || abs(newest.x - older.x) + abs(newest.y - older.y) < 3f) {
                            if (forcedRecovery) log("调试：在当前路线线程内触发一次卡死回退")
                            history.clear()
                            input.releaseAll()
                            sprintHeld = false
                            aligned = false
                            recoveryInterrupted = false
                            val stuckPosition = recoveryPosition(::recoveryFix) ?: continue
                            if (inTrap >= 2) throw RetryException("此路线出现3次卡死，重试一次路线或放弃此路线！")
                            log("疑似卡死，尝试脱离...")
                            val previous = previousWaypoint?.let { Point2f(it.imageX.toFloat(), it.imageY.toFloat()) }
                            val recovered = trap.retreat(stuckPosition, previous) { target ->
                                moveBackTo(target, ::recoveryFix)
                            }
                            if (recoveryInterrupted) continue
                            inTrap++
                            if (!recovered) throw RetryException("卡死回退未成功，重试当前路径段")
                            // 脱离结束后重新建立方向、按键和卡死采样，旧历史不能立即触发下一次脱离。
                            lastRecord = nowMs()
                            sprintHeld = false
                            lastSprintAt = nowMs()
                            offAngleFrames = 0
                            offAngleSince = 0L
                            groundConfirmation.invalidate()
                            // 接入运动识别后由主循环重新定位、转向并确认地面。
                            if (vision.motionAvailable) continue
                            position = recoveryPosition(::recoveryFix) ?: continue
                            if (position.isDefault) throw RetryException("回退后定位失败，停止当前行走")
                            stablePosition = position
                            if (!rotateToWaypointWithGuard(waypoint, 5)) {
                                throw RetryException("回退后视角转动失败，停止当前行走")
                            }
                            aligned = true
                            alignmentFrames = 0
                            log("卡死脱离结束，重试当前目标点")
                            continue
                        }
                    }
                }
                if (confirmedGround && distance > 10 && waypoint.moveMode == MoveMode.Walk &&
                    runtime.isLatestFrame(screen)) {
                    val guardian = party?.renewGuardianOutcome()
                    if (guardian?.yielded == true) {
                        resetAfterYield()
                        continue
                    }
                    if (guardian?.performed == true) {
                        // 战技会暂停移动并改变朝向，下一帧重新定位、转向。
                        aligned = false
                        continue
                    }
                }
                if (nowMs() - started > 2_000L && frame >= 5) {
                    if (abs(diff) > 5f) {
                        offAngleFrames++
                        if (offAngleSince == 0L) offAngleSince = nowMs()
                    } else {
                        offAngleFrames = 0
                        offAngleSince = 0L
                    }
                    if (offAngleFrames >= 3 && offAngleSince > 0L && nowMs() - offAngleSince > 2_000L) {
                        input.releasePad()
                        input.releaseView()
                        aligned = false
                        offAngleFrames = 0
                        offAngleSince = 0L
                        runtime.delay(50)
                        continue
                    }
                }
                val canSprint = groundAllowed && (!vision.motionAvailable || runtime.isLatestFrame(screen))
                when (waypoint.moveMode) {
                    MoveMode.Fly -> {
                        val last = lastTakeoffMs
                        if (confirmedGround && sample.reliable && runtime.isLatestFrame(screen) &&
                            (last == null || nowMs() - last >= 800L)) {
                            checkMovementActive()
                            if (!input.tapButton(GameButton.Jump).succeeded) abortFlight("起跳")
                            lastTakeoffMs = nowMs()
                            runtime.delay(200)
                        }
                        runtime.delay(100)
                        continue
                    }
                    MoveMode.Jump -> {
                        input.tapButton(GameButton.Jump)
                        runtime.delay(200)
                        continue
                    }
                    MoveMode.Run -> {
                        if (!canSprint || distance <= 20) {
                            releaseSprint()
                        } else if (!sprintHeld) {
                            sprint(hold = true)
                            sprintHeld = true
                        }
                    }
                    MoveMode.Dash -> {
                        if (canSprint && distance > 20 && nowMs() - lastSprintAt > 1000L) {
                            lastSprintAt = nowMs()
                            sprint(hold = false)
                        }
                    }
                    MoveMode.Climb -> Unit
                    else -> {
                        if (canSprint && distance > PathingSettings.AUTO_RUN_MIN_DISTANCE && PathingSettings.AUTO_RUN && nowMs() - lastSprintAt > 2500L) {
                            lastSprintAt = nowMs()
                            sprint(hold = false)
                        }
                    }
                }
                if (!skipping && waypoint.action != PathAction.UseGadget && sample.reliable &&
                    guarded.observation.scene == RouteScene.World && runtime.isLatestFrame(screen)) {
                    timedGadget(screen, confirmedGround)
                }
                if (guarded.observation.scene == RouteScene.World &&
                    nowMs() - lastPickupAtMs > PathingSettings.PICKUP_INTERVAL_MS) {
                    pickupNow()
                    lastPickupAtMs = nowMs()
                }
                val review = runtime.review
                if (review != null) {
                    // confirmedGround 由 GroundConfirmation.observe 产出，已要求运动识别可用。
                    val eligible = waypoint.moveMode == MoveMode.Walk && confirmedGround &&
                        sample.reliable && runtime.isLatestFrame(screen)
                    reviewed = review.afterWalk(runtime, input, screen, PathingSettings.FRAME_INTERVAL_MS, eligible) {
                        groundFix(it, waypoint)
                    }
                } else {
                    runtime.delay(PathingSettings.FRAME_INTERVAL_MS)
                }
                if (sprintHeld && vision.motionAvailable && !runtime.isLatestFrame(screen)) releaseSprint()
            } finally {
                // 切人或续盾即使未执行成功，也可能已取走未判断运动状态的新帧。
                if (!runtime.isLatestFrame(screen)) {
                    groundConfirmation.invalidate()
                    if (vision.motionAvailable) history.clear()
                }
                miniMap?.release()
                screen.bgr.release()
            }
        }
        input.releaseAll()
    }

    /** 在原路线线程上回走，不执行跳跃、攻击、拾取、续盾或再次脱离。 */
    private fun moveBackTo(target: Point2f, locate: (GuardedFrame, Mat?) -> Point2f?): Boolean {
        val started = nowMs()
        var rotations = 0
        while (true) {
            runtime.delay(0)
            if (nowMs() - started >= 30_000L) {
                log("卡死回退超时，停止移动")
                return false
            }
            val guarded = routeGuard.nextGuardedFrame()
            val miniMap = locator.extract(guarded.frame.bgr)
            var ready = false
            try {
                val position = locate(guarded, miniMap) ?: return false
                if (position.isDefault) {
                    log("卡死回退定位失败，停止移动")
                    return false
                }
                if (Navigation.getDistance(target.x.toDouble(), target.y.toDouble(), position) <= 1.0) return true
                if (miniMap == null) return false
                val orientation = Navigation.getTargetOrientation(target.x.toDouble(), target.y.toDouble(), position)
                val diff = rotate.rotateToApproach(orientation, miniMap)
                if (abs(diff) < 5f) ready = true else rotations++
            } finally {
                miniMap?.release()
                guarded.frame.bgr.release()
            }
            if (!ready) {
                if (rotations > 40) return false
                runtime.delay(CameraControl.SWIPE_MS + 50)
                continue
            }
            input.releaseView()
            try {
                checkMovementActive()
                if (!input.holdForward().succeeded) throw HandledException("卡死回退摇杆按下失败")
                runtime.delay(100)
            } finally {
                input.releaseAll()
            }
            runtime.delay(50)
        }
    }

    private fun moveCloseTo(waypoint: WaypointForTrack) {
        log("精确接近 ${format(waypoint.gameX)}, ${format(waypoint.gameY)}")
        var steps = 0
        var rotations = 0
        try {
            while (!runtime.cancelled) {
                if (steps >= 25) {
                    log("精确接近超时")
                    break
                }
                val guarded = routeGuard.nextGuardedFrame()
                val miniMap = locator.extract(guarded.frame.bgr)
                var move = false
                try {
                    val position = positionAndTime(guarded, miniMap, waypoint).point
                    if (Navigation.getDistance(waypoint.imageX, waypoint.imageY, position) < 2) {
                        log("已到达路径点")
                        break
                    }
                    val diff = if (miniMap == null) {
                        0f
                    } else {
                        val target = Navigation.getTargetOrientation(waypoint.imageX, waypoint.imageY, position)
                        rotate.rotateToApproach(target, miniMap)
                    }
                    if (abs(diff) < 2f) {
                        input.releaseView()
                        move = true
                    }
                } finally {
                    miniMap?.release()
                    guarded.frame.bgr.release()
                }
                if (!move) {
                    rotations++
                    if (rotations > 160) {
                        log("视角转动到目标角度超时，停止转动")
                        break
                    }
                    runtime.delay(CameraControl.SWIPE_MS + 50)
                    continue
                }
                steps++
                if (!input.holdForward().succeeded) throw HandledException("精确接近摇杆按下失败")
                runtime.delay(60)
                input.releasePad()
                runtime.delay(20)
            }
        } finally {
            input.releaseView()
            input.releasePad()
        }
        runtime.delay(1000)
    }

    private fun beforeMove(waypoint: WaypointForTrack) {
        if (waypoint.action == PathAction.LogOutput) {
            log(waypoint.actionParams ?: "")
        }
    }

    private fun afterMove(waypoint: WaypointForTrack, gadgetRequests: MutableSet<Int>) {
        waypoint.action?.let {
            if (PathingParty.elementFor(it) != null && party != null) {
                withWaypointWorld(waypoint) { party.collect(it) }
                party.consumeYielded()
            }
        }
        if (waypoint.action == PathAction.UseGadget && activePoint !in gadgetRequests) {
            useGadget(waypoint, gadgetRequests)
        }
    }

    private fun checkGadgetPermit() {
        checkMovementActive()
        if (!input.permitActive || !runtime.isCapturing() || runtime.review?.isForeground() == false) {
            input.revokeOrFail()
            throw RouteAbortException("小道具前台、输入许可或屏幕共享失效")
        }
    }

    private fun useGadget(waypoint: WaypointForTrack, requests: MutableSet<Int>) {
        val start = nowMs()
        checkGadgetPermit()
        val param = waypoint.actionParams.orEmpty().trim()
        val seconds = when {
            param.isEmpty() -> BigDecimal.valueOf(100)
            param.equals("not_wait", ignoreCase = true) -> BigDecimal.ZERO
            else -> param.toBigDecimalOrNull()?.takeIf { it.signum() >= 0 && it.toDouble().isFinite() }
                ?: return log("小道具参数无效，跳过")
        }
        val deadline = when {
            seconds.signum() == 0 -> null
            seconds >= BigDecimal.valueOf(Long.MAX_VALUE - start, 3) -> Long.MAX_VALUE
            else -> start + seconds.movePointRight(3).toLong()
        }
        if (!vision.gadgetAvailable || !vision.motionAvailable) return log("小道具未标定，跳过")
        val ground = GroundConfirmation()
        val (state, validThrough) = readGadget(waypoint, ground, deadline = deadline)
        if (state != GadgetState.Ready) return log("小道具状态 $state，跳过")
        checkGadgetPermit()
        val dispatched = dispatchGadget(validThrough, requests) ?: return log("小道具未派发")
        input.releaseAll()
        checkGadgetPermit()
        val confirmed = readGadget(waypoint, ground, dispatched).state is GadgetState.Cooling
        log(if (confirmed) "小道具生效已确认" else "小道具生效未确认")
    }

    private data class GadgetReading(val state: GadgetState, val validThrough: Long)

    // 帧龄 500 ms 仍有效，点位截止毫秒已失效。
    private fun gadgetValidThrough(frame: CapturedBgrFrame, deadline: Long? = null) =
        minOf(frame.arrivalElapsedMs + 500L, deadline?.minus(1L) ?: Long.MAX_VALUE)

    private fun freshGadget(frame: CapturedBgrFrame, validThrough: Long) =
        runtime.isLatestFrame(frame) && nowMs() in frame.arrivalElapsedMs..validThrough

    private fun timedGadget(frame: CapturedBgrFrame, confirmedGround: Boolean) {
        val interval = settings.useGadgetIntervalMs
        if (!settings.useGadgetEnabled || interval <= 0) return
        if (lastGadgetAtMs?.let { nowMs() - it < interval } == true) return

        fun skip(reason: String) {
            if (gadgetSkipReasons.add(reason)) log("定时小道具$reason，跳过")
        }
        val validThrough = gadgetValidThrough(frame)

        if (!vision.motionAvailable || !vision.gadgetAvailable) return skip("未标定")
        if (!confirmedGround) return skip("未确认地面")
        checkGadgetPermit()
        if (!freshGadget(frame, validThrough)) return skip("画面过期")
        if (vision.isCookingPage(frame.bgr) || vision.calibratedCloseControl(frame.bgr) != null) {
            checkGadgetPermit()
            return skip("页面冲突")
        }
        val state = vision.gadgetEvidence(frame.bgr).state()
        checkGadgetPermit()
        if (!freshGadget(frame, validThrough)) return skip("画面过期")
        when (state) {
            GadgetState.Ready -> dispatchGadget(validThrough) ?: skip("未派发")
            is GadgetState.Cooling -> skip("冷却中")
            GadgetState.Unequipped -> skip("未装备")
            GadgetState.Unknown -> skip("状态未知")
        }
    }

    private fun dispatchGadget(validThrough: Long, requests: MutableSet<Int>? = null): Long? {
        if (nowMs() > validThrough) return null
        if (requests != null && !requests.add(activePoint)) return null
        val gadget = GadgetTap(validThrough)
        val receipt = try {
            input.tapGadget(gadget)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            DispatchReceipt.UNKNOWN
        }
        when (receipt) {
            DispatchReceipt.NOT_ACCEPTED -> {
                checkGadgetPermit()
                return null
            }
            DispatchReceipt.UNKNOWN -> {
                input.revokeOrFail()
                throw RouteAbortException("小道具派发结果不明")
            }
            DispatchReceipt.ACCEPTED -> Unit
        }
        val dispatched = gadget.dispatchedAtMs ?: run {
            input.revokeOrFail()
            throw RouteAbortException("小道具派发时间不明")
        }
        lastGadgetAtMs = dispatched
        checkGadgetPermit()
        return dispatched
    }

    private fun readGadget(
        waypoint: WaypointForTrack,
        ground: GroundConfirmation,
        dispatched: Long? = null,
        deadline: Long? = null,
    ): GadgetReading {
        val unknown = GadgetReading(GadgetState.Unknown, -1L)

        var confirmingZero = false
        var previous: BigDecimal? = null
        var previousArrival = 0L
        var waits = 0
        var wakeAt = 0L
        while (true) {
            checkGadgetPermit()
            val left = wakeAt - nowMs()
            if (left > 0) {
                try {
                    runtime.delay(minOf(LocationReport.FRAME_INTERVAL_MS, left))
                } catch (e: CancellationException) {
                    input.revokeOrFail()
                    throw e
                }
                checkGadgetPermit()
            }
            val timeout = when {
                dispatched != null -> 500L - (nowMs() - dispatched)
                deadline != null -> minOf(500L, deadline - nowMs())
                else -> 500L
            }
            if (timeout <= 0) return unknown
            val guarded = routeGuard.nextGuardedFrame(timeout, allowTimeout = true) ?: return unknown
            // 预算耗尽只禁止使用道具，不能跳过让行后的路线重定位。
            val expired = deadline != null && nowMs() >= deadline
            val frame = checkWaypointWorld(waypoint, guarded).frame
            try {
                checkGadgetPermit()
                if (expired) return unknown
                if (guarded.yielded) {
                    if (deadline == null) return unknown
                    ground.invalidate()
                    confirmingZero = false
                    previous = null
                    wakeAt = 0L
                }
                val validThrough = minOf(gadgetValidThrough(frame, deadline), dispatched?.plus(500L) ?: Long.MAX_VALUE)
                if (!freshGadget(frame, validThrough) || vision.isCookingPage(frame.bgr) ||
                    vision.calibratedCloseControl(frame.bgr) != null) return unknown
                val confirmed = ground.observe(frame, vision)
                if (ground.status != MotionStatus.Ground) return unknown
                if (!confirmed || frame.arrivalElapsedMs < wakeAt ||
                    dispatched != null && frame.arrivalElapsedMs < dispatched) continue
                checkGadgetPermit()
                val evidence = vision.gadgetEvidence(frame.bgr)
                checkGadgetPermit()
                if (!freshGadget(frame, validThrough)) return unknown
                val state = evidence.state()
                if (dispatched != null && state !is GadgetState.Cooling) continue
                if (state is GadgetState.Cooling && deadline != null) {
                    val now = nowMs()
                    val remaining = deadline - now
                    val display = checkNotNull(evidence.displaySeconds)
                    val cooldown = display.movePointRight(3)
                    if (cooldown > remaining.toBigDecimal() || waits >= 2) return GadgetReading(state, validThrough)
                    val first = previous
                    if (first == null) {
                        previous = display
                        previousArrival = frame.arrivalElapsedMs
                        val tick = if (display.scale() == 0) 1000L else LocationReport.FRAME_INTERVAL_MS
                        wakeAt = now + minOf(tick, remaining)
                    } else {
                        val elapsed = BigDecimal.valueOf(frame.arrivalElapsedMs - previousArrival, 3)
                        // 两次显示各有半个末位的舍入误差，保留 OCR 末尾的零。
                        val error = (first - display - elapsed).abs()
                        if (elapsed.signum() <= 0 || display >= first ||
                            error + error > first.ulp() + display.ulp()) return unknown
                        waits++
                        previous = null
                        ground.invalidate()
                        wakeAt = now + minOf(cooldown.toLong() + 100, remaining)
                    }
                    continue
                }
                if (!evidence.needsConfirmation || confirmingZero) return GadgetReading(state, validThrough)
                confirmingZero = true
            } finally {
                frame.bgr.release()
            }
        }
    }

    private fun abortFlight(action: String): Nothing {
        input.revokeOrFail()
        throw RouteAbortException("${action}触控失败，地图追踪已终止。")
    }

    private fun stopFlying(waypoint: WaypointForTrack) {
        if (!vision.motionAvailable) {
            log("运动状态识别未接入，跳过下落攻击")
            return
        }
        val deadline = nowMs() + 15_000L
        fun remainingMs(): Long {
            val remaining = deadline - nowMs()
            if (remaining <= 0) throw RetryException("下落攻击超时，重试路径段")
            return remaining
        }
        var previous = MotionStatus.Unknown
        var attacked = false
        while (true) {
            remainingMs()
            val guarded = checkWaypointWorld(waypoint)
            try {
                if (guarded.yielded) previous = MotionStatus.Unknown
                val status = vision.motionStatus(guarded.frame.bgr)
                checkMovementActive()
                remainingMs()
                if (status == previous) {
                    when (status) {
                        MotionStatus.Ground, MotionStatus.Climb, MotionStatus.Swim -> return
                        MotionStatus.Fly -> if (!attacked) {
                            if (!input.tapButton(GameButton.Attack).succeeded) abortFlight("下落攻击")
                            attacked = true
                        }
                        MotionStatus.Unknown -> Unit
                    }
                }
                previous = status
            } finally {
                guarded.frame.bgr.release()
            }
            runtime.delay(minOf(300L, remainingMs()))
        }
    }

    private fun <T> withWaypointWorld(waypoint: WaypointForTrack, block: () -> T): T {
        val guarded = checkWaypointWorld(waypoint)
        return try {
            block()
        } finally {
            guarded.frame.bgr.release()
        }
    }

    private fun checkWaypointWorld(
        waypoint: WaypointForTrack,
        guarded: GuardedFrame = routeGuard.nextGuardedFrame(),
    ): GuardedFrame {
        if (!guarded.yielded) return guarded
        try {
            val miniMap = locator.extract(guarded.frame.bgr)
            try {
                positionAndTime(guarded, miniMap, waypoint)
            } finally {
                miniMap?.release()
            }
        } catch (error: Throwable) {
            guarded.frame.bgr.release()
            throw error
        }
        return guarded
    }

    /** 复核只读当前帧，禁止复用旧位置或打开大地图兜底。 */
    private fun groundFix(frame: CapturedBgrFrame, waypoint: WaypointForTrack): Point2f? {
        if (!vision.motionAvailable || routeGuard.observe(frame.bgr).scene != RouteScene.World ||
            vision.motionStatus(frame.bgr) != MotionStatus.Ground) return null
        val miniMap = locator.extract(frame.bgr)
        try {
            val point = positionProbe?.invoke(frame, waypoint) ?: miniMap?.let {
                Navigation.getPosition(it, waypoint.mapName, waypoint.mapMatchMethod)
            } ?: return null
            return point.takeIf { !it.isDefault && Navigation.getDistance(waypoint.imageX, waypoint.imageY, it) <= 500 }
        } finally {
            miniMap?.release()
        }
    }

    /**
     * 来源：BGI `GetPositionAndTime`。没有新画面或小地图不在画面内时按识别失败 (0,0) 处理，
     * 让行后必须直接定位成功，普通帧才允许 misidentification 兜底。
     */
    private fun positionAndTime(guarded: GuardedFrame, miniMap: Mat?, waypoint: WaypointForTrack): PositionSample {
        val frame = guarded.frame
        var position = when {
            positionProbe != null -> positionProbe.invoke(frame, waypoint)
            miniMap != null -> Navigation.getPosition(miniMap, waypoint.mapName, waypoint.mapMatchMethod)
            else -> Point2f.DEFAULT
        }
        val detected = !position.isDefault
        var extra = 0
        val distance = Navigation.getDistance(waypoint.imageX, waypoint.imageY, position)
        if (guarded.yielded) {
            try {
                runtime.checkActive()
                if (!detected || (waypoint.kind != WaypointKind.Teleport && distance > 500)) {
                    throw RouteAbortException("剧情或异常界面处理后无法重新定位，地图追踪已终止。")
                }
            } catch (error: Throwable) {
                input.revokeOrFail()
                throw error
            }
        }
        val types = waypoint.misidentification.types
        val unrecognized = position.isDefault && types.contains("unrecognized")
        val tooFar = distance > 500 && types.contains("pathTooFar")
        if (unrecognized || tooFar) {
            when (waypoint.misidentification.handlingMode) {
                "previousDetectedPoint" -> {
                    val previous = previousPosition
                    if (previous != null && !previous.isDefault) {
                        position = previous
                        log("未识别到具体路径，取上次点位")
                    }
                }
                "mapRecognition" -> {
                    val started = nowMs()
                    teleport.openBigMap(waypoint.mapName)
                    try {
                        val game = teleport.positionFromBigMap(waypoint.mapName)
                        if (game != null) {
                            val scene = map ?: MapManager.getMap(waypoint.mapName, waypoint.mapMatchMethod)
                            position = scene
                                .convertGenshinMapCoordinatesToImageCoordinates(game)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("地图中心点识别失败！")
                    }
                    teleport.closeMap()
                    extra = (nowMs() - started).toInt()
                    log("未识别到具体路径，打开地图计算中心点(${format(position.x.toDouble())}, ${format(position.y.toDouble())})")
                }
            }
        } else {
            previousPosition = position
        }
        return PositionSample(position, extra, detected && distance <= 500)
    }

    private fun recoveryPosition(locate: (GuardedFrame, Mat?) -> Point2f?): Point2f? {
        val guarded = routeGuard.nextGuardedFrame()
        val miniMap = locator.extract(guarded.frame.bgr)
        return try {
            locate(guarded, miniMap)
        } finally {
            miniMap?.release()
            guarded.frame.bgr.release()
        }
    }

    private fun rotateToWaypointWithGuard(waypoint: WaypointForTrack, maxDiff: Int): Boolean {
        var attempts = 0
        try {
            while (!runtime.cancelled && attempts < 160) {
                val diff = guardedTurn(waypoint)
                if (diff == null) return false
                if (abs(diff) < maxDiff) return true
                attempts++
                runtime.delay(CameraControl.SWIPE_MS + 50)
            }
            return false
        } finally {
            input.releaseView()
        }
    }

    private fun pickup(waypoint: WaypointForTrack) {
        val guarded = checkWaypointWorld(waypoint)
        try {
            if (guarded.observation.scene != RouteScene.World) return
            pickupNow()
        } finally {
            guarded.frame.bgr.release()
        }
    }

    private fun pickupNow() {
        val result = input.tapPickup()
        if (result is InputResult.NotCalibrated && !pickupWarned) {
            pickupWarned = true
            log("拾取位置未标定，走路时不会自动拾取")
        }
        if (result is InputResult.Ok) lastPickupAtMs = nowMs()
    }

    private fun closeSkipIfResumed(segment: Int, point: Int) {
        if (skipping && resumeSegment == segment && point < resumePoint) return
        if (skipping) log("已到达上次点位，地图追踪功能恢复")
        skipping = false
    }

    private fun startSkip(segment: Int, point: Int) {
        log("记录恢复点位，到达上次点位之前将跳过走路之外的操作")
        skipping = true
        resumeSegment = segment
        resumePoint = point
    }

    private fun format(value: Double): String = String.format(java.util.Locale.US, "%.1f", value)

    private data class PositionSample(val point: Point2f, val extraMs: Int, val reliable: Boolean = true)
}
