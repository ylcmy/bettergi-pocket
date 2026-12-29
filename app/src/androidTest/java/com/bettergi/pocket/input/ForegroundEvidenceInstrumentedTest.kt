package com.bettergi.pocket.input

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ForegroundEvidenceInstrumentedTest {
    @Test
    fun bridgeReportsForegroundCaptureBindingAndRevokesOnLoss() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        InputAccessibilityService.attach(context)
        val connectionDeadline = SystemClock.uptimeMillis() + 5000L
        while (!InputAccessibilityService.isConnected() && SystemClock.uptimeMillis() < connectionDeadline) {
            SystemClock.sleep(50)
        }
        assertTrue("请先连接无障碍服务", InputAccessibilityService.isConnected())
        if (InputAccessibilityService.inputRecoveryState().required) {
            assertTrue(InputAccessibilityService.recoverInput())
        }
        assertTrue(InputAccessibilityService.disableDebugForegroundForTest())

        val withoutGame = InputAccessibilityService.foregroundState()
        assertNotEquals(
            "emulator is not running Genshin, so real evidence must not authorize input",
            ForegroundStatus.FOREGROUND,
            withoutGame.status,
        )
        val denied = InputAccessibilityService.openPermit(InputTask.REALTIME, 9101L)
        assertNull(denied.permit)
        assertTrue(denied.reason?.isNotBlank() == true)

        var permit: InputPermit? = null
        try {
            assertTrue(
                InputAccessibilityService.enableDebugForegroundForTest(
                    "com.miHoYo.Yuanshen",
                    withCaptureFrames = true,
                ),
            )
            val state = InputAccessibilityService.foregroundState()
            assertEquals(ForegroundStatus.FOREGROUND, state.status)
            assertEquals("com.miHoYo.Yuanshen", state.packageName)
            assertNotNull(state.connectionId)
            val readiness = InputAccessibilityService.inputReadiness("com.miHoYo.Yuanshen")
            assertTrue(readiness.reason ?: "input should be ready", readiness.ready)

            permit = InputAccessibilityService.openPermit(
                InputTask.PATHING,
                9102L,
                "com.miHoYo.Yuanshen",
            ).permit
            assertNotNull(permit)
            assertEquals("com.miHoYo.Yuanshen", permit!!.packageName)
            val mismatched = InputAccessibilityService.openPermit(
                InputTask.PATHING,
                9103L,
                "com.miHoYo.GenshinImpact",
            )
            assertNull(mismatched.permit)
            assertTrue(mismatched.reason?.contains("绑定") == true)

            assertTrue(InputAccessibilityService.disableDebugForegroundForTest())
            val lost = InputAccessibilityService.foregroundState()
            assertNotEquals(ForegroundStatus.FOREGROUND, lost.status)
            assertEquals(
                DispatchReceipt.NOT_ACCEPTED,
                InputAccessibilityService.tap(permit!!, 100, 100, 20L),
            )
        } finally {
            permit?.let {
                InputAccessibilityService.releaseBatchAndWait(it.batch, 1000L)
                InputAccessibilityService.revokePermit(it)
            }
            InputAccessibilityService.disableDebugForegroundForTest()
            if (InputAccessibilityService.inputRecoveryState().required) {
                InputAccessibilityService.recoverInput()
            }
        }
    }
}
