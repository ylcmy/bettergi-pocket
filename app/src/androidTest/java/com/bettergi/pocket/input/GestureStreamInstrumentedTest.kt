package com.bettergi.pocket.input

import android.app.UiAutomation
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bettergi.pocket.debug.GestureProbeActivity
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

/** 需要已连接无障碍；真实经过系统输入派发，40 次点击必须全部送达测试界面。 */
@RunWith(AndroidJUnit4::class)
class GestureStreamInstrumentedTest {
    @After
    fun clearTestEvidence() {
        InputAccessibilityService.disableDebugForegroundForTest()
    }

    private lateinit var permit: InputPermit

    private fun connectAndConfirmIdle(scenario: ActivityScenario<GestureProbeActivity>) {
        InputAccessibilityService.attach(InstrumentationRegistry.getInstrumentation().targetContext)
        awaitConnection(true)
        assertTrue("需要人工确认触控正常后恢复", !InputAccessibilityService.inputRecoveryState().required)
        scenario.onActivity { assertTrue(it.enableProbe("com.miHoYo.Yuanshen", true)) }
        val grant = InputAccessibilityService.openPermit(
            InputTask.DEBUG,
            SystemClock.elapsedRealtimeNanos(),
        )
        assertTrue(grant.reason ?: "无法取得输入许可", grant.permit != null)
        permit = grant.permit!!
    }

    private fun reconnectAndRecover() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // UiAutomation 默认暂停其他无障碍服务，切回共存模式触发真实重绑。
        try {
            instrumentation.getUiAutomation(0)
            awaitConnection(false)
        } finally {
            instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        }
        awaitConnection(true)
        val state = InputAccessibilityService.inputRecoveryState()
        assertTrue(state.required && state.reconnected)
        assertTrue(InputAccessibilityService.recoverInput())
    }

    private fun awaitConnection(expected: Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000L
        while (InputAccessibilityService.isConnected() != expected && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
        }
        assertEquals(expected, InputAccessibilityService.isConnected())
    }

    private fun accepted(receipt: DispatchReceipt): Boolean = receipt == DispatchReceipt.ACCEPTED

    private fun releaseAll(): Boolean =
        InputAccessibilityService.releaseBatchAndWait(permit.batch, 3000L)

    @Test
    fun sustainedMovementAndRepeatedClicksDeliverEveryTouchAndReleaseAll() {
        ActivityScenario.launch(GestureProbeActivity::class.java).use { scenario ->
            SystemClock.sleep(500)
            connectAndConfirmIdle(scenario)
            try {
                assertTrue(accepted(InputAccessibilityService.padHold(permit, 200, 500)))
                SystemClock.sleep(100)
                assertTrue(accepted(InputAccessibilityService.dragBegin(permit, 600, 500)))
                SystemClock.sleep(100)
                repeat(40) { index ->
                    assertTrue(accepted(InputAccessibilityService.tap(permit, 900, 500, 25L)))
                    SystemClock.sleep(100)
                    assertTrue(accepted(InputAccessibilityService.dragStep(permit, 600 + index % 2 * 4, 500, 30L)))
                    SystemClock.sleep(100)
                    if (index % 5 == 4) {
                        assertTrue(accepted(InputAccessibilityService.dragEnd(permit)))
                        SystemClock.sleep(80)
                        assertTrue(accepted(InputAccessibilityService.dragBegin(permit, 600, 500)))
                        SystemClock.sleep(80)
                    }
                }
            } finally {
                assertTrue("测试结束必须实际抬手", releaseAll())
                InputAccessibilityService.revokePermit(permit)
            }
            SystemClock.sleep(200)
            scenario.onActivity {
                assertEquals("不能把手势提交成功当作实际送达", 40, it.tapDowns)
                assertTrue(it.errors.joinToString(), it.errors.isEmpty())
                assertTrue("退出后仍有触点按下", it.activePointers.isEmpty())
            }
        }
    }

    @Test
    fun turnsBudgetRebuildsSameIdRepressAndStopLeaveNoActivePointers() {
        ActivityScenario.launch(GestureProbeActivity::class.java).use { scenario ->
            SystemClock.sleep(500)
            connectAndConfirmIdle(scenario)
            var taps = 0
            try {
                assertTrue(accepted(InputAccessibilityService.padHold(permit, 200, 500)))
                SystemClock.sleep(100)
                assertTrue(accepted(InputAccessibilityService.dragBegin(permit, 600, 500)))
                SystemClock.sleep(100)
                repeat(24) { index ->
                    val turnX = 600 + when (index % 4) {
                        1 -> 4
                        3 -> -4
                        else -> 0
                    }
                    assertTrue(accepted(InputAccessibilityService.dragStep(permit, turnX, 500, 25L)))
                    SystemClock.sleep(80)
                    assertTrue(accepted(InputAccessibilityService.tap(permit, 900, 500, 25L)))
                    taps += 1
                    SystemClock.sleep(80)
                    if (index % 3 == 0) {
                        assertTrue(accepted(InputAccessibilityService.padRelease(permit)))
                        assertTrue(accepted(InputAccessibilityService.padHold(permit, 210 + index % 2 * 4, 500)))
                        SystemClock.sleep(100)
                    }
                }
                assertTrue(releaseAll())
                SystemClock.sleep(100)
                assertTrue(accepted(InputAccessibilityService.padHold(permit, 200, 500)))
                SystemClock.sleep(100)
                assertTrue(accepted(InputAccessibilityService.dragBegin(permit, 600, 500)))
                SystemClock.sleep(100)
                repeat(6) { index ->
                    assertTrue(accepted(InputAccessibilityService.tap(permit, 900, 500, 25L)))
                    taps += 1
                    SystemClock.sleep(80)
                    assertTrue(accepted(InputAccessibilityService.dragStep(permit, 600 + index % 2 * 3, 500, 25L)))
                    SystemClock.sleep(80)
                }
            } finally {
                assertTrue("测试结束必须实际抬手", releaseAll())
                InputAccessibilityService.revokePermit(permit)
            }
            SystemClock.sleep(250)
            scenario.onActivity {
                assertEquals(taps, it.tapDowns)
                assertTrue(it.errors.joinToString(), it.errors.isEmpty())
                assertTrue("退出后仍有触点按下", it.activePointers.isEmpty())
                assertEquals("测试期间不应收到系统取消", 0, it.cancelEvents)
                assertEquals("所有实际触点按下都必须成对抬起", it.pointerDowns, it.pointerUps)
            }
        }
    }

    @Test
    fun mainProcessFallbackLockIsVisibleToConnectedAccessibilityProcessAndRecovers() {
        val scenario = ActivityScenario.launch(GestureProbeActivity::class.java)
        SystemClock.sleep(300)
        connectAndConfirmIdle(scenario)
        assertTrue(releaseAll())
        assertTrue(InputAccessibilityService.revokePermit(permit))
        var fresh: InputPermit? = null
        try {
            assertTrue(InputAccessibilityService.touchSafety.forceRecovery("桥接失败后的安全锁定"))

            val remote = InputAccessibilityService.inputRecoveryState()
            assertTrue("existing accessibility process must read persisted fallback lock", remote.required)
            assertEquals("桥接失败后的安全锁定", remote.reason)
            assertNull(
                "locked accessibility process must reject new business permits",
                InputAccessibilityService.openPermit(InputTask.DEBUG, 700L).permit,
            )

            assertFalse("探针不能解除恢复锁", InputAccessibilityService.recoverInput())
            assertTrue(InputAccessibilityService.inputRecoveryState().required)
            assertTrue(InputAccessibilityService.disableDebugForegroundForTest())
            assertFalse("故障前的连接不能清锁", InputAccessibilityService.recoverInput())
            reconnectAndRecover()
            scenario.onActivity { assertTrue(it.enableProbe("com.miHoYo.Yuanshen", true)) }
            assertFalse(InputAccessibilityService.inputRecoveryState().required)
            val grant = InputAccessibilityService.openPermit(InputTask.DEBUG, 701L)
            assertTrue(grant.reason ?: "recovery must allow a fresh permit", grant.permit != null)
            fresh = grant.permit
        } finally {
            scenario.close()
            if (InputAccessibilityService.inputRecoveryState().reason == "桥接失败后的安全锁定") {
                reconnectAndRecover()
            }
            fresh?.let {
                InputAccessibilityService.releaseBatchAndWait(it.batch, 3000L)
                InputAccessibilityService.revokePermit(it)
            }
        }
    }

    @Test
    fun concurrentFallbackLockIsNotLostAgainstAccessibilityReleaseUpdate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val helperUri = Uri.parse("content://${context.packageName}.input_lock_test")
        context.contentResolver.call(helperUri, "ping", null, null)
        ActivityScenario.launch(GestureProbeActivity::class.java).use { scenario ->
            SystemClock.sleep(300)
            connectAndConfirmIdle(scenario)
            try {
                assertTrue(accepted(InputAccessibilityService.padHold(permit, 200, 500)))
                SystemClock.sleep(150)
                val epoch = InputAccessibilityService.touchSafety.currentEpoch()
                InputAccessibilityService.touchSafety.recordRelease(epoch, false)

                // 持锁会阻塞前台轮询并使测试帧过期，按停止流程先撤销许可，再并发清理原批次。
                assertTrue(InputAccessibilityService.revokePermit(permit))
                val lockFile = File(
                    context.filesDir,
                    "input_touch_safety.state.lock",
                )
                var helperHoldsLock = false
                val fallbackDone = CountDownLatch(1)
                val fallbackError = AtomicReference<Throwable>()
                val fallback = Thread({
                    try {
                        InputAccessibilityService.touchSafety.forceRecovery("并发回退锁")
                    } catch (error: Throwable) {
                        fallbackError.set(error)
                    } finally {
                        fallbackDone.countDown()
                    }
                }, "MainFallbackWriter")
                val releaseTask = FutureTask {
                    InputAccessibilityService.releaseBatchAndWait(permit.batch, 3000L)
                }
                val releaseThread = Thread(releaseTask, "AccessibilityReleaseCaller")
                try {
                    val acquired = context.contentResolver.call(
                        helperUri,
                        "lock",
                        lockFile.absolutePath,
                        null,
                    )?.getBoolean("ok") == true
                    helperHoldsLock = acquired
                    assertTrue("helper process did not acquire shared state lock", acquired)

                    var fallbackBlocked = true
                    var releaseBlocked = true
                    var fallbackOutcome = "pending"
                    var releaseOutcome = "pending"
                    try {
                        fallback.start()
                        releaseThread.start()
                        if (fallbackDone.await(500, TimeUnit.MILLISECONDS)) {
                            fallbackBlocked = false
                            fallback.join(1000)
                            fallbackOutcome = fallbackError.get()?.toString() ?: "completed"
                        }
                        try {
                            releaseOutcome = releaseTask.get(500, TimeUnit.MILLISECONDS).toString()
                            releaseBlocked = false
                        } catch (_: TimeoutException) {
                            releaseBlocked = true
                        }
                    } finally {
                        context.contentResolver.call(helperUri, "unlock", null, null)
                        helperHoldsLock = false
                    }

                    assertTrue(
                        "fallback writer must wait on shared state ($fallbackOutcome)",
                        fallbackBlocked,
                    )
                    assertTrue(
                        "accessibility release update must wait on shared state ($releaseOutcome)",
                        releaseBlocked,
                    )
                } finally {
                    if (helperHoldsLock) {
                        runCatching { context.contentResolver.call(helperUri, "unlock", null, null) }
                    }
                }

                assertTrue(fallbackDone.await(2, TimeUnit.SECONDS))
                fallback.join(2000)
                assertNull(fallbackError.get())
                assertTrue("撤销后仍须确认原批次抬手", releaseTask.get(3, TimeUnit.SECONDS))
                val recovery = InputAccessibilityService.inputRecoveryState()
                assertTrue("concurrent release update overwrote fallback lock", recovery.required)
                assertEquals("并发回退锁", recovery.reason)
                assertNull(InputAccessibilityService.openPermit(InputTask.DEBUG, 800L).permit)
            } finally {
                InputAccessibilityService.disableDebugForegroundForTest()
                if (InputAccessibilityService.inputRecoveryState().reason == "并发回退锁") {
                    reconnectAndRecover()
                }
                InputAccessibilityService.revokePermit(permit)
            }
        }
    }
}
