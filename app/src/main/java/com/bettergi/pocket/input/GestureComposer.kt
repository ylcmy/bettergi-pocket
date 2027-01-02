package com.bettergi.pocket.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface CaptureHoldGate {
    fun isLive(): Boolean
    fun onHoldChanged(active: Boolean)
    fun onHoldRejected()
}

/**
 * 把持续触点（摇杆、长按）和瞬时触点（点按、滑动）合成同一次 [GestureDescription]。
 *
 * `dispatchGesture` 会取消本服务正在进行的手势，所以每次派发都要把仍按住的触点用
 * `continueStroke` 续进新手势。被系统取消、续接失败或派发拒绝时不能当作已松开或自动重建。
 * `continueStroke` 需要 Android 8.0。更低版本只派发不含持续触点的点按。
 *
 * 系统（`MotionEventInjector.prepareToContinueOldGesture`）对续接有三条硬要求：
 * 1. 续段起点必须与上一段终点完全相同，所以每个触点记录上一段的实际终点。
 * 2. 新手势第 0 ms 的触点数必须等于上一手势未结束的触点数，所以新笔画从第 1 ms 开始。
 * 3. 续接手势排在上一手势已排期事件之后执行，所以按住段要短，且位置没变时不重复派发。
 * `willContinue` 的笔画结束后触点保持按下，直到续段到来，没有超时。
 * 4. 等待上一手势的完成回调后才派发下一段。尤其不能用下一个 80 ms 视角滑动
 *    打断还没结束的滑动；Android 16 会因此残留注入触点，并拒绝后续 DOWN/MOVE。
 */
internal class GestureComposer(
    private val handler: Handler,
    private val dispatchGesture: (GestureDescription, AccessibilityService.GestureResultCallback?, Handler?) -> Boolean,
    private val safety: TouchSafetyState,
    private val permits: InputPermitAuthority,
    private val captureHoldGate: CaptureHoldGate? = null,
    private val realtimeActionGuard: ((RealtimeActionEnvelope) -> Boolean)? = null,
) {
    internal constructor(
        service: AccessibilityService,
        handler: Handler,
        safety: TouchSafetyState,
        permits: InputPermitAuthority,
        captureHoldGate: CaptureHoldGate? = null,
        realtimeActionGuard: ((RealtimeActionEnvelope) -> Boolean)? = null,
    ) : this(handler, service::dispatchGesture, safety, permits, captureHoldGate, realtimeActionGuard)

    private val connectedSafety = safety.snapshot()
    private var safetyEpoch = connectedSafety.epoch
    val reconnectedAfterLock: Boolean
        get() = connectedSafety.manualRecoveryRequired && safetyEpoch == connectedSafety.epoch

    private class Finger(
        val id: String,
        /** 目标位置。 */
        var x: Float,
        var y: Float,
    ) {
        /** 上一段笔画的终点，续段从这里开始。 */
        var endX: Float = x
        var endY: Float = y
        var segmentMs: Long = HOLD_SLICE_MS
        var stroke: GestureDescription.StrokeDescription? = null
        var lift: Boolean = false
    }

    private val fingers = LinkedHashMap<String, Finger>()
    private var generation = 0
    private var dispatching = false
    @Volatile
    private var closed = false
    private var releasing = false
    private var releaseFailed = false
    private var releaseUncertain = false
    private var freshPointersInStream = 0
    private val releaseWaiters = ArrayList<ReleaseWaiter>()
    private var ownedBatchId: Long? = null
    private val authorizedQueue = ArrayDeque<AuthorizedRequest>()
    private var pendingRestore: AuthorizedRequest? = null
    private var activeAuthorized: AuthorizedRequest? = null

    private class AuthorizedRequest(
        val permit: InputPermit,
        val envelope: RealtimeActionEnvelope?,
        val gadget: GadgetTap?,
        val operation: () -> Boolean,
        val canWait: Boolean,
    ) {
        val done = CountDownLatch(1)
        private val completed = AtomicBoolean(false)

        @Volatile
        var cancelled = false

        @Volatile
        var attempt: DispatchAttempt? = null

        @Volatile
        var result: DispatchReceipt = DispatchReceipt.NOT_ACCEPTED

        fun complete(receipt: DispatchReceipt) {
            if (!completed.compareAndSet(false, true)) return
            result = receipt
            done.countDown()
        }

        fun isCompleted(): Boolean = completed.get()
    }

    private class ReleaseWaiter {
        val done = CountDownLatch(1)
        var success = false
        fun complete(ok: Boolean) {
            success = ok
            done.countDown()
        }
    }

    fun padHold(permit: InputPermit, x: Int, y: Int): DispatchReceipt =
        buttonDown(permit, PAD_ID, x, y)

    fun padRelease(permit: InputPermit): DispatchReceipt =
        buttonUp(permit, PAD_ID)

    fun buttonDown(permit: InputPermit, id: String, x: Int, y: Int): DispatchReceipt = submitAuthorized(permit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || x < 0 || y < 0) return@submitAuthorized false
        if (!captureAllowsHold()) return@submitAuthorized rejectCaptureLiveness()
        val fx = x.toFloat()
        val fy = y.toFloat()
        val existing = fingers[id]
        if (existing != null && !existing.lift && existing.stroke != null && existing.x == fx && existing.y == fy) {
            // 已经按在这里。再派发只会在系统队列末尾多排一段，累积延迟。
            return@submitAuthorized true
        }
        val created = existing == null
        val finger = existing ?: Finger(id, fx, fy).also { fingers[id] = it }
        finger.x = fx
        finger.y = fy
        finger.segmentMs = HOLD_SLICE_MS
        finger.lift = false
        val ok = emit()
        if (!ok && created && finger.stroke == null && fingers[id] === finger) fingers.remove(id)
        refreshCaptureHoldState()
        ok
    }

    fun buttonUp(permit: InputPermit, id: String): DispatchReceipt = submitAuthorized(permit) {
        val finger = fingers[id] ?: return@submitAuthorized true
        finger.segmentMs = LIFT_MS
        finger.lift = true
        val ok = emit()
        refreshCaptureHoldState()
        ok
    }

    fun tap(
        permit: InputPermit,
        x: Int,
        y: Int,
        durationMs: Long,
        envelope: RealtimeActionEnvelope? = null,
        gadget: GadgetTap? = null,
    ): DispatchReceipt = submitAuthorized(permit, envelope, gadget) {
        if (x < 0 || y < 0) return@submitAuthorized false
        if (hasCaptureHeldIntent() && !captureAllowsHold()) return@submitAuthorized rejectCaptureLiveness()
        val duration = durationMs.coerceAtLeast(1L)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return@submitAuthorized dispatchSimple(pointPath(x.toFloat(), y.toFloat()), duration)
        }
        emit(listOf(Instant(pointPath(x.toFloat(), y.toFloat()), duration))).also {
            refreshCaptureHoldState()
        }
    }

    fun swipe(
        permit: InputPermit,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long,
    ): DispatchReceipt = submitAuthorized(permit) {
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return@submitAuthorized false
        if (hasCaptureHeldIntent() && !captureAllowsHold()) return@submitAuthorized rejectCaptureLiveness()
        val duration = durationMs.coerceAtLeast(1L)
        val path = movePath(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return@submitAuthorized dispatchSimple(path, duration)
        }
        emit(listOf(Instant(path, duration))).also {
            refreshCaptureHoldState()
        }
    }

    fun dragBegin(permit: InputPermit, x: Int, y: Int): DispatchReceipt =
        buttonDown(permit, DRAG_ID, x, y)

    /** 两根手指在同一次派发中同步开合；不能拆成两次 swipe，否则会互相取消。 */
    fun pinch(
        permit: InputPermit,
        centerX: Int,
        centerY: Int,
        startSpan: Int,
        endSpan: Int,
        durationMs: Long,
    ): DispatchReceipt = submitAuthorized(permit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return@submitAuthorized false
        if (hasCaptureHeldIntent() && !captureAllowsHold()) return@submitAuthorized rejectCaptureLiveness()
        val radius = maxOf(startSpan, endSpan) / 2f
        if (startSpan <= 0 || endSpan <= 0 || centerX < radius || centerY < 0) return@submitAuthorized false
        val start = startSpan / 2f
        val end = endSpan / 2f
        val duration = durationMs.coerceAtLeast(1L)
        emit(listOf(
            Instant(movePath(centerX - start, centerY.toFloat(), centerX - end, centerY.toFloat()), duration),
            Instant(movePath(centerX + start, centerY.toFloat(), centerX + end, centerY.toFloat()), duration),
        )).also {
            refreshCaptureHoldState()
        }
    }

    fun dragStep(permit: InputPermit, x: Int, y: Int, durationMs: Long): DispatchReceipt = submitAuthorized(permit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || x < 0 || y < 0) return@submitAuthorized false
        if (!captureAllowsHold()) return@submitAuthorized rejectCaptureLiveness()
        val finger = fingers[DRAG_ID] ?: return@submitAuthorized false
        finger.x = x.toFloat()
        finger.y = y.toFloat()
        finger.segmentMs = durationMs.coerceAtLeast(1L)
        finger.lift = false
        val ok = emit()
        refreshCaptureHoldState()
        ok
    }

    fun dragEnd(permit: InputPermit): DispatchReceipt =
        buttonUp(permit, DRAG_ID)

    fun releaseBatch(connectionId: String, batchId: Long): Boolean {
        return runSync {
            if (!permits.allowsCleanup(connectionId)) return@runSync false
            beginRelease(scopeBatchId = batchId)
        }
    }

    fun releaseBatchAndWait(
        connectionId: String,
        batchId: Long,
        timeoutMs: Long = SYNC_TIMEOUT_MS,
    ): Boolean {
        if (!permits.allowsCleanup(connectionId)) return false
        if (Looper.myLooper() == handler.looper) {
            releaseBatch(connectionId, batchId)
            return false
        }
        val waiter = ReleaseWaiter()
        if (!handler.post { beginRelease(waiter, scopeBatchId = batchId) }) {
            lockInput("无法确认触点释放")
            return false
        }
        return awaitRelease(waiter, timeoutMs)
    }

    fun onConnectionLost() {
        if (Looper.myLooper() == handler.looper) {
            disconnectOnMain()
        } else if (!handler.post { disconnectOnMain() }) {
            lockInput("无障碍连接断开，无法确认触点释放")
        }
    }

    fun manualRecoveryRequired(): Boolean = safety.snapshot().manualRecoveryRequired

    fun manualRecoveryReason(): String? = safety.snapshot().reason

    fun releaseConfirmed(): Boolean = safety.snapshot().releaseConfirmed

    fun recoverInput(): Boolean = runSync {
        if (closed) return@runSync false
        if (!safety.snapshot().manualRecoveryRequired) return@runSync true
        permits.revokeActive()
        if (!reconnectedAfterLock) return@runSync false
        val nextEpoch = safety.recover(safetyEpoch) ?: return@runSync false
        safetyEpoch = nextEpoch
        generation += 1
        dispatching = false
        releasing = false
        releaseFailed = false
        releaseUncertain = false
        fingers.clear()
        freshPointersInStream = 0
        ownedBatchId = null
        cancelQueuedAuthorized()
        val waiters = releaseWaiters.toList()
        releaseWaiters.clear()
        waiters.forEach { it.complete(false) }
        refreshCaptureHoldState()
        true
    }

    private fun awaitRelease(waiter: ReleaseWaiter, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceIn(1L, SYNC_TIMEOUT_MS)
        var interrupted = false
        try {
            while (waiter.done.count != 0L) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) {
                    lockInput("等待抬手超时")
                    // 等待者超时不终止原批次清理，在途笔画完成后仍须原地抬手。
                    handler.post { releaseWaiters.remove(waiter) }
                    return false
                }
                try {
                    waiter.done.await(remaining, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            return waiter.success
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun beginRelease(
        waiter: ReleaseWaiter? = null,
        scopeBatchId: Long,
    ): Boolean {
        if (closed) {
            waiter?.complete(false)
            return false
        }
        val owner = ownedBatchId
        if (owner != scopeBatchId) {
            val ok = owner != null || safety.snapshot().releaseConfirmed
            waiter?.complete(ok)
            return ok
        }
        waiter?.let(releaseWaiters::add)
        // 停止后不再执行排队的点按或转向；正在执行的笔画完成后立即松开持续触点。
        cancelQueuedAuthorized()
        if (releaseUncertain) {
            finishRelease(false)
            return false
        }
        if (!dispatching && fingers.isEmpty()) {
            // 已取消/超时且失去笔画记录时，不能把空列表误报成系统释放成功。
            val snapshot = safety.snapshot()
            val ok = if (snapshot.manualRecoveryRequired) snapshot.releaseConfirmed else !releaseFailed
            finishRelease(ok)
            return ok
        }
        releasing = true
        fingers.values.forEach {
            it.lift = true
            it.segmentMs = LIFT_MS
            // 丢弃尚未提交的摇杆/视角移动，在最后派发的终点原地抬起。
            it.x = it.endX
            it.y = it.endY
        }
        val released = emitRelease()
        refreshCaptureHoldState()
        return released
    }

    private fun emitRelease(): Boolean {
        return try {
            emit(intent = DispatchIntent.CLEANUP)
        } catch (e: RuntimeException) {
            Log.w("BetterGI.Gesture", "无法续接抬手笔画", e)
            releaseUncertain = true
            lockInput("触点续接失败")
            finishRelease(false)
            false
        }
    }

    private fun finishRelease(success: Boolean) {
        releasing = false
        releaseFailed = !success
        safety.recordRelease(safetyEpoch, success)
        if (!success) Log.w("BetterGI.Gesture", "触点释放未确认，暂停后续手势")
        val waiters = releaseWaiters.toList()
        releaseWaiters.clear()
        waiters.forEach { it.complete(success) }
        refreshCaptureHoldState()
    }

    fun hasHold(): Boolean = runSync { fingers.isNotEmpty() }

    fun canStartNewBatch(): Boolean = runSync {
        val snapshot = safety.snapshot()
        !closed && !dispatching && !releasing && !releaseFailed && !releaseUncertain &&
            fingers.isEmpty() &&
            authorizedQueue.isEmpty() && pendingRestore == null &&
            !snapshot.manualRecoveryRequired && snapshot.releaseConfirmed
    }

    private fun disconnectOnMain() {
        if (closed) return
        closed = true
        cancelQueuedAuthorized()
        releasing = false
        val hadUnclearedTouches = dispatching || fingers.values.any { it.stroke != null }
        if (hadUnclearedTouches && !safety.snapshot().manualRecoveryRequired) {
            lockInput("无障碍连接断开，无法确认触点释放")
        }
        val waiters = releaseWaiters.toList()
        releaseWaiters.clear()
        waiters.forEach { it.complete(false) }
        refreshCaptureHoldState()
    }

    private fun submitAuthorized(
        permit: InputPermit,
        envelope: RealtimeActionEnvelope? = null,
        gadget: GadgetTap? = null,
        operation: () -> Boolean,
    ): DispatchReceipt {
        if (closed || !permits.validate(permit)) return DispatchReceipt.NOT_ACCEPTED
        if ((permit.task == InputTask.REALTIME) != (envelope != null)) return DispatchReceipt.NOT_ACCEPTED
        val request = AuthorizedRequest(permit, envelope, gadget, operation, Looper.myLooper() != handler.looper)
        if (Looper.myLooper() == handler.looper) {
            if (dispatching || releasing) return DispatchReceipt.NOT_ACCEPTED
            return runAuthorizedOnMain(request).also { drainAuthorized() }
        }
        if (!handler.post {
                if (request.cancelled || request.isCompleted()) return@post
                authorizedQueue.addLast(request)
                drainAuthorized()
            }
        ) {
            return DispatchReceipt.UNKNOWN
        }
        if (!request.done.await(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            request.cancelled = true
            val receipt = if (request.isCompleted()) request.result else DispatchReceipt.UNKNOWN
            if (receipt == DispatchReceipt.UNKNOWN) lockInput("手势确认渠道超时")
            return receipt
        }
        return request.result
    }

    private fun drainAuthorized() {
        if (closed || dispatching || releasing || pendingRestore != null) return
        while (!dispatching && !releasing && authorizedQueue.isNotEmpty()) {
            val request = authorizedQueue.removeFirst()
            runAuthorizedOnMain(request)
        }
    }

    private fun runAuthorizedOnMain(request: AuthorizedRequest): DispatchReceipt {
        if (request.cancelled || request.isCompleted()) {
            request.complete(DispatchReceipt.NOT_ACCEPTED)
            return request.result
        }
        if (closed || releasing || releaseFailed || safety.snapshot().manualRecoveryRequired ||
            !permits.validate(request.permit)
        ) {
            request.complete(DispatchReceipt.NOT_ACCEPTED)
            return request.result
        }
        val envelope = request.envelope
        if (envelope != null && !realtimeActionAllowed(envelope, request.permit)) {
            request.complete(DispatchReceipt.NOT_ACCEPTED)
            return request.result
        }
        if (ownedBatchId != request.permit.batchId) {
            if (ownedBatchId != null && fingers.isNotEmpty()) {
                request.complete(DispatchReceipt.NOT_ACCEPTED)
                return request.result
            }
            ownedBatchId = request.permit.batchId
        }
        activeAuthorized = request
        val ok = try {
            request.operation()
        } catch (error: RuntimeException) {
            Log.w("BetterGI.Gesture", "授权手势执行失败", error)
            false
        } finally {
            activeAuthorized = null
        }
        if (pendingRestore !== request) {
            val attempt = request.attempt
            request.complete(
                when {
                    attempt != null -> attempt.receipt
                    ok -> DispatchReceipt.ACCEPTED
                    else -> DispatchReceipt.NOT_ACCEPTED
                },
            )
        }
        return request.result
    }

    private fun cancelQueuedAuthorized() {
        while (authorizedQueue.isNotEmpty()) {
            authorizedQueue.removeFirst().complete(DispatchReceipt.NOT_ACCEPTED)
        }
        pendingRestore?.complete(DispatchReceipt.NOT_ACCEPTED)
        pendingRestore = null
    }

    private fun lockInput(reason: String) {
        safety.requireRecovery(safetyEpoch, reason)
        permits.revokeActive()
    }

    private fun hasCaptureHeldIntent(): Boolean =
        fingers.values.any { !it.lift }

    private fun captureAllowsHold(): Boolean = captureHoldGate?.isLive() ?: true

    private fun refreshCaptureHoldState() {
        captureHoldGate?.onHoldChanged(
            !closed && !releasing && hasCaptureHeldIntent(),
        )
    }

    private fun rejectCaptureLiveness(): Boolean {
        permits.revokeActive()
        captureHoldGate?.onHoldRejected()
        cancelQueuedAuthorized()
        if (!closed && !releasing && hasCaptureHeldIntent()) {
            ownedBatchId?.let { beginRelease(scopeBatchId = it) }
        }
        refreshCaptureHoldState()
        return false
    }

    private class Instant(val path: Path, val durationMs: Long)

    private enum class DispatchIntent { BUSINESS, CONTINUATION, BUDGET_LIFT, RESTORE, CLEANUP }

    private fun dispatchRaw(
        intent: DispatchIntent,
        gesture: GestureDescription,
        callback: AccessibilityService.GestureResultCallback,
    ): DispatchAttempt {
        if (intent == DispatchIntent.CLEANUP) {
            check(releasing && fingers.values.all { it.lift && it.stroke != null })
            return try {
                val accepted = dispatchGesture(gesture, callback, handler)
                DispatchAttempt(if (accepted) DispatchReceipt.ACCEPTED else DispatchReceipt.NOT_ACCEPTED, true)
            } catch (error: RuntimeException) {
                Log.w("BetterGI.Gesture", "抬手派发异常", error)
                DispatchAttempt(DispatchReceipt.UNKNOWN, true)
            }
        }
        val request = checkNotNull(activeAuthorized)
        val attempt = permits.dispatch(
            request.permit, request.gadget, SystemClock::elapsedRealtime,
            budgetLift = intent == DispatchIntent.BUDGET_LIFT,
            precondition = {
                !request.cancelled && !request.isCompleted() && !releasing &&
                    request.permit.batchId == ownedBatchId &&
                    (request.envelope == null || realtimeActionAllowed(request.envelope, request.permit))
            },
        ) { dispatchGesture(gesture, callback, handler) }
        if (intent != DispatchIntent.BUDGET_LIFT || attempt.receipt != DispatchReceipt.ACCEPTED) {
            request.attempt = attempt
        }
        return attempt
    }

    private fun realtimeActionAllowed(
        envelope: RealtimeActionEnvelope,
        permit: InputPermit,
    ): Boolean {
        if (envelope.batch != permit.batch) return false
        return try {
            realtimeActionGuard?.invoke(envelope) == true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun emit(
        instants: List<Instant> = emptyList(),
        intent: DispatchIntent = DispatchIntent.BUSINESS,
    ): Boolean {
        check(intent != DispatchIntent.CLEANUP || instants.isEmpty())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        if (!releasing && hasCaptureHeldIntent() && !captureAllowsHold()) {
            return rejectCaptureLiveness()
        }
        if (dispatching) return releasing
        // 从未派发过的触点抬起时不用派发，否则会变成一次多余的点按
        fingers.values.removeAll { it.lift && it.stroke == null }
        // AOSP MotionEventInjector 不为静止的继续按住生成 MOVE；空事件列表会回报取消。
        // willContinue 本身已保留按住状态，只在移动、新增、抬起或有瞬时动作时续接。
        if (instants.isEmpty() && fingers.values.none {
                it.stroke == null || it.lift || it.x != it.endX || it.y != it.endY
            }) {
            if (releasing && !dispatching && fingers.isEmpty()) finishRelease(true)
            return true
        }
        val continuing = fingers.values.any { it.stroke != null }
        if (!continuing) freshPointersInStream = 0
        val freshCount = fingers.values.count { it.stroke == null } + instants.size
        if (continuing && freshCount > 0 && freshPointersInStream + freshCount > POINTER_STREAM_BUDGET) {
            return restartPointerStream(instants)
        }
        val freshStart = if (continuing) FRESH_STROKE_DELAY_MS else 0L
        val instantEnd = instants.maxOfOrNull { freshStart + it.durationMs } ?: 0L

        val prepared = ArrayList<Pair<Finger, GestureDescription.StrokeDescription>>(fingers.size)
        try {
            // AOSP 用当前步骤中的下标生成 POINTER_DOWN：续接的旧触点必须排在新触点之前。
            // 同号触点在旧抬手回调前重新按下时，LinkedHashMap 的位置不会改变，不能直接沿用插入顺序。
            for (finger in fingers.values.sortedBy { if (it.stroke == null) 1 else 0 }) {
                val path = movePath(finger.endX, finger.endY, finger.x, finger.y)
                val start = if (finger.stroke == null) freshStart else 0L
                val duration = if (finger.lift) {
                    finger.segmentMs.coerceAtLeast(1L)
                } else {
                    // 按住的触点陪瞬时笔画一起结束，下一次派发才能紧接着排上
                    maxOf(finger.segmentMs, instantEnd - start, 1L)
                }
                prepared += finger to continueOrNew(finger.stroke, path, start, duration, willContinue = !finger.lift)
            }
        } catch (error: RuntimeException) {
            Log.w("BetterGI.Gesture", "无法续接已有触点", error)
            releaseUncertain = true
            fingers.values.forEach {
                if (it.stroke != null) {
                    it.lift = true
                    it.x = it.endX
                    it.y = it.endY
                }
            }
            lockInput("触点续接失败")
            if (releasing) finishRelease(false)
            return false
        }
        val total = prepared.size + instants.size
        if (total == 0) return true
        if (total > GestureDescription.getMaxStrokeCount()) {
            return rejectDispatch(
                releasingReason = "抬手派发被拒绝",
                inputReason = "手势派发被拒绝",
            )
        }
        val builder = GestureDescription.Builder()
        prepared.forEach { builder.addStroke(it.second) }
        instants.forEach {
            builder.addStroke(GestureDescription.StrokeDescription(it.path, freshStart, it.durationMs, false))
        }
        generation += 1
        val gen = generation
        dispatching = true
        val lifted = prepared.filter { it.first.lift }
        val attempt = dispatchRaw(
            if (continuing && intent == DispatchIntent.BUSINESS) DispatchIntent.CONTINUATION else intent,
            builder.build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    handler.post { onDispatchCompleted(gen, lifted) }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    handler.post { onExternalCancel(gen) }
                }
            },
        )
        if (attempt.receipt != DispatchReceipt.ACCEPTED) {
            if (!attempt.reachedSystem) return rejectAuthorization()
            return rejectDispatch(
                releasingReason = if (attempt.receipt == DispatchReceipt.UNKNOWN) {
                    "抬手派发结果未知"
                } else {
                    "抬手派发被拒绝"
                },
                inputReason = if (attempt.receipt == DispatchReceipt.UNKNOWN) {
                    "手势派发结果未知"
                } else {
                    "手势派发被拒绝"
                },
            )
        }
        freshPointersInStream += freshCount
        prepared.forEach { (finger, stroke) ->
            // 抬手也要等 onCompleted 才移除，否则取消和等待都会误判为空闲。
            finger.stroke = stroke
            finger.endX = finger.x
            finger.endY = finger.y
            finger.segmentMs = if (finger.lift) LIFT_MS else HOLD_SLICE_MS
        }
        return true
    }

    private fun prepareRejectedTouchesForLift() {
        fingers.values.forEach { finger ->
            if (finger.stroke != null) {
                finger.lift = true
                finger.x = finger.endX
                finger.y = finger.endY
                finger.segmentMs = LIFT_MS
            }
        }
        fingers.values.removeAll { it.stroke == null }
    }

    private fun rejectDispatch(releasingReason: String, inputReason: String): Boolean {
        dispatching = false
        val hasUnclearedTouch = fingers.values.any { it.stroke != null }
        if (releasing || hasUnclearedTouch) {
            val reason = if (releasing) releasingReason else inputReason
            lockInput(reason)
            prepareRejectedTouchesForLift()
            if (releasing) finishRelease(false)
        } else {
            fingers.values.removeAll { it.stroke == null }
        }
        refreshCaptureHoldState()
        return false
    }

    private fun rejectAuthorization(): Boolean {
        dispatching = false
        fingers.values.forEach { finger ->
            if (finger.stroke != null && !finger.lift) {
                finger.x = finger.endX
                finger.y = finger.endY
                finger.segmentMs = HOLD_SLICE_MS
            }
        }
        fingers.values.removeAll { it.stroke == null }
        refreshCaptureHoldState()
        return false
    }

    /**
     * AOSP 的旧笔画映射在全部抬手前不会清除，新指针编号会在 10 饱和并产生重复编号。
     * 达到预算时先合法抬起所有旧触点，再在完成回调中恢复仍需要的操作；不取消或另开线程。
     */
    private fun restartPointerStream(instants: List<Instant>): Boolean {
        val authorized = checkNotNull(activeAuthorized)
        if (!authorized.canWait) return rejectAuthorization()
        val builder = GestureDescription.Builder()
        try {
            fingers.values.filter { it.stroke != null }.forEach { finger ->
                builder.addStroke(finger.stroke!!.continueStroke(pointPath(finger.endX, finger.endY),
                    0L, LIFT_MS, false))
            }
        } catch (error: RuntimeException) {
            Log.w("BetterGI.Gesture", "重新分配触点前无法确认旧笔画释放", error)
            cancelQueuedAuthorized()
            releaseUncertain = true
            lockInput("触点续接失败")
            finishRelease(false)
            return false
        }
        val gen = ++generation
        dispatching = true
        val attempt = dispatchRaw(
            DispatchIntent.BUDGET_LIFT,
            builder.build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    handler.post {
                        if (gen != generation || !dispatching) return@post
                        dispatching = false
                        freshPointersInStream = 0
                        fingers.values.forEach { it.stroke = null }
                        fingers.values.removeAll { it.lift }
                        val restore = pendingRestore
                        pendingRestore = null
                        if (closed || releasing || releaseFailed || safety.snapshot().manualRecoveryRequired ||
                            restore == null || restore.cancelled || !permits.validate(restore.permit)
                        ) {
                            fingers.clear()
                            restore?.complete(DispatchReceipt.NOT_ACCEPTED)
                            if (releasing) finishRelease(true) else safety.recordRelease(safetyEpoch, true)
                        } else {
                            activeAuthorized = restore
                            try {
                                emit(instants, DispatchIntent.RESTORE)
                            } finally {
                                activeAuthorized = null
                            }
                            restore.complete(restore.attempt?.receipt ?: DispatchReceipt.NOT_ACCEPTED)
                        }
                        drainAuthorized()
                        refreshCaptureHoldState()
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    handler.post {
                        if (gen != generation || !dispatching) return@post
                        dispatching = false
                        if (closed) return@post
                        cancelQueuedAuthorized()
                        releaseUncertain = true
                        lockInput("预算重建被取消")
                        finishRelease(false)
                        refreshCaptureHoldState()
                    }
                }
            },
        )
        val accepted = attempt.receipt == DispatchReceipt.ACCEPTED
        if (accepted) {
            pendingRestore = authorized
        } else {
            if (!attempt.reachedSystem) return rejectAuthorization()
            dispatching = false
            cancelQueuedAuthorized()
            prepareRejectedTouchesForLift()
            lockInput("预算重建被拒绝")
            if (releasing) finishRelease(false)
            refreshCaptureHoldState()
        }
        return accepted
    }

    /** 连续笔画在完成后仍按下；只在系统确认完成后消费下一个瞬时动作或触点更新。 */
    private fun onDispatchCompleted(
        gen: Int,
        lifted: List<Pair<Finger, GestureDescription.StrokeDescription>> = emptyList(),
    ) {
        if (gen != generation || !dispatching) return
        dispatching = false
        lifted.forEach { (finger, stroke) ->
            if (fingers[finger.id] === finger && finger.stroke === stroke) fingers.remove(finger.id)
        }
        if (releasing) {
            if (fingers.isEmpty()) finishRelease(true) else emitRelease()
            refreshCaptureHoldState()
            return
        }
        if (closed || releaseFailed || safety.snapshot().manualRecoveryRequired) {
            cancelQueuedAuthorized()
            if (lifted.isNotEmpty() && fingers.isEmpty()) safety.recordRelease(safetyEpoch, true)
            refreshCaptureHoldState()
            return
        }
        drainAuthorized()
        refreshCaptureHoldState()
    }

    private fun onExternalCancel(gen: Int) {
        if (gen != generation || !dispatching) return
        dispatching = false
        if (closed) return
        cancelQueuedAuthorized()
        val cleanupCancelled = releasing || fingers.values.any { it.lift }
        val hasUnclearedTouch = fingers.values.any { it.stroke != null }
        if (!cleanupCancelled && !hasUnclearedTouch) {
            refreshCaptureHoldState()
            return
        }
        fingers.values.forEach {
            if (it.stroke != null) {
                it.lift = true
                it.x = it.endX
                it.y = it.endY
            }
        }
        releaseUncertain = true
        lockInput(if (cleanupCancelled) "抬手被取消" else "手势被系统取消")
        finishRelease(false)
        refreshCaptureHoldState()
    }

    private fun continueOrNew(
        previous: GestureDescription.StrokeDescription?,
        path: Path,
        startMs: Long,
        duration: Long,
        willContinue: Boolean,
    ): GestureDescription.StrokeDescription {
        if (previous == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return GestureDescription.StrokeDescription(path, startMs, duration, willContinue)
        }
        return previous.continueStroke(path, 0, duration, willContinue)
    }

    private fun dispatchSimple(path: Path, duration: Long): Boolean {
        if (dispatching) return false
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val gen = ++generation
        dispatching = true
        val attempt = dispatchRaw(
            DispatchIntent.BUSINESS,
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    handler.post { onDispatchCompleted(gen) }
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    handler.post { onExternalCancel(gen) }
                }
            },
        )
        if (attempt.receipt != DispatchReceipt.ACCEPTED) {
            dispatching = false
            return false
        }
        return true
    }

    private fun runSync(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == handler.looper) return block()
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val posted = handler.post {
            try {
                result.set(block())
            } catch (_: IllegalArgumentException) {
                // 坐标为负等非法路径。不能让异常打到主线程 Looper 上把无障碍进程带崩
                result.set(false)
            } finally {
                latch.countDown()
            }
        }
        if (!posted || !latch.await(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            if (!closed) lockInput("手势确认渠道超时")
            return false
        }
        return result.get()
    }

    private companion object {
        const val PAD_ID = "pad"
        const val DRAG_ID = "drag"

        /** 按住和改变方向时每段的时长。续段排在队尾，太长会让后面的点按变慢。 */
        const val HOLD_SLICE_MS = 30L
        const val LIFT_MS = 20L

        /** 续接手势里新笔画的起始时刻，见类注释第 2 条。 */
        const val FRESH_STROKE_DELAY_MS = 1L
        const val SYNC_TIMEOUT_MS = 3000L
        const val POINTER_STREAM_BUDGET = 8

        /** 零长度路径由系统按点按处理，终点等于起点，便于续接。 */
        fun pointPath(x: Float, y: Float): Path = Path().apply {
            moveTo(x, y)
            lineTo(x, y)
        }

        fun movePath(x1: Float, y1: Float, x2: Float, y2: Float): Path {
            return Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
        }
    }
}
