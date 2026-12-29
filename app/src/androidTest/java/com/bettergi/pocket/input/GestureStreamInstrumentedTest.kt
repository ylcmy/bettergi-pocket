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
        assertTrue(InputAccessibilityService.releaseAllTouchesAndWait(3000L))
    }

    @Test
    fun sustainedMovementAndRepeatedClicksDeliverEveryTouchAndReleaseAll() {
        connectAndConfirmIdle()
        ActivityScenario.launch(GestureProbeActivity::class.java).use { scenario ->
            SystemClock.sleep(500)
            try {
                assertTrue(InputAccessibilityService.padHold(200, 500))
                SystemClock.sleep(100)
                assertTrue(InputAccessibilityService.dragBegin(600, 500))
                SystemClock.sleep(100)
                repeat(40) { index ->
                    assertTrue(InputAccessibilityService.tap(900, 500, 25L))
                    SystemClock.sleep(100)
                    assertTrue(InputAccessibilityService.dragStep(600 + index % 2 * 4, 500, 30L))
                    SystemClock.sleep(100)
                    if (index % 5 == 4) {
                        assertTrue(InputAccessibilityService.dragEnd())
                        SystemClock.sleep(80)
                        assertTrue(InputAccessibilityService.dragBegin(600, 500))
                        SystemClock.sleep(80)
                    }
                }
            } finally {
                assertTrue("测试结束必须实际抬手", InputAccessibilityService.releaseAllTouchesAndWait(3000L))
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
                assertTrue(InputAccessibilityService.padHold(200, 500))
                SystemClock.sleep(100)
                assertTrue(InputAccessibilityService.dragBegin(600, 500))
                SystemClock.sleep(100)
                repeat(24) { index ->
                    val turnX = 600 + when (index % 4) {
                        1 -> 4
                        3 -> -4
                        else -> 0
                    }
                    assertTrue(InputAccessibilityService.dragStep(turnX, 500, 25L))
                    SystemClock.sleep(80)
                    assertTrue(InputAccessibilityService.tap(900, 500, 25L))
                    taps += 1
                    SystemClock.sleep(80)
                    if (index % 3 == 0) {
                        assertTrue(InputAccessibilityService.padRelease())
                        assertTrue(InputAccessibilityService.padHold(210 + index % 2 * 4, 500))
                        SystemClock.sleep(100)
                    }
                }
                assertTrue(InputAccessibilityService.releaseAllTouchesAndWait(3000L))
                SystemClock.sleep(100)
                assertTrue(InputAccessibilityService.padHold(200, 500))
                SystemClock.sleep(100)
                assertTrue(InputAccessibilityService.dragBegin(600, 500))
                SystemClock.sleep(100)
                repeat(6) { index ->
                    assertTrue(InputAccessibilityService.tap(900, 500, 25L))
                    taps += 1
                    SystemClock.sleep(80)
                    assertTrue(InputAccessibilityService.dragStep(600 + index % 2 * 3, 500, 25L))
                    SystemClock.sleep(80)
                }
            } finally {
                assertTrue("测试结束必须实际抬手", InputAccessibilityService.releaseAllTouchesAndWait(3000L))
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
}
