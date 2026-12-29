package com.bettergi.pocket.capture

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureFrameWorkerInstrumentedTest {
    @Test
    fun stopKeepsCaptureWorkerForServiceLifetimeAndCloseQuitsIt() {
        val worker = CaptureFrameWorker("BetterGI-TestCaptureFrames")
        val handler = worker.handler()
        assertTrue(worker.isAlive())

        val controller = ScreenCaptureController(
            context = InstrumentationRegistry.getInstrumentation().targetContext,
            frameWorker = worker,
        )
        controller.stop()
        assertTrue("stopping capture must keep the worker reusable", worker.isAlive())
        assertSame(handler, worker.handler())

        controller.close()
        assertFalse("closing the controller must quit and join its worker", worker.isAlive())
        controller.close()
        assertFalse(worker.isAlive())
    }
}
