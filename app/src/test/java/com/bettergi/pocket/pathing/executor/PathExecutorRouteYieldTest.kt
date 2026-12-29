package com.bettergi.pocket.pathing.executor

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.pathing.ControlPoint
import com.bettergi.pocket.pathing.GameButton
import com.bettergi.pocket.pathing.JoystickLayout
import com.bettergi.pocket.pathing.PathingLayout
import com.bettergi.pocket.pathing.PathingTestData
import com.bettergi.pocket.pathing.common.Point2f
import com.bettergi.pocket.pathing.input.GameInput
import com.bettergi.pocket.pathing.input.TouchClient
import com.bettergi.pocket.pathing.input.TouchReleaseException
import com.bettergi.pocket.pathing.map.FileMapAssetSource
import com.bettergi.pocket.pathing.map.TeyvatTemplateMatchMap
import com.bettergi.pocket.pathing.minimap.MiniMapLayout
import com.bettergi.pocket.pathing.minimap.MiniMapLocator
import com.bettergi.pocket.pathing.model.Misidentification
import com.bettergi.pocket.pathing.model.MoveMode
import com.bettergi.pocket.pathing.model.PathingRoute
import com.bettergi.pocket.pathing.model.Waypoint
import com.bettergi.pocket.pathing.model.WaypointForTrack
import com.bettergi.pocket.pathing.model.WaypointKind
import com.bettergi.pocket.pathing.settings.PathingSettings
import com.bettergi.pocket.pathing.tp.UnimplementedTeleport
import com.bettergi.pocket.pathing.vision.MotionStatus
import com.bettergi.pocket.pathing.vision.PathingVision
import com.bettergi.pocket.pathing.vision.UnavailablePathingVision
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.IntSize
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat

class PathExecutorRouteYieldTest {
    @Test
    fun `dialogue releases route input before options and relocates from a new frame`() {
        val harness = Harness(
            listOf(
                FrameState(dialogue = true, option = 7 to 8, mainUi = false),
                FrameState(dialogue = true, option = 7 to 8, mainUi = false),
            ) + List(11) { FrameState(mainUi = true) } + listOf(
                FrameState(mainUi = true),
                FrameState(mainUi = true, atTarget = true),
            ) + List(10) { FrameState(mainUi = true, atTarget = true) },
        )

        val result = harness.executor.execute(harness.route)

        assertTrue(result.errorMessage, result.isSuccess)
        val events = harness.events
        val revoke = events.indexOf("revoke")
        val reopen = events.indexOf("reopen")
        val option = events.indexOf("tap:7:8")
        val relocated = events.indexOf("locate:14")
        assertTrue("route input must be revoked before dialogue", revoke >= 0)
        assertTrue("route input must be reopened after releasing", reopen > revoke)
        assertTrue("dialogue option must be tapped under the fresh permit", option > reopen)
        assertTrue("post-dialogue frame must be used for relocation", relocated > option)
        assertFalse(
            "no movement or pickup may happen while dialogue is being handled",
            events.subList(reopen, relocated).any {
                it.startsWith("pad") || it.startsWith("tap:90:")
            },
        )
        assertTrue(events.drop(relocated).contains("padHold"))
        assertEquals(1, events.count { it == "tap:7:8" })
    }

    @Test
    fun `big map protection wins over close dialogue and route pickup`() {
        val harness = Harness(
            listOf(
                FrameState(
                    bigMap = true,
                    close = 7 to 8,
                    dialogue = true,
                    option = 5 to 6,
                    mainUi = false,
                ),
            ),
        )

        val result = harness.executor.execute(harness.route)

        assertFalse(result.isSuccess)
        assertTrue(result.abortBatch)
        assertTrue(harness.events.contains("revoke"))
        assertTrue(harness.events.contains("releaseAllAndWait"))
        assertFalse(harness.events.any { it.startsWith("tap:") || it.startsWith("pad") || it == "reopen" })
    }

    @Test
    fun `route pickup runs with unavailable recognizers and no realtime pick switch`() {
        val harness = Harness(
            listOf(FrameState(mainUi = true), FrameState(mainUi = true, atTarget = true)) +
                List(10) { FrameState(mainUi = true, atTarget = true) },
            overrideVision = UnavailablePathingVision,
        )

        val result = harness.executor.execute(harness.route)

        assertTrue(result.errorMessage, result.isSuccess)
        assertTrue(harness.events.count { it == "tap:90:90" } >= 2)
    }

    @Test
    fun `close target wins over dialogue and relocates from the next frame`() {
        val harness = Harness(
            listOf(
                FrameState(close = 7 to 8, dialogue = true, option = 5 to 6, mainUi = true),
                FrameState(mainUi = true, atTarget = true),
            ) + List(10) { FrameState(mainUi = true, atTarget = true) },
        )

        val result = harness.executor.execute(harness.route)

        assertTrue(result.errorMessage, result.isSuccess)
        val events = harness.events
        val revoke = events.indexOf("revoke")
        val reopen = events.indexOf("reopen")
        val close = events.indexOf("tap:7:8")
        val relocated = events.indexOf("locate:2")
        assertTrue(revoke >= 0 && reopen > revoke)
        assertTrue(close > reopen && relocated > close)
        assertFalse(events.contains("tap:5:6"))
        assertFalse(
            events.subList(reopen, relocated).any { it.startsWith("pad") || it == "tap:90:90" },
        )
    }

    @Test
    fun `persistent close screen with no progress aborts after one attempt`() {
        val harness = Harness(List(10) { FrameState(close = 7 to 8, mainUi = true) })

        val result = harness.executor.execute(harness.route)

        assertFalse(result.isSuccess)
        assertTrue(result.abortBatch)
        assertEquals(1, harness.events.count { it == "tap:7:8" })
        assertFalse(harness.events.any { it.startsWith("pad") || it == "tap:90:90" })
    }

    @Test
    fun `changing close targets remain bounded`() {
        val harness = Harness(
            listOf(7 to 8, 9 to 10, 11 to 12, 13 to 14).map { FrameState(close = it, mainUi = true) },
        )

        val result = harness.executor.execute(harness.route)

        assertFalse(result.isSuccess)
        assertTrue(result.abortBatch)
        assertEquals(1, harness.events.count { it == "tap:7:8" })
        assertEquals(1, harness.events.count { it == "tap:9:10" })
        assertFalse(harness.events.contains("tap:11:12"))
    }

    @Test
    fun `unconfirmed release stops before dialogue input`() {
        val harness = Harness(
            listOf(
                FrameState(dialogue = true, option = 5 to 6, mainUi = false),
                FrameState(mainUi = true),
            ),
        )
        harness.touch.revokeResult = false

        assertThrows(TouchReleaseException::class.java) {
            harness.executor.execute(harness.route)
        }

        assertTrue(harness.events.contains("revoke"))
        assertFalse(harness.events.contains("reopen"))
        assertFalse(harness.events.any { it.startsWith("tap:") || it.startsWith("pad") })
    }

    @Test
    fun `unknown page after dialogue aborts without movement or pickup`() {
        val harness = Harness(
            listOf(FrameState(dialogue = true, mainUi = false)) +
                List(11) { FrameState(mainUi = true) } +
                FrameState(mainUi = false),
        )

        val result = harness.executor.execute(harness.route)

        assertFalse(result.isSuccess)
        assertTrue(result.abortBatch)
        val events = harness.events
        assertTrue(events.count { it == "revoke" } >= 2)
        assertTrue(events.indexOf("reopen") > events.indexOf("revoke"))
        assertFalse(events.any { it.startsWith("pad") || it == "tap:90:90" })
    }

    @Test
    fun `frame failure after dialogue aborts without movement or route retry`() {
        val harness = Harness(
            listOf(FrameState(dialogue = true, mainUi = false)) +
                List(11) { FrameState(mainUi = true) },
        )

        val result = harness.executor.execute(harness.route)

        assertFalse(result.isSuccess)
        assertTrue(result.abortBatch)
        val events = harness.events
        assertTrue(events.count { it == "revoke" } >= 2)
        assertFalse(events.any { it.startsWith("pad") || it == "tap:90:90" })
        assertFalse(events.any { it.startsWith("locate:") })
    }

    private data class FrameState(
        val bigMap: Boolean = false,
        val close: Pair<Int, Int>? = null,
        val dialogue: Boolean = false,
        val option: Pair<Int, Int>? = null,
        val mainUi: Boolean = true,
        val atTarget: Boolean = false,
    )

    private class ScriptedFrames(private val states: List<FrameState>) : PathingFrameSource {
        private var consumed = 0
        private val byWidth = HashMap<Int, FrameState>()

        override fun isCapturing(): Boolean = true

        override fun acquireNewer(afterSequence: Long, timeoutMs: Long): CapturedBgrFrame? {
            if (consumed >= states.size) return null
            val width = consumed + 1
            consumed++
            byWidth[width] = states[width - 1]
            return CapturedBgrFrame(width, 1, Mat(1, width, CvType.CV_8UC3), width.toLong())
        }

        fun state(frame: Mat): FrameState = byWidth[frame.cols()]
            ?: error("unknown scripted frame width ${frame.cols()}")
    }

    private class ScriptVision(private val frames: ScriptedFrames) : PathingVision {
        override fun motionStatus(frame: Mat): MotionStatus = MotionStatus.Other
        override fun isInMainUi(frame: Mat): Boolean = frames.state(frame).mainUi
        override fun isInBigMap(frame: Mat): Boolean = frames.state(frame).bigMap
        override fun closeButton(frame: Mat): Pair<Int, Int>? = frames.state(frame).close
        override fun inDialogue(frame: Mat): Boolean = frames.state(frame).dialogue
        override fun lastDialogueOption(frame: Mat): Pair<Int, Int>? = frames.state(frame).option
        override fun zhongliSkillVisible(frame: Mat): Boolean = false
        override fun gadgetCooldownSeconds(frame: Mat): Double? = null
    }

    private class RecordingTouchClient(private val events: MutableList<String>) : TouchClient {
        var revokeResult = true
        var releaseResult = true
        var reopenResult = true

        override fun padHold(x: Int, y: Int): Boolean = record("padHold")
        override fun padRelease(): Boolean = record("padRelease")
        override fun buttonDown(id: String, x: Int, y: Int): Boolean = record("buttonDown:$id")
        override fun buttonUp(id: String): Boolean = record("buttonUp:$id")
        override fun tap(x: Int, y: Int, durationMs: Long): Boolean = record("tap:$x:$y")
        override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = record("swipe")
        override fun dragBegin(x: Int, y: Int): Boolean = record("dragBegin")
        override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean = record("dragStep")
        override fun dragEnd(): Boolean = record("dragEnd")
        override fun releaseAll(): Boolean = record("releaseAll")
        override fun releaseAllAndWait(timeoutMs: Long): Boolean = record("releaseAllAndWait", releaseResult)
        override fun revokePermitAndRelease(timeoutMs: Long): Boolean {
            events += "revoke"
            if (!revokeResult) return false
            return releaseAllAndWait(timeoutMs)
        }
        override fun reopenPermit(): Boolean = record("reopen", reopenResult)

        private fun record(name: String, ok: Boolean = true): Boolean {
            events += name
            return ok
        }
    }

    private class Harness(
        states: List<FrameState>,
        overrideVision: PathingVision? = null,
    ) {
        val events = ArrayList<String>()
        private val frames = ScriptedFrames(states)
        private val vision = overrideVision ?: ScriptVision(frames)
        val touch = RecordingTouchClient(events)
        private var nowNs = 10_000L * 1_000_000L
        val runtime = PathingRuntime(
            frames = frames,
            sleep = { ms -> nowNs += ms * 1_000_000L },
            nanoTime = { nowNs },
        )
        private val layout = PathingLayout(
            referenceSize = IntSize(100, 100),
            miniMap = null,
            joystick = JoystickLayout(50, 50, 10),
            buttons = GameButton.entries.associateWith { ControlPoint(80, 80) },
            pickup = ControlPoint(90, 90),
        )
        private val input = GameInput(layout, 100, 100, touch)
        private val map = TeyvatTemplateMatchMap(FileMapAssetSource(File(".")))
        private val waypoint = Waypoint(
            gameX = 0.0,
            gameY = 0.0,
            kind = WaypointKind.Path,
            moveMode = MoveMode.Walk,
            action = null,
            actionCode = null,
            actionParams = null,
            misidentification = Misidentification(),
        )
        val route = PathingRoute("yield", "Teyvat", null, null, listOf(waypoint))
        val executor = PathExecutor(
            runtime = runtime,
            input = input,
            locator = MiniMapLocator(MiniMapLayout(IntSize(100, 100), IntRect(50, 100, 100, 100))),
            settings = PathingSettings(),
            vision = vision,
            teleport = UnimplementedTeleport,
            log = {},
            nowMs = { nowNs / 1_000_000L },
            map = map,
            positionProbe = { frame, track ->
                events += "locate:${frame.bgr.cols()}"
                val state = frames.state(frame.bgr)
                if (state.atTarget) {
                    Point2f(track.imageX.toFloat(), track.imageY.toFloat())
                } else {
                    Point2f(track.imageX.toFloat() - 100f, track.imageY.toFloat())
                }
            },
        )
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            PathingTestData.ensureOpenCv()
        }
    }
}
