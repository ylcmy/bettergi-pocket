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
import com.bettergi.pocket.pathing.map.FileMapAssetSource
import com.bettergi.pocket.pathing.map.TeyvatTemplateMatchMap
import com.bettergi.pocket.pathing.minimap.MiniMapLayout
import com.bettergi.pocket.pathing.minimap.MiniMapLocator
import com.bettergi.pocket.pathing.model.Misidentification
import com.bettergi.pocket.pathing.model.MoveMode
import com.bettergi.pocket.pathing.model.PathingRoute
import com.bettergi.pocket.pathing.model.Waypoint
import com.bettergi.pocket.pathing.model.WaypointKind
import com.bettergi.pocket.pathing.party.PartyAvatar
import com.bettergi.pocket.pathing.party.PartySnapshot
import com.bettergi.pocket.pathing.party.PathingParty
import com.bettergi.pocket.pathing.party.VisibleAvatar
import com.bettergi.pocket.pathing.settings.PathingSettings
import com.bettergi.pocket.pathing.tp.UnimplementedTeleport
import com.bettergi.pocket.pathing.vision.MotionStatus
import com.bettergi.pocket.pathing.vision.PathingVision
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.IntSize
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat

class PathExecutorGuardianYieldTest {
    @Test
    fun `yield inside guardian renewal returns to walk loop on a fresh frame`() {
        val events = ArrayList<String>()
        val states = buildList {
            add(FrameState()) // prepare snapshot
            add(FrameState()) // after prepare switch
            add(FrameState()) // waypoint world guard
            add(FrameState(atTarget = false)) // move loop
            add(FrameState()) // walking avatar snapshot
            add(FrameState()) // guardian target snapshot
            add(FrameState(dialogue = true, mainUi = false)) // yield before guardian switch
            repeat(11) { add(FrameState()) }
            add(FrameState(atTarget = false)) // post-dialogue relocation
            add(FrameState()) // after guardian switch
            add(FrameState()) // skill guard
            add(FrameState()) // walk-back snapshot
            add(FrameState()) // walk-back guard
            add(FrameState()) // after walk-back switch
            add(FrameState(atTarget = true)) // fresh move loop after yield
            repeat(10) { add(FrameState(atTarget = true)) } // endpoint pickup
        }
        val frames = ScriptedFrames(states)
        val vision = ScriptVision(frames)
        val touch = PartyTouchClient(events)
        var nowNs = 10_000L * 1_000_000L
        val runtime = PathingRuntime(
            frames = frames,
            sleep = { ms -> nowNs += ms * 1_000_000L },
            nanoTime = { nowNs },
        )
        val layout = PathingLayout(
            referenceSize = IntSize(100, 100),
            miniMap = null,
            joystick = JoystickLayout(50, 50, 10),
            buttons = mapOf(
                GameButton.Skill to ControlPoint(75, 75),
                GameButton.Attack to ControlPoint(70, 70),
            ),
            pickup = ControlPoint(90, 90),
        )
        val input = GameInput(layout, 100, 100, touch)
        val settings = PathingSettings(
            mainAvatars = listOf("钟离"),
            guardianShortAvatars = listOf("芭芭拉"),
            guardianLongAvatars = emptyList(),
        )
        val party = PathingParty(
            runtime = runtime,
            input = input,
            recognition = { PartySnapshot(touch.visible()) },
            settings = settings,
            vision = vision,
            log = {},
            nowMs = { nowNs / 1_000_000L },
        )
        party.prepare(emptySet())

        val waypoint = Waypoint(
            gameX = 0.0,
            gameY = 0.0,
            kind = WaypointKind.Path,
            moveMode = MoveMode.Walk,
            action = null,
            actionCode = null,
            actionParams = null,
            misidentification = Misidentification(),
        )
        val route = PathingRoute("guardian-yield", "Teyvat", null, null, listOf(waypoint))
        val executor = PathExecutor(
            runtime = runtime,
            input = input,
            locator = MiniMapLocator(MiniMapLayout(IntSize(100, 100), IntRect(50, 100, 100, 100))),
            settings = settings,
            vision = vision,
            teleport = UnimplementedTeleport,
            log = {},
            nowMs = { nowNs / 1_000_000L },
            party = party,
            map = TeyvatTemplateMatchMap(FileMapAssetSource(File("."))),
            positionProbe = { frame, track ->
                events += "locate:${frame.bgr.cols()}"
                if (frames.state(frame.bgr).atTarget) {
                    Point2f(track.imageX.toFloat(), track.imageY.toFloat())
                } else {
                    Point2f(track.imageX.toFloat() - 100f, track.imageY.toFloat())
                }
            },
        )

        val result = executor.execute(route)

        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals("yielded renewal must not issue another stale walk hold", 1, events.count { it == "padHold" })
        assertTrue(events.contains("locate:19"))
        val freshLocate = events.indexOf("locate:25")
        assertTrue("post-yield walk loop must relocate from a fresh frame", freshLocate > events.indexOf("locate:19"))
        assertTrue(events.contains("tap:75:75"))
    }

    private data class FrameState(
        val dialogue: Boolean = false,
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
        override fun isInBigMap(frame: Mat): Boolean = false
        override fun closeButton(frame: Mat): Pair<Int, Int>? = null
        override fun inDialogue(frame: Mat): Boolean = frames.state(frame).dialogue
        override fun lastDialogueOption(frame: Mat): Pair<Int, Int>? = null
        override fun zhongliSkillVisible(frame: Mat): Boolean = false
        override fun gadgetCooldownSeconds(frame: Mat): Double? = null
    }

    private class PartyTouchClient(private val events: MutableList<String>) : TouchClient {
        private val team = listOf(
            PartyAvatar("钟离", "Zhongli", "Geo", false, false, 4.0, 12.0),
            PartyAvatar("芭芭拉", "Barbara", "Hydro", true, true, 32.0, 0.0),
            PartyAvatar("丽莎", "Lisa", "Electro", true, true, 1.0, 16.0),
            PartyAvatar("迪希雅", "Dehya", "Pyro", false, true, 20.0, 0.0),
        )
        private var active = "迪希雅"

        fun visible(): List<VisibleAvatar> = team.filter { it.name != active }
            .mapIndexed { index, avatar -> VisibleAvatar(avatar, IntRect(10, index * 30, 10, 10), 1f) }

        override fun tap(x: Int, y: Int, durationMs: Long): Boolean {
            when {
                x < 30 -> {
                    val target = team.filter { it.name != active }[y / 30]
                    active = target.name
                    events += "switch:${target.name}"
                }
                x == 75 -> events += "tap:75:75"
                x == 70 -> events += "tap:70:70"
                else -> events += "tap:$x:$y"
            }
            return true
        }

        override fun padHold(x: Int, y: Int): Boolean = record("padHold")
        override fun padRelease(): Boolean = record("padRelease")
        override fun buttonDown(id: String, x: Int, y: Int): Boolean = record("buttonDown:$id")
        override fun buttonUp(id: String): Boolean = record("buttonUp:$id")
        override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = record("swipe")
        override fun dragBegin(x: Int, y: Int): Boolean = record("dragBegin")
        override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean = record("dragStep")
        override fun dragEnd(): Boolean = record("dragEnd")
        override fun releaseAll(): Boolean = record("releaseAll")
        override fun releaseAllAndWait(timeoutMs: Long): Boolean = record("releaseAllAndWait")
        override fun revokePermitAndRelease(timeoutMs: Long): Boolean {
            events += "revoke"
            return releaseAllAndWait(timeoutMs)
        }
        override fun reopenPermit(deadlineElapsedMs: Long?): Boolean = record("reopen")

        private fun record(name: String): Boolean {
            events += name
            return true
        }
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            PathingTestData.ensureOpenCv()
        }
    }
}
