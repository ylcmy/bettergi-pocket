package com.bettergi.pocket.input

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bettergi.pocket.debug.GestureProbeActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** 需要已连接无障碍；真实经过系统输入派发，40 次点击必须全部送达测试界面。 */
@RunWith(AndroidJUnit4::class)
class GestureStreamInstrumentedTest {
    private lateinit var permit: InputPermit

    private fun connectAndConfirmIdle() {
        InputAccessibilityService.attach(InstrumentationRegistry.getInstrumentation().targetContext)
        val connectedDeadline = SystemClock.uptimeMillis() + 5000L
        while (!InputAccessibilityService.isConnected() && SystemClock.uptimeMillis() < connectedDeadline) {
            SystemClock.sleep(50)
        }
        assertTrue("请先连接无障碍服务", InputAccessibilityService.isConnected())
        if (InputAccessibilityService.inputRecoveryState().required) {
            assertTrue("人工确认触控正常后才能恢复输入", InputAccessibilityService.recoverInput())
        }
        assertTrue("已连接时应能显式调用恢复入口", InputAccessibilityService.recoverInput())
        assertFalse(InputAccessibilityService.inputRecoveryState().required)
        val grant = InputAccessibilityService.openPermit(
            InputTask.PATHING,
            SystemClock.elapsedRealtimeNanos(),
        )
        assertTrue(grant.reason ?: "无法取得输入许可", grant.permit != null)
        permit = grant.permit!!
    }

    private fun accepted(receipt: DispatchReceipt): Boolean = receipt == DispatchReceipt.ACCEPTED

    private fun releaseAll(): Boolean =
        InputAccessibilityService.releaseBatchAndWait(permit.batch, 3000L)

    @Test
    fun sustainedMovementAndRepeatedClicksDeliverEveryTouchAndReleaseAll() {
        connectAndConfirmIdle()
        ActivityScenario.launch(GestureProbeActivity::class.java).use { scenario ->
            SystemClock.sleep(500)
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
        connectAndConfirmIdle()
        ActivityScenario.launch(GestureProbeActivity::class.java).use { scenario ->
            SystemClock.sleep(500)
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
        connectAndConfirmIdle()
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
                InputAccessibilityService.openPermit(InputTask.REALTIME, 700L).permit,
            )

            assertTrue(InputAccessibilityService.recoverInput())
            assertFalse(InputAccessibilityService.inputRecoveryState().required)
            val grant = InputAccessibilityService.openPermit(InputTask.REALTIME, 701L)
            assertTrue(grant.reason ?: "recovery must allow a fresh permit", grant.permit != null)
            fresh = grant.permit
        } finally {
            if (InputAccessibilityService.inputRecoveryState().required) {
                InputAccessibilityService.recoverInput()
            }
            fresh?.let {
                InputAccessibilityService.releaseBatchAndWait(it.batch, 3000L)
                InputAccessibilityService.revokePermit(it)
            }
        }
    }
}
