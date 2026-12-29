package com.bettergi.pocket.input

import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureLivenessEvent
import com.bettergi.pocket.capture.CaptureSessionInfo
import com.bettergi.pocket.capture.CaptureStopReason
import com.bettergi.pocket.debug.GestureProbeActivity
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureLivenessInstrumentedTest {
    @After
    fun clearTestEvidence() {
        InputAccessibilityService.disableDebugForegroundForTest()
    }

    private fun connectAccessibility() {
        InputAccessibilityService.attach(InstrumentationRegistry.getInstrumentation().targetContext)
        val deadline = SystemClock.uptimeMillis() + 5000L
        while (!InputAccessibilityService.isConnected() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
        }
        assertTrue("请先连接无障碍服务", InputAccessibilityService.isConnected())
        if (InputAccessibilityService.inputRecoveryState().required) {
            assertTrue("人工确认触控正常后才能恢复", InputAccessibilityService.recoverInput())
        }
        assertTrue(
            "capture liveness probe needs synthetic foreground window",
            InputAccessibilityService.enableDebugForegroundForTest(withCaptureFrames = false),
        )
    }

    private fun startSession(): CaptureSessionInfo {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val windowManager = context.getSystemService(WindowManager::class.java)
        val (width, height) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
        val info = CaptureSessionInfo(
            sessionId = nextSessionId.incrementAndGet(),
            width = width,
            height = height,
            startedElapsedMs = SystemClock.elapsedRealtime(),
        )
        assertTrue(InputAccessibilityService.sendCaptureLivenessEvent(
            CaptureLivenessEvent.SessionStarted(info),
        ))
        return info
    }

    private fun sendFrame(session: CaptureSessionInfo, sequence: Long): Long {
        val arrival = SystemClock.elapsedRealtime()
        assertTrue(InputAccessibilityService.sendCaptureLivenessEvent(
            CaptureLivenessEvent.Frame(
                CaptureFrameMetadata(
                    sessionId = session.sessionId,
                    sequence = sequence,
                    arrivalElapsedMs = arrival,
                    width = session.width,
                    height = session.height,
                ),
            ),
        ))
        return arrival
    }

    private fun stopSession(session: CaptureSessionInfo) {
        InputAccessibilityService.sendCaptureLivenessEvent(
            CaptureLivenessEvent.SessionStopped(
                sessionId = session.sessionId,
                reason = CaptureStopReason.STOPPED,
                stoppedElapsedMs = SystemClock.elapsedRealtime(),
            ),
        )
    }

    @Test
    fun stalledFramesReleaseHoldAndNextTrueFrameAllowsAFreshPermit() {
        connectAccessibility()
        val session = startSession()
        var permit: InputPermit? = null
        var recoveredPermit: InputPermit? = null
        try {
            ActivityScenario.launch(GestureProbeActivity::class.java).use { scenario ->
                SystemClock.sleep(300)
                sendFrame(session, 1L)
                permit = InputAccessibilityService.openPermit(
                    InputTask.PATHING,
                    nextBatch.incrementAndGet(),
                ).permit
                assertNotNull(permit)
                assertEquals(
                    DispatchReceipt.ACCEPTED,
                    InputAccessibilityService.padHold(permit!!, 200, 500),
                )
                waitForPointer(scenario, present = true)

                waitForPointer(scenario, present = false, timeoutMs = 1_800L)
                assertEquals(
                    DispatchReceipt.NOT_ACCEPTED,
                    InputAccessibilityService.padHold(permit!!, 210, 500),
                )
                scenario.onActivity {
                    assertTrue(it.errors.joinToString(), it.errors.isEmpty())
                    assertTrue(it.activePointers.isEmpty())
                }

                sendFrame(session, 2L)
                val permitDeadline = SystemClock.uptimeMillis() + 1_000L
                while (recoveredPermit == null && SystemClock.uptimeMillis() < permitDeadline) {
                    recoveredPermit = InputAccessibilityService.openPermit(
                        InputTask.PATHING,
                        nextBatch.incrementAndGet(),
                    ).permit
                    if (recoveredPermit == null) SystemClock.sleep(20)
                }
                assertNotNull("a fresh frame must allow a new batch", recoveredPermit)
                assertEquals(
                    DispatchReceipt.ACCEPTED,
                    InputAccessibilityService.padHold(recoveredPermit!!, 220, 500),
                )
                waitForPointer(scenario, present = true)
                assertTrue(InputAccessibilityService.releaseBatchAndWait(recoveredPermit!!.batch, 3000L))
                waitForPointer(scenario, present = false)
            }
        } finally {
            permit?.let {
                InputAccessibilityService.releaseBatchAndWait(it.batch, 3000L)
                InputAccessibilityService.revokePermit(it)
            }
            recoveredPermit?.let {
                InputAccessibilityService.releaseBatchAndWait(it.batch, 3000L)
                InputAccessibilityService.revokePermit(it)
            }
            stopSession(session)
        }
    }

    @Test
    fun continuousFramesKeepHoldAliveWithoutRouteReadsAndStopReleasesImmediately() {
        connectAccessibility()
        val session = startSession()
        var permit: InputPermit? = null
        try {
            ActivityScenario.launch(GestureProbeActivity::class.java).use { scenario ->
                SystemClock.sleep(300)
                sendFrame(session, 1L)
                permit = InputAccessibilityService.openPermit(
                    InputTask.PATHING,
                    nextBatch.incrementAndGet(),
                ).permit!!
                assertEquals(
                    DispatchReceipt.ACCEPTED,
                    InputAccessibilityService.padHold(permit!!, 200, 500),
                )
                waitForPointer(scenario, present = true)

                repeat(8) { index ->
                    SystemClock.sleep(100)
                    sendFrame(session, index + 2L)
                }
                scenario.onActivity {
                    assertTrue("continuous frames must not release the hold", it.activePointers.isNotEmpty())
                    assertTrue(it.errors.joinToString(), it.errors.isEmpty())
                }

                val stoppedAt = SystemClock.elapsedRealtime()
                stopSession(session)
                waitForPointer(scenario, present = false, timeoutMs = 450L)
                assertTrue(
                    "explicit capture stop must not wait for the 500ms watchdog",
                    SystemClock.elapsedRealtime() - stoppedAt < 450L,
                )
                assertEquals(
                    DispatchReceipt.NOT_ACCEPTED,
                    InputAccessibilityService.padHold(permit!!, 210, 500),
                )
            }
        } finally {
            permit?.let {
                InputAccessibilityService.releaseBatchAndWait(it.batch, 3000L)
                InputAccessibilityService.revokePermit(it)
            }
            stopSession(session)
        }
    }

    private fun waitForPointer(
        scenario: ActivityScenario<GestureProbeActivity>,
        present: Boolean,
        timeoutMs: Long = 2_000L,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var matched = false
        while (!matched && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity {
                matched = if (present) it.activePointers.isNotEmpty() else it.activePointers.isEmpty()
            }
            if (!matched) SystemClock.sleep(20)
        }
        assertTrue(
            if (present) "hold did not reach the probe" else "hold was not released in time",
            matched,
        )
    }

    private companion object {
        val nextSessionId = AtomicLong(SystemClock.elapsedRealtimeNanos())
        val nextBatch = AtomicLong(SystemClock.elapsedRealtime())
    }
}
