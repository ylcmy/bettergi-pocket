package com.bettergi.pocket.pathing

import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.ForegroundReason
import com.bettergi.pocket.input.ForegroundState
import com.bettergi.pocket.input.ForegroundStatus
import com.bettergi.pocket.input.InputBatch
import com.bettergi.pocket.input.InputBridge
import com.bettergi.pocket.input.InputGesture
import com.bettergi.pocket.input.InputPermit
import com.bettergi.pocket.input.InputRecoveryState
import com.bettergi.pocket.input.InputTask
import com.bettergi.pocket.input.MainInputChannel
import com.bettergi.pocket.input.PermitGrant
import com.bettergi.pocket.pathing.input.TouchClient
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.IntSize
import com.bettergi.pocket.pathing.minimap.MiniMapLayout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PathingControllerForegroundTest {
    @Test
    fun `preflight offers recovery only after a new accessibility connection`() {
        val locked = InputRecoveryState(true, "等待抬手超时")
        val before = controller(recovery = locked).preflight()
        assertEquals(PathingPreflight.Action.Accessibility, before.action)
        assertTrue(before.reason!!.contains("重新连接"))
        val after = controller(recovery = locked.copy(reconnected = true)).preflight()
        assertEquals(PathingPreflight.Action.InputRecovery, after.action)
        assertTrue(after.reason!!.contains("确认触控正常"))
    }

    @Test
    fun `preflight refuses unknown foreground with reason and optional usage guidance`() {
        val controller = controller(
            foreground = ForegroundState(
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.PACKAGE_EVIDENCE_MISSING,
                reason = "缺少应用包名证据",
                observedAtElapsedMs = 123L,
                connectionId = "conn",
            ),
            usageAccess = false,
        )
        val check = controller.preflight()
        assertFalse(check.ready)
        assertTrue(check.reason!!.contains("缺少应用包名证据"))
        assertEquals(PathingPreflight.Action.UsageAccess, check.action)
    }

    @Test
    fun `preflight refuses background with explicit app reason and no settings action`() {
        val controller = controller(
            foreground = ForegroundState(
                status = ForegroundStatus.BACKGROUND,
                reasonCode = ForegroundReason.OTHER_APP,
                reason = "其他应用在前台：com.example",
                observedAtElapsedMs = 123L,
                connectionId = "conn",
            ),
        )
        val check = controller.preflight()
        assertFalse(check.ready)
        assertTrue(check.reason!!.contains("其他应用在前台"))
        assertEquals(null, check.action)
    }

    @Test
    fun `preflight surfaces missing new capture frame from accessibility readiness`() {
        val controller = controller(
            foreground = foreground(),
            readiness = "等待新采集画面",
        )
        val check = controller.preflight()
        assertFalse(check.ready)
        assertEquals("等待新采集画面", check.reason)
        assertEquals(PathingPreflight.Action.ScreenShare, check.action)
    }

    @Test
    fun `route start passes bound exact client package into input channel`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 77L })
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val controller = controller(
            foreground = foreground(),
            inputChannel = channel,
            onRouteChanged = { running ->
                if (running) started.countDown() else finished.countDown()
            },
        )
        try {
            controller.startRoute()
            assertTrue("route did not start", started.await(2, TimeUnit.SECONDS))
            assertTrue("route did not finish", finished.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("com.miHoYo.Yuanshen"), bridge.openedPackages)
        } finally {
            channel.close()
        }
    }

    @Test
    fun `route stops when foreground becomes unknown and does not auto reopen`() {
        checkForegroundStop(notified = false)
    }

    @Test
    fun `unknown event during route loading stops immediately without waiting for polling`() {
        checkForegroundStop(notified = true)
    }

    private fun checkForegroundStop(notified: Boolean) {
        val current = AtomicReference(foreground())
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 78L })
        val readingRoutes = CountDownLatch(1)
        val continueRoutes = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val statuses = CopyOnWriteArrayList<String>()
        val controller = controller(
            foregroundProvider = { current.get() },
            inputChannel = channel,
            loadRoutes = {
                readingRoutes.countDown()
                continueRoutes.await(2, TimeUnit.SECONDS)
                emptyList()
            },
            onStatus = statuses::add,
            onRouteChanged = { running -> if (!running) finished.countDown() },
        )
        try {
            controller.startRoute()
            assertTrue("route did not reach route loading", readingRoutes.await(2, TimeUnit.SECONDS))
            current.set(
                ForegroundState(
                    status = ForegroundStatus.UNKNOWN,
                    reasonCode = ForegroundReason.SYSTEM_OBSTRUCTION,
                    reason = "通知栏或系统界面遮挡",
                    observedAtElapsedMs = 200L,
                    connectionId = "conn",
                ),
            )
            if (notified) {
                controller.onForegroundUnknown(200L, "通知栏或系统界面遮挡")
            } else {
                Thread.sleep(550)
                continueRoutes.countDown()
            }
            assertTrue("route must stop after foreground unknown", finished.await(3, TimeUnit.SECONDS))
            assertTrue(
                "route must not auto-review or reopen a batch: ${bridge.openedPackages}",
                bridge.openedPackages.size == 1,
            )
            val reportDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (statuses.none { it.contains("通知栏或系统界面遮挡") } && System.nanoTime() < reportDeadline) {
                Thread.sleep(5)
            }
            assertTrue(statuses.toString(), statuses.any { it.contains("通知栏或系统界面遮挡") })
            assertFalse(controller.isRouteRunning())
        } finally {
            continueRoutes.countDown()
            channel.close()
        }
    }

    private fun controller(
        foreground: ForegroundState = foreground(),
        foregroundProvider: () -> ForegroundState = { foreground },
        usageAccess: Boolean = true,
        readiness: String? = null,
        recovery: InputRecoveryState = InputRecoveryState(false, null),
        inputChannel: MainInputChannel = MainInputChannel(
            bridge = RecordingBridge(),
            batchIds = { 1L },
        ),
        loadRoutes: () -> List<com.bettergi.pocket.pathing.settings.PathingRouteSource> = { emptyList() },
        onStatus: (String) -> Unit = {},
        onRouteChanged: (Boolean) -> Unit = {},
    ): PathingController {
        val layout = PathingLayout(
            referenceSize = IntSize(1080, 2400),
            miniMap = MiniMapLayout(IntSize(1080, 2400), IntRect(0, 0, 200, 200)),
            joystick = JoystickLayout(200, 1800, 100),
            viewArea = ViewAreaLayout(IntRect(300, 300, 700, 1000)),
            buttons = GameButton.entries.associateWith { ControlPoint(900, 2000) },
            pickup = ControlPoint(950, 2100),
            cameraGain = 1.0,
        )
        return PathingController(
            frames = object : com.bettergi.pocket.pathing.executor.PathingFrameSource {
                override fun isCapturing(): Boolean = true
                override fun acquireNewer(
                    afterSequence: Long,
                    timeoutMs: Long,
                ): com.bettergi.pocket.capture.CapturedBgrFrame? = null
            },
            loadLayout = { layout },
            genshinInForeground = {
                when (foregroundProvider().status) {
                    ForegroundStatus.FOREGROUND -> true
                    ForegroundStatus.BACKGROUND -> false
                    ForegroundStatus.UNKNOWN -> null
                }
            },
            log = {},
            onReadoutChanged = {},
            onStatus = onStatus,
            captureSize = { 1080 to 2400 },
            loadRoutes = loadRoutes,
            inputChannel = inputChannel,
            touch = NoOpTouch,
            onRouteChanged = onRouteChanged,
            foregroundState = foregroundProvider,
            usageAccessGranted = { usageAccess },
            inputReadiness = { readiness },
            accessibilityConnected = { true },
            inputRecoveryState = { recovery },
            sdkInt = { 30 },
        )
    }

    private fun foreground() = ForegroundState(
        status = ForegroundStatus.FOREGROUND,
        reasonCode = ForegroundReason.TRUSTED_GAME,
        reason = "原神在前台",
        observedAtElapsedMs = 123L,
        connectionId = "conn",
        packageName = "com.miHoYo.Yuanshen",
    )

    private class RecordingBridge : InputBridge {
        val openedPackages = CopyOnWriteArrayList<String?>()

        override fun openPermit(task: InputTask, batchId: Long): PermitGrant {
            openedPackages += null
            return PermitGrant(InputPermit("conn", batchId, task))
        }

        override fun openPermit(
            task: InputTask,
            batchId: Long,
            boundPackage: String?,
        ): PermitGrant {
            openedPackages += boundPackage
            return PermitGrant(
                InputPermit("conn", batchId, task, boundPackage.orEmpty()),
            )
        }

        override fun revokePermit(permit: InputPermit): Boolean = true
        override fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean = true
        override fun reportUnknown(permit: InputPermit, reason: String): Boolean = true
        override fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt =
            DispatchReceipt.ACCEPTED
    }

    private object NoOpTouch : TouchClient {
        override fun padHold(x: Int, y: Int): Boolean = true
        override fun padRelease(): Boolean = true
        override fun buttonDown(id: String, x: Int, y: Int): Boolean = true
        override fun buttonUp(id: String): Boolean = true
        override fun tap(x: Int, y: Int, durationMs: Long): Boolean = true
        override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = true
        override fun dragBegin(x: Int, y: Int): Boolean = true
        override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean = true
        override fun dragEnd(): Boolean = true
        override fun releaseAll(): Boolean = true
        override fun releaseAllAndWait(timeoutMs: Long): Boolean = true
    }
}
