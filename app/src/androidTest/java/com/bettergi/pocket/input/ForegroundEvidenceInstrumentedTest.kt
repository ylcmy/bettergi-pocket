package com.bettergi.pocket.input

import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bettergi.pocket.capture.CaptureLivenessEvent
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
    fun bridgeReviewCannotOutliveItsDeadlineOrAnInterveningClientSwitch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        InputAccessibilityService.attach(context)
        val game = "com.miHoYo.Yuanshen"
        val uri = Uri.parse("content://${context.packageName}.a11y")
        val channel = MainInputChannel(AccessibilityInputBridge)
        try {
            assertTrue(InputAccessibilityService.enableDebugForegroundForTest(game, true))
            val first = channel.open(InputTask.PATHING, game)!!
            val id = context.contentResolver.call(uri, "status", null, null)!!.getLong("capture_session_id")
            assertTrue(id > 0)
            fun visibility(visible: Boolean) {
                assertTrue(InputAccessibilityService.sendCaptureLivenessEvent(CaptureLivenessEvent.Visibility(id, visible)))
            }
            visibility(false)
            assertTrue(first.cancelAndWait(500))
            visibility(true)
            val readyBy = SystemClock.elapsedRealtime() + 1000
            while (!InputAccessibilityService.inputReadiness(game).ready && SystemClock.elapsedRealtime() < readyBy) {
                SystemClock.sleep(10)
            }
            assertTrue(InputAccessibilityService.inputReadiness(game).ready)
            val expired = PermitReview(first.permit, SystemClock.elapsedRealtime())
            assertNull(AccessibilityInputBridge.reopenPermit(expired, first.permit.batchId + 100).permit)

            val session = channel.open(InputTask.PATHING, game)!!
            val deadline = SystemClock.elapsedRealtime() + 1000
            visibility(false)
            assertTrue(session.cancelAndWait(500))
            visibility(true)
            assertTrue(InputAccessibilityService.enableDebugForegroundForTest("com.miHoYo.GenshinImpact", true))
            assertTrue(InputAccessibilityService.enableDebugForegroundForTest(game, true))
            assertTrue(InputAccessibilityService.inputReadiness(game).ready)
            assertTrue(SystemClock.elapsedRealtime() < deadline)
            assertNull(channel.reopen(PermitReview(session.permit, deadline)))
        } finally {
            InputAccessibilityService.disableDebugForegroundForTest()
            channel.close()
        }
    }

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
