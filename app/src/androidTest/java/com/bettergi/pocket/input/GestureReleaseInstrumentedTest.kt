package com.bettergi.pocket.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** 使用真实 Android 笔画及主线程，手动控制系统回调顺序；不向游戏注入触控。 */
@RunWith(AndroidJUnit4::class)
class GestureReleaseInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun <T> onMain(action: () -> T): T {
        val value = AtomicReference<T>()
        val failure = AtomicReference<Throwable>()
        instrumentation.runOnMainSync {
            try { value.set(action()) } catch (error: Throwable) { failure.set(error) }
        }
        failure.get()?.let { throw it }
        return value.get()
    }

    private data class Dispatch(
        val gesture: GestureDescription,
        val callback: AccessibilityService.GestureResultCallback,
    )

    private inner class Harness(
        val safety: TouchSafetyState = TouchSafetyState(),
        val authority: InputPermitAuthority = InputPermitAuthority(
            newConnectionId = { "test-connection" },
            inputAllowed = { !safety.snapshot().manualRecoveryRequired && safety.snapshot().releaseConfirmed },
            onUnknown = { safety.requireRecovery(safety.currentEpoch(), it) },
        ),
        val captureHoldGate: CaptureHoldGate? = null,
    ) {
        val pending = ArrayDeque<Dispatch>()
        var accept = true
        var failure: RuntimeException? = null
        val composer = onMain {
            GestureComposer(Handler(Looper.getMainLooper()), { gesture, callback, _ ->
                failure?.let { throw it }
                if (accept) pending.addLast(Dispatch(gesture, callback!!))
                accept
            }, safety, authority, captureHoldGate)
        }

        init {
            authority.connect()
        }

        fun finish(cancel: Boolean = false) {
            onMain {
                val dispatch = pending.removeFirst()
                if (cancel) dispatch.callback.onCancelled(dispatch.gesture)
                else dispatch.callback.onCompleted(dispatch.gesture)
            }
            instrumentation.waitForIdleSync()
        }

        fun release(timeoutMs: Long = 2000L, interrupted: AtomicBoolean? = null): FutureTask<Boolean> {
            val task = FutureTask {
                if (interrupted != null) Thread.currentThread().interrupt()
                val ok = composer.releaseAllAndWait(timeoutMs)
                interrupted?.set(Thread.currentThread().isInterrupted)
                ok
            }
            val thread = Thread(task, "TouchReleaseTest")
            thread.start()
            // 等调用线程进入 latch 等待后，再处理主线程已入队的释放请求。
            val deadline = SystemClock.uptimeMillis() + 1000L
            while (!task.isDone && thread.state != Thread.State.TIMED_WAITING) {
                check(SystemClock.uptimeMillis() < deadline) { "释放线程未进入等待" }
                SystemClock.sleep(5)
            }
            instrumentation.waitForIdleSync()
            return task
        }

        fun prepareBudgetOverflow() {
            onMain {
                assertTrue(composer.padHold(100, 100))
                assertTrue(composer.dragBegin(400, 400))
            }
            finish()
            finish()
            repeat(6) {
                onMain { assertTrue(composer.tap(700, 700, 30)) }
                finish()
            }
        }
    }

    @Test
    fun releasingDuringPointerStreamResetDoesNotReplayHeldInputsOrQueuedClick() {
        val h = Harness()
        onMain { assertTrue(h.composer.padHold(100, 100)) }
        h.finish()
        onMain { assertTrue(h.composer.dragBegin(400, 400)) }
        h.finish()
        repeat(6) {
            onMain { assertTrue(h.composer.tap(700, 700, 30)) }
            h.finish()
        }
        onMain {
            assertTrue(h.composer.tap(700, 700, 30))
            val lift = h.pending.single().gesture
            assertEquals(2, lift.strokeCount)
            assertFalse(lift.getStroke(0).willContinue())
            assertFalse(lift.getStroke(1).willContinue())
        }
        val release = h.release()
        h.finish()
        assertTrue(release.get(1, TimeUnit.SECONDS))
        onMain {
            assertTrue(h.pending.isEmpty())
            assertFalse(h.composer.hasHold())
            assertTrue(h.composer.tap(800, 800, 30))
        }
        h.finish()
    }

    @Test
    fun repressedPadAlwaysStartsAfterContinuingViewStroke() {
        val h = Harness()
        onMain { assertTrue(h.composer.padHold(100, 100)) }
        h.finish()
        onMain { assertTrue(h.composer.dragBegin(400, 400)) }
        h.finish()
        onMain {
            assertTrue(h.composer.padRelease())
            // 旧 pad 尚未完成抬手，同号新 pad 在 LinkedHashMap 中仍位于 drag 前面。
            assertTrue(h.composer.padHold(200, 200))
        }
        h.finish()
        onMain {
            val next = h.pending.single().gesture
            assertEquals(2, next.strokeCount)
            assertEquals(0L, next.getStroke(0).startTime)
            assertEquals(1L, next.getStroke(1).startTime)
            val bounds = android.graphics.RectF()
            next.getStroke(0).path.computeBounds(bounds, true)
            assertEquals(400f, bounds.left)
            next.getStroke(1).path.computeBounds(bounds, true)
            assertEquals(200f, bounds.left)
        }
        h.finish()
        val release = h.release()
        h.finish()
        assertTrue(release.get(1, TimeUnit.SECONDS))
        onMain { assertFalse(h.composer.hasHold()) }
    }

    @Test
    fun cancelledOldLiftRejectsPendingSameIdPress() {
        val h = Harness()
        onMain { assertTrue(h.composer.padHold(100, 100)) }
        h.finish()
        onMain {
            assertTrue(h.composer.padRelease())
            assertTrue(h.composer.padHold(200, 200))
        }
        assertEquals(1, h.pending.size)
        h.finish(cancel = true)
        instrumentation.waitForIdleSync()
        onMain {
            assertTrue("旧抬手取消后不能自动补发新按下", h.pending.isEmpty())
            assertFalse(h.composer.padHold(300, 300))
            assertFalse(h.composer.tap(300, 300, 50))
        }
    }

    @Test
    fun recoveryLockPersistsAcrossComposerRebuildAndOldCallbackDoesNotAffectNewBatch() {
        val safety = TouchSafetyState()
        val first = Harness(safety)
        onMain {
            assertTrue(first.composer.padHold(100, 100))
            first.composer.onConnectionLost()
            assertTrue(first.composer.manualRecoveryRequired())
            assertFalse(first.composer.tap(200, 200, 50))
        }
        val second = Harness(safety)
        onMain {
            assertTrue("重建对象不能清除锁定", second.composer.manualRecoveryRequired())
            assertFalse(second.composer.tap(200, 200, 50))
            assertTrue(second.composer.recoverInput())
            assertFalse(second.composer.manualRecoveryRequired())
            assertTrue(second.composer.tap(300, 300, 50))
        }
        assertEquals(1, second.pending.size)
        first.finish()
        instrumentation.waitForIdleSync()
        onMain {
            assertFalse(second.composer.manualRecoveryRequired())
            assertEquals("旧连接回调不能影响新批次", 1, second.pending.size)
        }
        second.finish()
        onMain {
            assertTrue(second.pending.isEmpty())
            assertFalse(second.composer.manualRecoveryRequired())
        }
    }

    @Test
    fun normalDisconnectWhileConfirmedIdleDoesNotRequireRecovery() {
        val safety = TouchSafetyState()
        val first = Harness(safety)
        onMain { first.composer.onConnectionLost() }
        assertFalse(safety.snapshot().manualRecoveryRequired)
        val second = Harness(safety)
        onMain { assertTrue(second.composer.tap(200, 200, 50)) }
        second.finish()
        onMain { assertTrue(second.pending.isEmpty()) }
    }

    @Test
    fun rebuiltComposerCannotConfirmUnknownReleaseFromEmptyTouchTable() {
        val safety = TouchSafetyState()
        assertTrue(safety.requireRecovery(0L, "等待抬手超时"))
        val h = Harness(safety)
        assertFalse(h.release().get(1, TimeUnit.SECONDS))
        onMain {
            assertTrue(h.composer.manualRecoveryRequired())
            assertFalse(h.composer.releaseConfirmed())
            assertFalse(h.composer.tap(300, 300, 30))
            assertTrue(h.composer.recoverInput())
            assertTrue(h.composer.tap(300, 300, 30))
        }
        h.finish()
    }

    @Test
    fun safetyStatePersistsLockAndLateReleaseUntilExplicitRecovery() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("touch_safety_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val first = TouchSafetyState()
            first.attachStorage(prefs)
            assertTrue(first.requireRecovery(0L, "等待抬手超时"))
            first.recordRelease(0L, true)
            assertTrue(first.snapshot().manualRecoveryRequired)
            assertTrue(first.snapshot().releaseConfirmed)

            val rebuilt = TouchSafetyState()
            rebuilt.attachStorage(prefs)
            assertTrue(rebuilt.snapshot().manualRecoveryRequired)
            assertEquals("等待抬手超时", rebuilt.snapshot().reason)
            assertTrue(rebuilt.snapshot().releaseConfirmed)
            assertNull("旧批次不能清除新状态的锁定", rebuilt.recover(1L))
            assertTrue(rebuilt.snapshot().manualRecoveryRequired)
            assertEquals(1L, rebuilt.recover(0L))

            val afterRecovery = TouchSafetyState()
            afterRecovery.attachStorage(prefs)
            assertFalse(afterRecovery.snapshot().manualRecoveryRequired)
            assertTrue(afterRecovery.snapshot().releaseConfirmed)
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun externalCancelOfHeldTouchLocksInputWithoutRebuilding() {
        val h = Harness()
        onMain {
            assertTrue(h.composer.padHold(100, 100))
            assertTrue(h.composer.dragBegin(400, 400))
        }
        h.finish()
        onMain { assertTrue(h.composer.dragStep(450, 450, 40)) }
        h.finish(cancel = true)
        instrumentation.waitForIdleSync()
        onMain {
            assertTrue("系统取消不能自动重建持续触点", h.pending.isEmpty())
            assertTrue(h.composer.manualRecoveryRequired())
            assertEquals("手势被系统取消", h.composer.manualRecoveryReason())
            assertFalse(h.composer.padHold(200, 200))
            assertFalse(h.composer.tap(300, 300, 50))
        }
        val replacement = Harness(h.safety)
        onMain {
            assertTrue("重建对象不能绕过取消锁定", replacement.composer.manualRecoveryRequired())
            assertFalse(replacement.composer.tap(300, 300, 50))
        }
    }

    @Test
    fun rejectedBudgetRebuildLocksInputAndNeverCreatesFreshDown() {
        val h = Harness()
        h.prepareBudgetOverflow()
        onMain { h.accept = false }
        onMain { assertFalse(h.composer.tap(700, 700, 30)) }
        instrumentation.waitForIdleSync()
        onMain {
            assertTrue(h.pending.isEmpty())
            assertTrue(h.composer.hasHold())
            assertTrue(h.composer.manualRecoveryRequired())
            assertEquals("预算重建被拒绝", h.composer.manualRecoveryReason())
            assertFalse(h.composer.padHold(200, 200))
            assertFalse(h.composer.tap(800, 800, 30))
            h.accept = true
        }
        val cleanup = h.release()
        val lift = h.pending.single().gesture
        assertEquals(2, lift.strokeCount)
        for (index in 0..1) assertFalse(lift.getStroke(index).willContinue())
        h.finish()
        assertTrue(cleanup.get(1, TimeUnit.SECONDS))
        onMain {
            assertFalse(h.composer.hasHold())
            assertTrue(h.composer.manualRecoveryRequired())
            assertTrue(h.composer.recoverInput())
            assertTrue(h.composer.tap(800, 800, 30))
        }
        h.finish()
    }

    @Test
    fun cancelledBudgetRebuildLocksInputAndDoesNotResumeHoldsOrTap() {
        val h = Harness()
        h.prepareBudgetOverflow()
        onMain { assertTrue(h.composer.tap(700, 700, 30)) }
        val lift = h.pending.single().gesture
        assertEquals(2, lift.strokeCount)
        for (index in 0..1) assertFalse(lift.getStroke(index).willContinue())
        h.finish(cancel = true)
        instrumentation.waitForIdleSync()
        onMain {
            assertTrue(h.pending.isEmpty())
            assertTrue(h.composer.hasHold())
            assertTrue(h.composer.manualRecoveryRequired())
            assertEquals("预算重建被取消", h.composer.manualRecoveryReason())
            assertFalse(h.composer.releaseConfirmed())
            assertFalse(h.composer.tap(800, 800, 30))
            assertFalse(h.composer.padHold(200, 200))
        }
        assertFalse(h.release().get(1, TimeUnit.SECONDS))
        val replacement = Harness(h.safety)
        onMain {
            assertTrue(replacement.composer.manualRecoveryRequired())
            assertFalse(replacement.composer.tap(800, 800, 30))
        }
    }

    @Test
    fun repeatedBudgetRebuildsResumeOnlyCurrentHoldsAndTriggeringTaps() {
        val h = Harness()
        h.prepareBudgetOverflow()
        var rebuilds = 0
        repeat(12) {
            onMain { assertTrue(h.composer.tap(700, 700, 30)) }
            val next = h.pending.single().gesture
            if (next.strokeCount == 2) {
                for (index in 0..1) assertFalse(next.getStroke(index).willContinue())
                h.finish()
                val resumed = h.pending.single().gesture
                assertEquals("重建结束后应恢复两个持续触点和触发重建的点按", 3, resumed.strokeCount)
                assertTrue(resumed.getStroke(0).willContinue())
                assertTrue(resumed.getStroke(1).willContinue())
                assertFalse(resumed.getStroke(2).willContinue())
                h.finish()
                rebuilds += 1
            } else {
                assertEquals(3, next.strokeCount)
                h.finish()
            }
        }
        assertTrue("长序列应多次触发预算重建", rebuilds >= 2)
        val release = h.release()
        val lift = h.pending.single().gesture
        assertEquals(2, lift.strokeCount)
        for (index in 0..1) assertFalse(lift.getStroke(index).willContinue())
        h.finish()
        assertTrue(release.get(1, TimeUnit.SECONDS))
        onMain {
            assertTrue(h.pending.isEmpty())
            assertFalse(h.composer.hasHold())
        }
    }

    @Test
    fun repeatedReleaseRequestsMergeOntoOneLift() {
        val h = Harness()
        onMain { assertTrue(h.composer.padHold(100, 100)) }
        val first = h.release()
        val second = h.release()
        assertFalse(first.isDone)
        assertFalse(second.isDone)
        assertEquals(1, h.pending.size)
        h.finish()
        assertEquals(1, h.pending.size)
        val lift = h.pending.single().gesture
        assertFalse(lift.getStroke(0).willContinue())
        h.finish()
        assertTrue(first.get(1, TimeUnit.SECONDS))
        assertTrue(second.get(1, TimeUnit.SECONDS))
        onMain {
            assertTrue(h.pending.isEmpty())
            assertFalse(h.composer.hasHold())
            assertTrue(h.composer.tap(300, 300, 30))
        }
        h.finish()
    }

    @Test
    fun rejectedFreshHoldDoesNotCountAsHoldOrRequireRecovery() {
        val h = Harness()
        onMain {
            h.accept = false
            assertFalse(h.composer.padHold(100, 100))
            assertFalse(h.composer.hasHold())
            assertFalse(h.composer.manualRecoveryRequired())
            h.accept = true
            assertTrue(h.composer.tap(300, 300, 30))
        }
        h.finish()
        onMain { assertTrue(h.pending.isEmpty()) }
    }

    @Test
    fun throwingDispatchWithHeldTouchLocksInsteadOfCrashing() {
        val h = Harness()
        onMain { assertTrue(h.composer.padHold(100, 100)) }
        h.finish()
        onMain {
            h.failure = IllegalStateException("dispatch failed")
            assertFalse(h.composer.padHold(150, 150))
            assertTrue(h.composer.manualRecoveryRequired())
            assertEquals("手势派发被拒绝", h.composer.manualRecoveryReason())
            assertFalse(h.composer.tap(300, 300, 30))
        }
    }

    @Test
    fun repressAndReleaseDuringBudgetRebuildResumeOnlyRequestedHolds() {
        val h = Harness()
        h.prepareBudgetOverflow()
        onMain { assertTrue(h.composer.tap(700, 700, 30)) }
        assertTrue(h.pending.single().gesture.strokeCount == 2)
        onMain {
            assertTrue(h.composer.padRelease())
            assertTrue(h.composer.padHold(250, 250))
            assertTrue(h.composer.tap(800, 800, 30))
        }
        h.finish()
        val resumed = h.pending.single().gesture
        assertEquals(3, resumed.strokeCount)
        assertTrue(resumed.getStroke(0).willContinue())
        assertTrue(resumed.getStroke(1).willContinue())
        assertFalse(resumed.getStroke(2).willContinue())
        val bounds = android.graphics.RectF()
        resumed.getStroke(1).path.computeBounds(bounds, true)
        assertEquals(250f, bounds.left)
        h.finish()
        h.finish()
        val release = h.release()
        val lift = h.pending.single().gesture
        assertEquals(2, lift.strokeCount)
        for (index in 0..1) assertFalse(lift.getStroke(index).willContinue())
        h.finish()
        assertTrue(release.get(1, TimeUnit.SECONDS))
        onMain { assertFalse(h.composer.hasHold()) }
    }

    @Test
    fun pinchDispatchesTwoSynchronizedStrokesAndLiftsBoth() {
        val h = Harness()
        onMain {
            assertTrue(h.composer.pinch(1000, 700, 200, 600, 400))
            val gesture = h.pending.single().gesture
            assertEquals(2, gesture.strokeCount)
            for (index in 0..1) {
                val stroke = gesture.getStroke(index)
                assertEquals(0L, stroke.startTime)
                assertEquals(400L, stroke.duration)
                assertFalse(stroke.willContinue())
                val path = android.graphics.PathMeasure(stroke.path, false)
                val point = FloatArray(2)
                path.getPosTan(0f, point, null)
                assertEquals(if (index == 0) 900f else 1100f, point[0])
                path.getPosTan(path.length, point, null)
                assertEquals(if (index == 0) 700f else 1300f, point[0])
                assertEquals(700f, point[1])
            }
        }
        h.finish()
        onMain {
            assertTrue(h.pending.isEmpty())
            assertFalse(h.composer.hasHold())
        }
    }

    @Test
    fun queuedPinchKeepsBothFingersInOneGesture() {
        val h = Harness()
        onMain {
            assertTrue(h.composer.tap(100, 100, 50))
            assertTrue(h.composer.pinch(1000, 700, 600, 200, 400))
            assertEquals(1, h.pending.size)
        }
        h.finish()
        onMain {
            val gesture = h.pending.single().gesture
            assertEquals(2, gesture.strokeCount)
            assertEquals(gesture.getStroke(0).startTime, gesture.getStroke(1).startTime)
            assertEquals(gesture.getStroke(0).duration, gesture.getStroke(1).duration)
        }
        h.finish()
        onMain { assertTrue(h.pending.isEmpty()) }
    }

    @Test
    fun waitsForLiftCallbackAndDiscardsQueuedTap() {
        val h = Harness()
        onMain {
            assertTrue(h.composer.padHold(100, 100))
            assertTrue(h.composer.tap(200, 200, 50))
        }
        val release = h.release()
        assertFalse(release.isDone)
        onMain { assertFalse(h.composer.tap(300, 300, 50)) }
        h.finish() // 先完成旧按住段，才能续接抬手。
        onMain {
            assertEquals(1, h.pending.size)
            val lift = h.pending.first().gesture
            assertEquals(1, lift.strokeCount) // 已排队的点按没有混进释放笔画。
            assertFalse(lift.getStroke(0).willContinue())
            assertTrue(h.composer.hasHold())
        }
        assertFalse(release.isDone)
        h.finish()
        assertTrue(release.get(1, TimeUnit.SECONDS))
        onMain {
            assertFalse(h.composer.hasHold())
            assertTrue(h.pending.isEmpty())
            assertTrue(h.composer.tap(300, 300, 50))
        }
        h.finish()
    }

    @Test
    fun cancelledMultiTouchReleaseDoesNotRepressOrClaimSuccessOnRetry() {
        val h = Harness()
        onMain {
            assertTrue(h.composer.padHold(100, 100))
            assertTrue(h.composer.dragBegin(400, 400))
        }
        h.finish()
        // 两个触点的按住段尚在执行，再排一个视角移动，释放应丢弃这个移动。
        onMain { assertTrue(h.composer.dragStep(450, 450, 80)) }
        val release = h.release()
        h.finish()
        onMain {
            val gesture = h.pending.first().gesture
            assertEquals(2, gesture.strokeCount)
            assertFalse(gesture.getStroke(0).willContinue())
            assertFalse(gesture.getStroke(1).willContinue())
            val bounds = android.graphics.RectF()
            gesture.getStroke(1).path.computeBounds(bounds, true)
            assertEquals(400f, bounds.left)
            assertEquals(400f, bounds.top)
            assertEquals(400f, bounds.right)
            assertEquals(400f, bounds.bottom)
        }
        h.finish(cancel = true)
        assertFalse(release.get(1, TimeUnit.SECONDS))
        assertFalse(h.release().get(1, TimeUnit.SECONDS))
        onMain {
            assertTrue(h.pending.isEmpty())
            assertFalse(h.composer.tap(300, 300, 50))
            assertTrue(h.composer.manualRecoveryRequired())
            assertEquals("抬手被取消", h.composer.manualRecoveryReason())
            assertFalse(h.composer.releaseConfirmed())
        }
    }

    @Test
    fun rejectedLiftKeepsOldStrokeForRetry() {
        val h = Harness()
        onMain { assertTrue(h.composer.padHold(100, 100)) }
        h.finish()
        onMain { h.accept = false }
        assertFalse(h.release().get(1, TimeUnit.SECONDS))
        onMain {
            assertTrue(h.composer.hasHold())
            assertTrue(h.composer.manualRecoveryRequired())
            assertEquals("抬手派发被拒绝", h.composer.manualRecoveryReason())
            assertFalse(h.composer.padHold(200, 200))
            h.accept = true
        }
        val retry = h.release()
        assertFalse(retry.isDone)
        h.finish()
        assertTrue(retry.get(1, TimeUnit.SECONDS))
        onMain {
            assertFalse(h.composer.hasHold())
            assertTrue("清理重试不能自动解除人工恢复", h.composer.manualRecoveryRequired())
            assertFalse(h.composer.tap(300, 300, 50))
            assertTrue(h.composer.recoverInput())
            assertTrue(h.composer.tap(300, 300, 50))
        }
        h.finish()
    }

    @Test
    fun timeoutStaysLockedAfterLateLiftUntilExplicitRecovery() {
        val h = Harness()
        onMain { assertTrue(h.composer.padHold(100, 100)) }
        h.finish()
        assertFalse(h.release(100).get(1, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
        onMain {
            assertTrue(h.composer.hasHold())
            assertTrue(h.composer.manualRecoveryRequired())
            assertEquals("等待抬手超时", h.composer.manualRecoveryReason())
            assertFalse(h.composer.releaseConfirmed())
            assertFalse(h.composer.tap(300, 300, 50))
        }
        h.finish()
        instrumentation.waitForIdleSync()
        assertTrue(h.release().get(1, TimeUnit.SECONDS))
        onMain {
            assertFalse(h.composer.hasHold())
            assertTrue("迟到成功只更新释放状态", h.composer.releaseConfirmed())
            assertTrue("迟到成功不能解除人工恢复锁定", h.composer.manualRecoveryRequired())
            assertFalse(h.composer.tap(300, 300, 50))
            assertTrue(h.composer.recoverInput())
            assertFalse(h.composer.manualRecoveryRequired())
            assertTrue(h.composer.tap(300, 300, 50))
        }
        h.finish()
    }

    @Test
    fun interruptedWorkerStillWaitsForInstantAndRestoresInterruptFlag() {
        val h = Harness()
        onMain { assertTrue(h.composer.tap(100, 100, 100)) }
        val interrupted = AtomicBoolean()
        val release = h.release(interrupted = interrupted)
        assertFalse(release.isDone)
        h.finish()
        assertTrue(release.get(1, TimeUnit.SECONDS))
        assertTrue(interrupted.get())
    }

    @Test
    fun cancelledInstantWithNoHoldDoesNotReportAnEmptyListAsReleased() {
        val h = Harness()
        onMain { assertTrue(h.composer.tap(100, 100, 100)) }
        val release = h.release()
        h.finish(cancel = true)
        assertFalse(release.get(1, TimeUnit.SECONDS))
        assertFalse(h.release().get(1, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
        onMain {
            assertTrue(h.composer.manualRecoveryRequired())
            assertEquals("抬手被取消", h.composer.manualRecoveryReason())
            assertFalse(h.composer.releaseConfirmed())
        }
    }

    @Test
    fun authorizedDispatchReturnsAcceptedOnlyAfterGestureSubmission() {
        val h = Harness()
        val permit = h.authority.open(InputTask.REALTIME, 1L).permit!!
        onMain {
            assertEquals(DispatchReceipt.ACCEPTED, h.composer.tap(permit, 100, 200, 30))
        }
        assertEquals(1, h.pending.size)
        h.finish()

        onMain { h.accept = false }
        onMain {
            assertEquals(DispatchReceipt.NOT_ACCEPTED, h.composer.tap(permit, 120, 220, 30))
            assertTrue(h.authority.validate(permit))
            assertFalse(h.composer.manualRecoveryRequired())
        }
    }

    @Test
    fun revokeBeforeQueuedAuthorizedDispatchCompletesProducesNoGesture() {
        val h = Harness()
        val permit = h.authority.open(InputTask.PATHING, 2L).permit!!
        onMain { assertEquals(DispatchReceipt.ACCEPTED, h.composer.padHold(permit, 100, 100)) }
        val queued = FutureTask { h.composer.tap(permit, 200, 200, 30) }
        val queuedThread = Thread(queued, "AuthorizedTapTest").apply { start() }
        val deadline = SystemClock.uptimeMillis() + 1000L
        while (queuedThread.state != Thread.State.WAITING &&
            queuedThread.state != Thread.State.TIMED_WAITING &&
            SystemClock.uptimeMillis() < deadline
        ) {
            SystemClock.sleep(5)
        }
        assertTrue("tap should be waiting behind the active stroke", queuedThread.state in setOf(
            Thread.State.WAITING,
            Thread.State.TIMED_WAITING,
        ))
        assertTrue(h.authority.revoke(permit))
        h.finish()
        assertEquals(DispatchReceipt.NOT_ACCEPTED, queued.get(1, TimeUnit.SECONDS))
        onMain {
            assertTrue("revoked queued tap must not reach dispatchGesture", h.pending.isEmpty())
            assertFalse(h.composer.manualRecoveryRequired())
        }
        val cleanup = h.release()
        h.finish()
        assertTrue(cleanup.get(1, TimeUnit.SECONDS))
    }

    @Test
    fun unknownAuthorizedDispatchLocksAndRevokesWithoutRetry() {
        val h = Harness()
        val permit = h.authority.open(InputTask.REALTIME, 3L).permit!!
        onMain { h.failure = IllegalStateException("binder dropped") }
        onMain {
            assertEquals(DispatchReceipt.UNKNOWN, h.composer.tap(permit, 300, 300, 30))
            assertTrue(h.composer.manualRecoveryRequired())
            assertFalse(h.authority.validate(permit))
            assertEquals(DispatchReceipt.NOT_ACCEPTED, h.composer.tap(permit, 310, 310, 30))
            assertTrue("unknown outcome must not be replayed", h.pending.isEmpty())
        }
    }

    @Test
    fun expiredCaptureLivenessRejectsContinuationAndLiftsExistingHold() {
        var live = true
        var rejected = 0
        val holdStates = ArrayList<Boolean>()
        val gate = object : CaptureHoldGate {
            override fun isLive(): Boolean = live
            override fun onHoldChanged(active: Boolean) {
                holdStates += active
            }
            override fun onHoldRejected() {
                rejected += 1
            }
        }
        val h = Harness(captureHoldGate = gate)
        val permit = h.authority.open(InputTask.PATHING, 12L).permit!!
        onMain {
            assertEquals(DispatchReceipt.ACCEPTED, h.composer.padHold(permit, 100, 100))
            assertEquals(true, holdStates.last())
        }
        h.finish()
        onMain {
            live = false
            assertEquals(
                DispatchReceipt.NOT_ACCEPTED,
                h.composer.dragStep(permit, 140, 140, 30L),
            )
            assertFalse("stalled capture revokes the permit", h.authority.validate(permit))
            assertEquals(1, rejected)
            val lift = h.pending.single().gesture
            assertFalse("existing hold is lifted in place", lift.getStroke(0).willContinue())
        }
        h.finish()
        instrumentation.waitForIdleSync()
        onMain {
            assertFalse(h.composer.hasHold())
            assertFalse(h.composer.manualRecoveryRequired())
            assertTrue(h.composer.releaseConfirmed())
            assertEquals(false, holdStates.last())

            val blocked = h.authority.open(InputTask.PATHING, 13L).permit!!
            assertEquals(
                DispatchReceipt.NOT_ACCEPTED,
                h.composer.padHold(blocked, 200, 200),
            )
            assertFalse(h.authority.validate(blocked))
            assertEquals(2, rejected)
            assertTrue("no touch may be injected on stale capture", h.pending.isEmpty())
        }
    }

    @Test
    fun scopedCleanupWorksAfterRevokeAndOldBatchCannotLiftReplacement() {
        val h = Harness()
        val first = h.authority.open(InputTask.PATHING, 4L).permit!!
        onMain { assertEquals(DispatchReceipt.ACCEPTED, h.composer.padHold(first, 100, 100)) }
        h.finish()
        assertTrue(h.authority.revoke(first))
        onMain {
            assertEquals(DispatchReceipt.NOT_ACCEPTED, h.composer.padHold(first, 150, 150))
            assertTrue(h.composer.releaseBatch(first.connectionId, first.batchId))
        }
        assertTrue(h.pending.single().gesture.let { !it.getStroke(0).willContinue() })
        h.finish()
        onMain {
            assertFalse(h.composer.hasHold())
            assertFalse(h.composer.manualRecoveryRequired())
        }

        val second = h.authority.open(InputTask.REALTIME, 5L).permit!!
        onMain { assertEquals(DispatchReceipt.ACCEPTED, h.composer.padHold(second, 200, 200)) }
        h.finish()
        onMain {
            assertTrue("old batch cleanup stays idempotent", h.composer.releaseBatch(first.connectionId, first.batchId))
            assertTrue("replacement batch remains pressed", h.composer.hasHold())
            assertTrue("no extra gesture may be emitted for the old batch", h.pending.isEmpty())
            assertTrue(h.composer.releaseBatch(second.connectionId, second.batchId))
        }
        val lift = h.pending.single().gesture
        assertFalse(lift.getStroke(0).willContinue())
        h.finish()
        onMain {
            assertFalse(h.composer.hasHold())
            assertFalse(h.composer.manualRecoveryRequired())
        }
    }

    @Test
    fun composerGettersFromProviderThreadWaitForHandlerState() {
        val h = Harness()
        val mainEntered = CountDownLatch(1)
        val releaseMain = CountDownLatch(1)
        val blocker = Thread({
            instrumentation.runOnMainSync {
                mainEntered.countDown()
                releaseMain.await(3, TimeUnit.SECONDS)
            }
        }, "MainHandlerBlocker").apply { start() }
        assertTrue(mainEntered.await(1, TimeUnit.SECONDS))
        val canStart = FutureTask { h.composer.canStartNewBatch() }
        val hasHold = FutureTask { h.composer.hasHold() }
        Thread(canStart, "CanStartReader").start()
        Thread(hasHold, "HasHoldReader").start()
        SystemClock.sleep(150)
        assertFalse("provider getter must block on handler state", canStart.isDone)
        assertFalse("hold query must block on handler state", hasHold.isDone)
        releaseMain.countDown()
        blocker.join(1000)
        assertTrue(canStart.get(1, TimeUnit.SECONDS))
        assertFalse(hasHold.get(1, TimeUnit.SECONDS))
    }

    @Test
    fun concurrentComposerReadsDoNotRaceHandlerMutations() {
        val h = Harness()
        val permit = h.authority.open(InputTask.PATHING, 6L).permit!!
        val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val readers = List(2) { index ->
            Thread({
                repeat(40) {
                    try {
                        h.composer.canStartNewBatch()
                        h.composer.hasHold()
                    } catch (error: Throwable) {
                        failures += error
                    }
                }
            }, "ComposerReader-$index").apply { start() }
        }
        repeat(40) { index ->
            onMain {
                assertEquals(
                    DispatchReceipt.ACCEPTED,
                    h.composer.tap(permit, 100 + index, 100, 25),
                )
            }
            h.finish()
        }
        readers.forEach { it.join(2000) }
        assertTrue(failures.joinToString(), failures.isEmpty())
        val cleanup = h.release()
        assertTrue(cleanup.get(1, TimeUnit.SECONDS))
        onMain { assertFalse(h.composer.hasHold()) }
    }
}
