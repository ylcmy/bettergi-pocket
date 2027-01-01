package com.bettergi.pocket.pathing.executor

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.GadgetTap
import com.bettergi.pocket.pathing.model.RetryException
import com.bettergi.pocket.input.ForegroundReason
import com.bettergi.pocket.input.ForegroundState
import com.bettergi.pocket.input.ForegroundStatus
import java.util.concurrent.CancellationException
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
import com.bettergi.pocket.pathing.model.PathAction
import com.bettergi.pocket.pathing.model.PathingRoute
import com.bettergi.pocket.pathing.model.Waypoint
import com.bettergi.pocket.pathing.model.WaypointForTrack
import com.bettergi.pocket.pathing.model.WaypointKind
import com.bettergi.pocket.pathing.settings.PathingSettings
import com.bettergi.pocket.pathing.tp.BigMapUi
import com.bettergi.pocket.pathing.tp.MapTeleport
import com.bettergi.pocket.pathing.tp.PathingTeleport
import com.bettergi.pocket.pathing.tp.UnimplementedTeleport
import com.bettergi.pocket.pathing.vision.GadgetEvidence
import com.bettergi.pocket.pathing.vision.GadgetState
import com.bettergi.pocket.pathing.vision.MotionEvidence
import com.bettergi.pocket.pathing.vision.AnomalyCloseKind
import com.bettergi.pocket.pathing.vision.AnomalyCloseTarget
import com.bettergi.pocket.pathing.vision.MotionStatus
import com.bettergi.pocket.pathing.vision.PathingVision
import com.bettergi.pocket.pathing.vision.UnavailablePathingVision
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.IntSize
import java.io.File
import com.bettergi.pocket.pathing.party.PartyAvatar
import com.bettergi.pocket.pathing.party.PartyRecognizer
import com.bettergi.pocket.pathing.party.PartySnapshot
import com.bettergi.pocket.pathing.party.PathingParty
import com.bettergi.pocket.pathing.party.VisibleAvatar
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
    fun `stop while reading dialogue option revokes without tapping`() {
        lateinit var h: Harness
        val vision = object : PathingVision by UnavailablePathingVision {
            override fun inDialogue(frame: Mat) = true
            override fun lastDialogueOption(frame: Mat): Pair<Int, Int> {
                h.runtime.cancel("断链")
                return 7 to 8
            }
        }
        h = Harness(List(2) { FrameState(mainUi = false) }, overrideVision = vision)
        assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
        assertEquals(listOf("revoke", "reopen", "revoke"), h.events.filterNot { it == "releaseAllAndWait" })
    }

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
    fun `missing HUD templates abort before any route action`() {
        val h = Harness(List(12) { FrameState(atTarget = true) }, overrideVision = UnavailablePathingVision)
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertEquals(listOf("revoke"), h.events.filterNot { it == "releaseAllAndWait" })
    }

    @Test
    fun `first guarded frame rejects a replacement capture session before route input`() {
        val h = Harness(listOf(FrameState()) + List(15) { FrameState(session = 2, atTarget = true) })
        h.runtime.nextFrame(500)!!.bgr.release()
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertEquals(listOf("revoke"), h.events.filterNot { it == "releaseAllAndWait" })
    }

    @Test
    fun `route pickup runs on confirmed main UI without realtime pick switch`() {
        val harness = Harness(
            listOf(FrameState(mainUi = true), FrameState(mainUi = true, atTarget = true)) +
                List(10) { FrameState(mainUi = true, atTarget = true) },
        )

        val result = harness.executor.execute(harness.route)

        assertTrue(result.errorMessage, result.isSuccess)
        assertTrue(harness.events.count { it == "tap:90:90" } >= 2)
    }

    @Test
    fun `map recognition closes the region list then the map before resuming`() {
        val map = FrameState(bigMap = true, mainUi = false, mapClose = 31 to 32)
        val list = map.copy(region = true, mapClose = 21 to 22)
        val h = Harness(
            listOf(FrameState(lost = true), map, list, list, map, map) +
                List(18) { FrameState(atTarget = true) },
            mapRecognition = true,
        )
        val result = h.executor.execute(h.route)
        assertTrue(h.events.toString() + result.errorMessage, result.isSuccess)
        assertEquals(listOf("tap:21:22", "tap:31:32"), h.events.filter { it.startsWith("tap:") }.take(2))
        assertFalse("revoke" in h.events)
    }

    @Test
    fun `failed map close revokes input without retry or next segment`() {
        val map = FrameState(bigMap = true, mainUi = false, mapClose = 31 to 32)
        val world = FrameState(atTarget = true)
        for ((confirmation, tapOk) in listOf(
            listOf(world) to false,
            listOf(world.copy(session = 2)) to true,
            listOf(world.copy(sequence = 3)) to true,
            List(10) { map } to true,
            emptyList<FrameState>() to true,
        )) {
            val h = Harness(listOf(FrameState(lost = true), map, map) + confirmation, mapRecognition = true)
            h.touch.tapResult = tapOk
            val next = h.route.waypoints.single().copy(kind = WaypointKind.Teleport)
            assertTrue(h.executor.execute(h.route.copy(waypoints = h.route.waypoints + next)).abortBatch)
            assertEquals(listOf("tap:31:32", "revoke"),
                h.events.filterNot { it == "releaseAllAndWait" || it.startsWith("locate:") })
        }
    }

    @Test
    fun `disconnect during map recognition bypasses periodic stop interval`() {
        val map = FrameState(bigMap = true, mainUi = false, mapClose = 31 to 32)
        val h = Harness(listOf(FrameState(lost = true), map, map), mapRecognition = true)
        h.onMapControl = { h.stopReason = "断链" }
        assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
        assertTrue("revoke" in h.events)
        assertFalse(h.events.any { it.startsWith("tap:") })
    }

    @Test
    fun `stop during map recognition cancels before tapping and requires confirmed release`() {
        val map = FrameState(bigMap = true, mainUi = false, mapClose = 31 to 32)
        for (released in listOf(true, false)) {
            val h = Harness(listOf(FrameState(lost = true), map, map), mapRecognition = true)
            h.onMapControl = { h.runtime.cancel("断链") }
            h.touch.revokeResult = released
            val error = assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
            assertEquals(released, error !is TouchReleaseException)
            assertTrue("revoke" in h.events)
            assertFalse(h.events.any { it.startsWith("tap:") || it.startsWith("pad") || it == "reopen" })
        }
    }

    @Test
    fun `close waits past cached and 199 ms frames for the matching 200 ms frame`() {
        val popup = FrameState(mainUi = false, close = 7 to 8)
        val h = Harness(listOf(
            popup,
            popup.copy(arrival = 10099),
            popup.copy(arrival = 10101),
            popup.copy(arrival = 10300, close = 8 to 8),
            popup.copy(arrival = 10301, close = 9 to 8),
        ) + List(11) { FrameState(atTarget = true) })

        val result = h.executor.execute(h.route)

        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(listOf("tap:9:8"), h.events.takeWhile { it != "locate:6" }.filter { it.startsWith("tap:") })
    }

    @Test
    fun `early frames cannot hide a repeated sequence or conflicting target or extend confirmation`() {
        val popup = FrameState(mainUi = false, close = 7 to 8)
        val early = popup.copy(arrival = 10300)
        for (frames in listOf(
            listOf(early, popup.copy(sequence = 3)),
            listOf(early.copy(close = 80 to 8)),
            List(6) { early },
        )) {
            val h = Harness(listOf(popup, popup) + frames + popup + List(11) { FrameState(atTarget = true) })

            assertTrue(h.executor.execute(h.route).abortBatch)
            assertFalse(h.events.any { it == "reopen" || it.startsWith("tap:") })
        }
    }

    @Test
    fun `close requires two matching fresh frames after confirmed release`() {
        val popup = FrameState(mainUi = false, close = 7 to 8)
        for (pair in listOf(
            popup.copy(sequence = 1) to popup,
            popup to popup.copy(sequence = 2),
            popup to popup.copy(session = 2),
            popup.copy(arrival = 10100) to popup,
            popup to popup.copy(arrival = 10300),
            popup to popup.copy(kind = AnomalyCloseKind.Back),
            popup to popup.copy(close = 80 to 8),
            popup to FrameState(),
        )) {
            val h = Harness(listOf(popup, pair.first, pair.second))
            assertTrue(h.executor.execute(h.route).abortBatch)
            assertEquals(pair.toString(), listOf("revoke"), h.events.filterNot { it == "releaseAllAndWait" })
        }
        val h = Harness(List(3) { popup })
        h.touch.revokeResult = false
        assertThrows(TouchReleaseException::class.java) { h.executor.execute(h.route) }
        assertFalse(h.events.any { it == "reopen" || it.startsWith("tap:") })
    }

    @Test
    fun `route close cannot outlive cancellation permit loss or capture session`() {
        val states = List(3) { FrameState(mainUi = false, close = 7 to 8) } +
            List(15) { FrameState(session = 2, atTarget = true) }
        val stopped = Harness(states)
        stopped.touch.onRevoke = { stopped.runtime.cancel() }
        assertThrows(CancellationException::class.java) { stopped.executor.execute(stopped.route) }
        assertFalse(stopped.events.any { it == "reopen" || it.startsWith("tap:") })

        val denied = Harness(states)
        denied.touch.reopenResult = false
        assertTrue(denied.executor.execute(denied.route).abortBatch)
        assertFalse(denied.events.any { it.startsWith("tap:") })

        for (tapOk in listOf(false, true)) {
            val h = Harness(states)
            h.touch.tapResult = tapOk
            assertTrue(h.executor.execute(h.route).abortBatch)
            assertEquals(listOf("revoke", "reopen", "tap:7:8", "revoke"),
                h.events.filterNot { it == "releaseAllAndWait" })
        }
    }

    @Test
    fun `a similar close icon on the main UI never yields or taps close`() {
        val h = Harness(List(15) { FrameState(close = 7 to 8, atTarget = true) })
        val result = h.executor.execute(h.route)
        assertTrue(result.errorMessage, result.isSuccess)
        assertFalse(h.events.any { it == "revoke" || it == "tap:7:8" })
    }

    @Test
    fun `only a calibrated control matching the page can close it`() {
        val cooking = FrameState(mainUi = false, kind = AnomalyCloseKind.Cooking, close = 7 to 8)
        for (state in listOf(
            cooking, cooking.copy(cooking = true, close = null),
            cooking.copy(cooking = true, kind = AnomalyCloseKind.Back),
            cooking.copy(kind = AnomalyCloseKind.Close, dialogue = true),
            cooking.copy(kind = AnomalyCloseKind.Back, dialogue = true),
            cooking.copy(cooking = true, bigMap = true),
            FrameState(mainUi = false),
        )) {
            val h = Harness(listOf(state) + List(25) { FrameState(atTarget = true) })
            val next = h.route.waypoints.single().copy(kind = WaypointKind.Teleport)
            val route = h.route.copy(waypoints = h.route.waypoints + next)
            if (state.dialogue) {
                assertTrue(h.executor.execute(h.route).isSuccess)
            } else {
                assertTrue(state.toString(), h.executor.execute(route).abortBatch)
                assertFalse("reopen" in h.events)
            }
            assertTrue("revoke" in h.events)
            assertFalse(h.events.any { it == "tap:7:8" || it.startsWith("pad") })
        }
    }

    @Test
    fun `cooking close target wins over dialogue and relocates from the next frame`() {
        val harness = Harness(
            List(3) {
                FrameState(close = 7 to 8, kind = AnomalyCloseKind.Cooking, cooking = true,
                    dialogue = true, option = 5 to 6, mainUi = false)
            } + List(11) { FrameState(atTarget = true) },
        )

        val result = harness.executor.execute(harness.route)

        assertTrue(result.errorMessage, result.isSuccess)
        val events = harness.events
        val revoke = events.indexOf("revoke")
        val reopen = events.indexOf("reopen")
        val close = events.indexOf("tap:7:8")
        val relocated = events.indexOf("locate:4")
        assertTrue(revoke >= 0 && reopen > revoke)
        assertTrue(close > reopen && relocated > close)
        assertFalse(events.contains("tap:5:6"))
        assertFalse(
            events.subList(reopen, relocated).any { it.startsWith("pad") || it == "tap:90:90" },
        )
    }

    @Test
    fun `verify after settling without repeating a drifting target or resuming on stale evidence`() {
        val popup = FrameState(mainUi = false, close = 7 to 8)
        val prefix = List(3) { popup }
        val world = FrameState(atTarget = true)
        val success = Harness(prefix + world.copy(lost = true, arrival = 10699) + List(11) { world })
        var tappedAt = 0L
        success.touch.onTap = { if (tappedAt == 0L) tappedAt = success.nowMs() }
        var locatedAt = 0L
        success.onLocate = { locatedAt = success.nowMs() }
        assertTrue(success.executor.execute(success.route).isSuccess)
        assertTrue("locate:5" in success.events)
        assertTrue(locatedAt - tappedAt in 500L..650L)

        for (tail in listOf(
            List(3) { popup.copy(close = 9 to 10) },
            listOf(popup.copy(close = 24 to 8), popup.copy(close = 13 to 8), popup.copy(close = 9 to 8)),
            listOf(world.copy(lost = true)),
            listOf(world.copy(sequence = 3)),
            listOf(world.copy(mainUi = false, bigMap = true)),
            listOf(world.copy(mainUi = false)),
            emptyList(),
        )) {
            val h = Harness(prefix + tail)
            val next = h.route.waypoints.single().copy(kind = WaypointKind.Teleport)
            assertTrue(h.executor.execute(h.route.copy(waypoints = h.route.waypoints + next)).abortBatch)
            assertEquals(listOf("tap:7:8"), h.events.filter { it.startsWith("tap:") || it.startsWith("pad") })
        }

        val late = Harness(prefix + List(11) { world })
        late.onSleep = { if ("tap:7:8" in late.events) late.advance(2100) }
        assertTrue(late.executor.execute(late.route).abortBatch)
        assertFalse(late.events.any { it.startsWith("locate:") })
        val stopped = Harness(prefix + List(11) { world })
        stopped.onSleep = { if ("tap:7:8" in stopped.events) stopped.stopReason = "断链" }
        assertThrows(CancellationException::class.java) { stopped.executor.execute(stopped.route) }
        assertEquals("revoke", stopped.events.last { it != "releaseAllAndWait" })
    }

    @Test
    fun `two layers then one on retry exhaust the segment budget until the next segment`() {
        val first = List(3) { FrameState(mainUi = false, close = 7 to 8) }
        val second = List(3) { FrameState(mainUi = false, close = 80 to 8) }
        val world = FrameState(atTarget = true)
        for (newSegment in listOf(false, true)) {
            val prefix = first + second + FrameState() + first + world
            val h = Harness(prefix + List(if (newSegment) 10 else 0) { world } + second + world + first + world)
            h.onLocate = { if (it == 7) h.advance(240001) }
            val next = h.route.waypoints.single().copy(kind = WaypointKind.Teleport)
            val result = h.executor.execute(h.route.copy(waypoints = h.route.waypoints + next))
            assertTrue(h.events.toString(), "locate:11" in h.events)
            assertEquals(!newSegment, result.abortBatch)
            val taps = h.events.filter { it.startsWith("tap:") && it != "tap:90:90" }
            val expected = listOf("tap:7:8", "tap:80:8", "tap:7:8")
            assertEquals(h.events.toString(), if (newSegment) expected + "tap:80:8" else expected, taps)
        }
    }

    @Test
    fun `relocation must still be active and reliable before any route action`() {
        val popup = List(3) { FrameState(mainUi = false, close = 7 to 8) }
        val stopped = Harness(popup + FrameState())
        stopped.onLocate = { stopped.stopReason = "断链" }
        assertThrows(CancellationException::class.java) { stopped.executor.execute(stopped.route) }
        assertEquals("revoke", stopped.events.last { it != "releaseAllAndWait" })

        for (bad in listOf(FrameState(lost = true), FrameState(distance = 600f))) {
            val map = FrameState(mainUi = false, bigMap = true, mapClose = 31 to 32)
            val h = Harness(popup + bad + map + map + List(11) { FrameState(atTarget = true) }, mapRecognition = true)
            assertTrue(h.executor.execute(h.route).abortBatch)
            assertEquals(listOf("tap:7:8"), h.events.filter { it.startsWith("tap:") || it.startsWith("pad") })
        }
    }

    @Test
    fun `persistent close screen with no progress aborts after one attempt`() {
        val harness = Harness(List(10) { FrameState(close = 7 to 8, mainUi = false) })

        val result = harness.executor.execute(harness.route)

        assertFalse(result.isSuccess)
        assertTrue(result.abortBatch)
        assertEquals(1, harness.events.count { it == "tap:7:8" })
        assertFalse(harness.events.any { it.startsWith("pad") || it == "tap:90:90" })
    }

    @Test
    fun `changing close targets remain bounded`() {
        val harness = Harness(
            listOf(7 to 8, 80 to 10, 11 to 90).flatMap { point ->
                List(3) { FrameState(close = point, mainUi = false) }
            },
        )

        val result = harness.executor.execute(harness.route)

        assertFalse(result.isSuccess)
        assertTrue(result.abortBatch)
        assertEquals(1, harness.events.count { it == "tap:7:8" })
        assertEquals(1, harness.events.count { it == "tap:80:10" })
        assertFalse(harness.events.contains("tap:11:90"))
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
    fun `denied preparation switch aborts the batch before the next segment`() {
        val h = Harness(List(28) { FrameState() }, guardian = "七七")
        h.touch.tapResult = false
        val next = h.route.waypoints.first().copy(kind = WaypointKind.Teleport)
        val result = h.executor.execute(h.route.copy(waypoints = h.route.waypoints + next))
        assertTrue(h.events.toString(), result.abortBatch)
        assertEquals(listOf("tap:15:5", "revoke"), h.events.filterNot { it == "releaseAllAndWait" })
    }

    @Test
    fun `unknown preparation exhausts two counted three second attempts without input`() {
        val h = Harness(List(80) { FrameState(motion = MotionStatus.Unknown) }, walker = "甲")
        val start = h.nowMs()
        val result = h.executor.execute(h.route)
        assertFalse(result.isSuccess)
        assertFalse(result.abortBatch)
        assertEquals(6_100L, h.nowMs() - start)
        assertTrue(h.events.toString(), h.events.all { it == "releaseAllAndWait" })
    }

    @Test
    fun `unavailable or unknown during movement leaves ordinary walking uninterrupted`() {
        for (available in listOf(false, true)) {
            val h = Harness(List(26) { FrameState(
                distance = 12f,
                motion = if (it < 7) MotionStatus.Ground else MotionStatus.Unknown,
                atTarget = it >= 12,
            ) }, guardian = "七七", walker = "甲")
            h.motionAvailable = available
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(listOf("tap:15:5"), h.events.filter { it.startsWith("tap:") && it != "tap:90:90" })
            val walking = h.events.subList(h.events.indexOf("padHold"), h.events.lastIndexOf("padHold") + 1)
            assertFalse(h.events.toString(), "releaseAllAndWait" in walking)
        }
    }

    @Test
    fun `capture session changes during switch guard revoke before dispatch`() {
        val h = Harness(List(4) { FrameState() } + FrameState(session = 2), guardian = "七七")
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertEquals(listOf("revoke"), h.events.filterNot { it == "releaseAllAndWait" })
    }

    @Test
    fun `walker waits for two moving ground frames and can switch after swimming`() {
        val h = Harness(List(38) { FrameState(
            motion = if (it in 7..9) MotionStatus.Swim else MotionStatus.Ground,
            atTarget = it >= 26,
        ) }, walker = "甲")
        assertTrue(h.executor.execute(h.route).isSuccess)
        val taps = h.events.indices.filter { h.events[it] == "tap:15:5" }
        assertEquals(h.events.toString(), 4, taps.size)
        assertTrue(h.events.toString(), h.events.indexOf("locate:11") in 1 until taps[1])
    }

    @Test
    fun `failed guardian switch cannot request review with the pre-switch ground frame`() {
        val states = List(38) { FrameState(
            motion = if (it == 22) MotionStatus.Unknown else MotionStatus.Ground,
            atTarget = it >= 23,
        ) }
        val h = Harness(states, review = true, guardian = "甲")
        val result = h.executor.execute(h.route)
        assertEquals(h.events.toString(), 4, h.events.count { it == "tap:15:5" })
        assertFalse(h.events.toString(), "reopen" in h.events)
        assertTrue(result.abortBatch)
    }

    @Test
    fun `walking avatar snapshot interrupts consecutive ground even when already active`() {
        val states = List(24) { FrameState(
            atTarget = it >= 11,
        ) }
        val h = Harness(states, review = true, walker = "七七")
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertTrue(h.events.toString(), "locate:9" in h.events)
        assertFalse("reopen" in h.events)
    }

    @Test
    fun `guardian snapshot breaks ground confirmation until two new walking frames during cooldown`() {
        val states = List(31) { FrameState(atTarget = it >= 17) }
        for (holds in 3..4) {
            val h = Harness(states, review = true, guardian = "七七", unknownAt = holds)
            val result = h.executor.execute(h.route)
            assertTrue(h.events.toString(), "tap:75:75" in h.events)
            assertEquals(h.events.toString(), holds == 4, "reopen" in h.events)
            assertEquals(holds == 3, result.abortBatch)
            assertEquals(holds == 4, result.isSuccess)
        }
    }

    @Test
    fun `guardian skill cannot resume movement into a protected page`() {
        val h = Harness(List(13) { FrameState() } + FrameState(bigMap = true), guardian = "七七")
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertTrue(h.events.toString(), "tap:75:75" in h.events)
        assertEquals(h.events.toString(), 2, h.events.count { it == "padHold" })
    }

    @Test
    fun `unknown mid dialogue stops before the next option`() {
        val h = Harness(listOf(
            FrameState(dialogue = true, mainUi = false),
            FrameState(mainUi = false),
            FrameState(dialogue = true, option = 7 to 8, mainUi = false),
        ))
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertFalse(h.events.any { it.startsWith("tap:") || it.startsWith("pad") })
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

    @Test
    fun `one ground frame cannot authorize walking review`() {
        val h = Harness(List(15) { FrameState(atTarget = it >= 2) }, review = true, unknownAt = 1)
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertFalse("reopen" in h.events)
    }

    @Test
    fun `only consecutive fresh ground in one capture session authorizes review`() {
        val frames = listOf(FrameState(), FrameState(sequence = 1), FrameState(sequence = 2),
            FrameState(sequence = 3, motion = MotionStatus.Unknown))
        val source = ScriptedFrames(frames) { 0L }
        val vision = ScriptVision(source)
        val confirmation = GroundConfirmation()
        val confirmations = frames.map {
            val frame = requireNotNull(source.acquireNewer(0, 0))
            try {
                confirmation.observe(frame, vision)
            } finally {
                frame.bgr.release()
            }
        }
        assertEquals(listOf(false, false, true, false), confirmations)

        fun canResume(prefix: List<FrameState>): Boolean {
            val h = Harness(prefix + List(15) { FrameState(atTarget = true) },
                review = true, unknownAt = prefix.size)
            val result = h.executor.execute(h.route)
            assertEquals(result.isSuccess, "reopen" in h.events)
            return result.isSuccess
        }
        // 路线取帧层遇到旧帧立即终止，不能继续派发输入来等下一张。
        assertFalse(canResume(frames.take(2)))
        assertFalse(canResume(frames.take(3)))
        assertTrue(canResume(listOf(frames[0], frames[2])))
        assertFalse(canResume(listOf(frames[0], frames[2], frames[3])))
        assertFalse(canResume(listOf(FrameState(sequence = 2), FrameState(sequence = 1))))
        assertFalse(canResume(listOf(FrameState(session = 2), FrameState())))
    }

    @Test
    fun `unavailable motion permits walking but cannot authorize review even with a ground reading`() {
        val unavailable = object : PathingVision by UnavailablePathingVision {
            override fun isInMainUi(frame: Mat) = true
            override fun motionStatus(frame: Mat) = MotionStatus.Ground
        }
        val states = List(15) { FrameState(atTarget = it >= 3) }
        val walk = Harness(states, unavailable, review = true, eventOnly = true)
        assertTrue(walk.executor.execute(walk.route).isSuccess)
        assertTrue("padHold" in walk.events)
        val interrupted = Harness(states, unavailable, review = true)
        assertTrue(interrupted.executor.execute(interrupted.route).abortBatch)
        assertFalse("reopen" in interrupted.events)
    }

    @Test
    fun `motion requires one positive signal in a stable main UI frame`() {
        val states = listOf(
            FrameState(), FrameState(motion = MotionStatus.Fly), FrameState(motion = MotionStatus.Climb),
            FrameState(motion = MotionStatus.Swim), FrameState(motion = MotionStatus.Unknown),
            FrameState(mainUi = false), FrameState(transition = true), FrameState(second = MotionStatus.Swim),
        )
        val frames = ScriptedFrames(states) { 1L }
        val vision = ScriptVision(frames)
        val actual = states.map {
            val frame = frames.acquireNewer(0L, 100L)!!
            try {
                vision.motionStatus(frame.bgr)
            } finally {
                frame.bgr.release()
            }
        }
        assertEquals(listOf(MotionStatus.Ground, MotionStatus.Fly, MotionStatus.Climb, MotionStatus.Swim,
            MotionStatus.Unknown, MotionStatus.Unknown, MotionStatus.Unknown, MotionStatus.Unknown), actual)
    }

    @Test
    fun `motion becoming unavailable between ground frames breaks confirmation`() {
        val h = Harness(List(15) { FrameState(atTarget = it >= 4) }, review = true, unknownAt = 3)
        h.onLocate = { h.motionAvailable = it != 1 }
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertFalse("reopen" in h.events)
    }

    @Test
    fun `first ground after dialogue cannot reuse ground from before the scene change`() {
        val states = listOf(FrameState(), FrameState(dialogue = true)) +
            List(11) { FrameState() } + List(15) { FrameState(atTarget = it > 0) }
        val h = Harness(states, review = true, eventOnly = true)
        h.onSleep = {
            if (h.events.count { it == "padHold" } == 2 && !h.runtime.review!!.notifyUnknown(h.nowMs())) {
                h.runtime.cancel()
            }
        }
        assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
        assertEquals(1, h.events.count { it == "reopen" })
    }

    @Test
    fun `connection loss or denied permit during review leaves no further route input`() {
        for (disconnect in listOf(true, false)) {
            val h = Harness(List(15) { FrameState(atTarget = it >= 5) }, review = true)
            if (disconnect) h.onLocate = { if (it == 3) h.connection = "new" }
            else h.touch.reopenResult = false
            assertTrue(h.executor.execute(h.route).abortBatch)
            assertTrue("revoke" in h.events)
            assertEquals(!disconnect, "reopen" in h.events)
            assertTrue(h.events.dropWhile { it != "revoke" }.all {
                it == "revoke" || it == "reopen" || it.startsWith("release") || it.startsWith("locate")
            })
        }
    }

    @Test
    fun `foreground review releases and uses second ground fix at original target without replay`() {
        val h = groundReviewHarness()
        val result = h.executor.execute(h.route)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(11200L, h.touch.reopenDeadline)
        val events = h.events.filter { it == "padHold" || it == "revoke" || it == "reopen" || it.startsWith("locate") }
        assertEquals(listOf("locate:1", "padHold", "locate:2", "padHold", "revoke", "locate:3", "locate:4", "reopen"), events)
    }

    @Test
    fun `repeated unknown events cannot extend the first second or enable another attempt`() {
        val h = Harness(List(15) { FrameState(atTarget = it >= 3) }, review = true, eventOnly = true)
        var sent = false
        h.onSleep = {
            if (!sent && h.events.count { it == "padHold" } == 2) {
                sent = true
                assertTrue(h.runtime.review!!.notifyUnknown(10200))
                assertTrue(h.runtime.review!!.notifyUnknown(10250))
            }
        }
        h.onLocate = { if (it == 4) h.advance(900) }
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertTrue("locate:4" in h.events)
        assertFalse("reopen" in h.events)
    }

    @Test
    fun `resumed walk may continue but never opens a second review`() {
        val h = Harness(List(18) { FrameState(atTarget = it >= 5) }, review = true)
        val result = h.executor.execute(h.route)
        assertTrue(h.events.toString(), result.isSuccess)
        assertEquals(1, h.events.count { it == "reopen" })
        assertEquals(4, h.events.count { it == "padHold" })
        assertFalse(h.runtime.review!!.notifyUnknown(10200))
    }

    @Test
    fun `only confirmed ordinary ground walking can wait for foreground`() {
        for (motion in MotionStatus.entries - MotionStatus.Ground) {
            val h = Harness(listOf(FrameState(), FrameState(motion = motion)) + List(15) { FrameState(atTarget = true) }, review = true)
            assertTrue(motion.name, h.executor.execute(h.route).abortBatch)
            assertFalse("reopen" in h.events)
        }
    }

    @Test
    fun `review needs two fresh same-session ground fixes and never clicks through protection`() {
        val badFrames = listOf(
            FrameState(sequence = 3), FrameState(session = 2), FrameState(arrival = 10200),
            FrameState(arrival = 30000), FrameState(motion = MotionStatus.Unknown),
            FrameState(motion = MotionStatus.Fly), FrameState(lost = true),
            FrameState(close = 1 to 2, mainUi = false), FrameState(dialogue = true),
        )
        for (bad in badFrames) {
            val h = Harness(List(3) { FrameState() } + bad + List(15) { FrameState(atTarget = true) }, review = true)
            assertTrue(bad.toString(), h.executor.execute(h.route).abortBatch)
            assertFalse(h.events.dropWhile { it != "revoke" }.any { it == "reopen" || it.startsWith("tap") || it == "padHold" })
        }
        val short = Harness(List(3) { FrameState() }, review = true)
        assertTrue(short.executor.execute(short.route).abortBatch)
        assertFalse("reopen" in short.events)
    }

    @Test
    fun `new unknown while verifying ground fixes cancels the batch`() {
        val h = groundReviewHarness()
        h.onLocate = {
            if (it == 3 && !h.runtime.review!!.notifyUnknown(10201)) h.runtime.cancel()
        }
        assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
        assertFalse("reopen" in h.events)
    }

    @Test
    fun `manual stop during final foreground check beats reopening`() {
        val h = groundReviewHarness()
        h.onForeground = { if ("locate:4" in h.events) h.runtime.cancel() }
        assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
        assertFalse("reopen" in h.events)
    }

    @Test
    fun `unconfirmed release or changed client cannot get a walking permit`() {
        val states = List(15) { FrameState(atTarget = it >= 3) }
        val locked = Harness(states, review = true)
        locked.touch.revokeResult = false
        assertThrows(TouchReleaseException::class.java) { locked.executor.execute(locked.route) }
        assertFalse("reopen" in locked.events)
        val changed = Harness(states, review = true)
        changed.onForeground = { if ("revoke" in changed.events) changed.client = "com.miHoYo.GenshinImpact" }
        assertTrue(changed.executor.execute(changed.route).abortBatch)
        assertFalse("reopen" in changed.events)
    }

    @Test
    fun `nonwalking and unrecognized movement never get a review`() {
        for (mode in listOf(MoveMode.Run, MoveMode.Dash, MoveMode.Swim, MoveMode.Climb, MoveMode.fromCode("future"))) {
            val h = Harness(List(15) { FrameState(atTarget = it >= 3) }, review = true, mode = mode)
            assertTrue(mode.name, h.executor.execute(h.route).abortBatch)
            assertFalse("reopen" in h.events)
        }
    }

    @Test
    fun `client loss while opening fresh permit stops before the next movement`() {
        val h = Harness(List(16) { FrameState(atTarget = it >= 4) }, review = true)
        h.onForeground = { if ("reopen" in h.events) h.client = "com.miHoYo.GenshinImpact" }
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertEquals(2, h.events.count { it == "padHold" })
    }

    @Test
    fun `unavailable flight motion skips takeoff and logs skipped plunge`() {
        val h = Harness(List(24) { FrameState(atTarget = it >= 2) }, mode = MoveMode.Fly,
            stopFlying = true, params = "500")
        h.motionAvailable = false
        assertTrue(h.executor.execute(h.route).isSuccess)
        assertFalse("tap:80:80" in h.events)
        assertFalse("tap:70:70" in h.events)
        assertTrue(h.logs.any { "下落攻击" in it && "跳过" in it })
    }

    @Test
    fun `flight requires consecutive ground and permits another jump at 800 but not 799 ms`() {
        for (other in MotionStatus.entries - MotionStatus.Ground) {
            for (elapsed in listOf(799L, 800L)) {
                val h = Harness(List(25) {
                    FrameState(motion = if (it == 1) other else MotionStatus.Ground, atTarget = it >= 5)
                }, mode = MoveMode.Fly)
                var firstJumpAt = 0L
                h.onLocate = {
                    if (it == 4) firstJumpAt = h.nowMs()
                    if (it == 5) h.advance(firstJumpAt + elapsed - h.nowMs())
                }
                assertTrue(h.executor.execute(h.route).isSuccess)
                val expected = if (elapsed == 799L) listOf("locate:4") else listOf("locate:4", "locate:5")
                assertEquals(expected, h.events.filter {
                    it.startsWith("locate:") || it == "tap:80:80"
                }.zipWithNext().filter { it.second == "tap:80:80" }.map { it.first })
            }
        }
    }

    @Test
    fun `continuous unknown takeoff consumes a retry only beyond three seconds`() {
        val h = Harness(List(64) { FrameState(motion = MotionStatus.Unknown) }, mode = MoveMode.Fly)
        val result = h.executor.execute(h.route)
        assertFalse(result.isSuccess)
        assertFalse(result.abortBatch)
        assertEquals(2, h.logs.count { "起跳" in it && "未知" in it })
        assertEquals(62, h.events.count { it == "padHold" })
        assertFalse("tap:80:80" in h.events)
    }

    @Test
    fun `plunge action with default walking mode still checks actual flight`() {
        val h = Harness(listOf(FrameState(atTarget = true)) + List(2) { FrameState(motion = MotionStatus.Fly) } +
            List(20) { FrameState() }, stopFlying = true)
        assertTrue(h.executor.execute(h.route).isSuccess)
        assertEquals(1, h.events.count { it == "tap:70:70" })
    }

    @Test
    fun `plunge needs two fly frames then waits for two matching landing frames without jumps`() {
        for (params in listOf(null, "500")) {
            for (landing in listOf(MotionStatus.Ground, MotionStatus.Climb, MotionStatus.Swim)) {
                val motions = listOf(MotionStatus.Fly, MotionStatus.Unknown, MotionStatus.Unknown,
                    MotionStatus.Climb, MotionStatus.Swim, MotionStatus.Fly, MotionStatus.Fly,
                    MotionStatus.Fly, MotionStatus.Unknown, landing, landing)
                val h = Harness(listOf(FrameState(atTarget = true)) + motions.map { FrameState(motion = it) } +
                    List(20) { FrameState() }, mode = MoveMode.Fly, stopFlying = true, params = params)
                h.onMotion = { h.events += "motion:$it" }
                assertTrue(h.executor.execute(h.route).isSuccess)
                assertFalse("tap:80:80" in h.events)
                assertEquals(1, h.events.count { it == "tap:70:70" })
                assertEquals("motion:8", h.events[h.events.indexOf("tap:70:70") - 1])
                assertEquals("motion:12", h.events.last { it.startsWith("motion:") })
            }
        }
    }

    @Test
    fun `plunge spends fifteen seconds per attempt in persistent fly or unknown`() {
        for (motion in listOf(MotionStatus.Fly, MotionStatus.Unknown)) {
            val h = Harness(List(102) { FrameState(atTarget = true, motion = motion) },
                mode = MoveMode.Fly, stopFlying = true)
            val start = h.nowMs()
            val result = h.executor.execute(h.route)
            assertFalse(result.isSuccess)
            assertFalse(result.abortBatch)
            assertEquals(2, h.logs.count { "下落攻击" in it && "超时" in it })
            assertEquals(30100L, h.nowMs() - start)
            assertEquals(if (motion == MotionStatus.Fly) 2 else 0, h.events.count { it == "tap:70:70" })
        }
    }

    @Test
    fun `flight revokes on stop disconnect or denied touch and fails closed on unconfirmed release`() {
        for (plunge in listOf(false, true)) {
            for (failure in listOf("stop", "disconnect", "denied", "release", "session")) {
                val decision = if (plunge) 3 else 2
                val h = Harness(List(6) {
                    FrameState(atTarget = plunge, motion = if (plunge) MotionStatus.Fly else MotionStatus.Ground,
                        session = if (failure == "session" && it + 1 == decision) 2 else 1)
                }, mode = MoveMode.Fly, stopFlying = plunge)
                h.onMotion = {
                    if (it == decision) when (failure) {
                        "stop" -> h.runtime.cancel()
                        "disconnect" -> h.stopReason = "断链"
                        "denied" -> h.touch.tapResult = false
                        "release" -> {
                            h.touch.tapResult = false
                            h.touch.revokeResult = false
                        }
                    }
                }
                when (failure) {
                    "stop", "disconnect" -> assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
                    "release" -> assertThrows(TouchReleaseException::class.java) { h.executor.execute(h.route) }
                    else -> assertTrue(h.executor.execute(h.route).abortBatch)
                }
                assertEquals(if (failure in listOf("denied", "release")) 1 else 0,
                    h.events.count { it.startsWith("tap:") })
                assertTrue("revoke" in h.events)
                assertTrue(h.events.drop(h.events.indexOf("revoke") + 1).all { it == "releaseAllAndWait" })
            }
        }
    }

    @Test
    fun `sprint needs two fresh ground frames and releases before locating off ground`() {
        for (motion in listOf(MotionStatus.Unknown, MotionStatus.Swim, MotionStatus.Climb, MotionStatus.Fly)) {
            val h = Harness(List(16) { FrameState(
                motion = if (it == 2) motion else MotionStatus.Ground, atTarget = it >= 5,
            ) }, mode = MoveMode.Run)
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(listOf("locate:1", "locate:2", "buttonDown:sprint", "buttonUp:sprint",
                "locate:3", "locate:4", "locate:5", "buttonDown:sprint", "locate:6"),
                h.events.filter { it.startsWith("locate") || it.endsWith(":sprint") }.take(9))
        }
    }

    @Test
    fun `sprint permissions follow motion capability freshness and touch receipts`() {
        for (mode in listOf(MoveMode.Walk, MoveMode.Dash, MoveMode.Run)) {
            val action = if (mode == MoveMode.Run) "buttonDown:sprint" else "tap:80:80"
            for (available in listOf(false, true)) {
                val h = Harness(List(14) { FrameState(motion = MotionStatus.Unknown, atTarget = it >= 2) }, mode = mode)
                h.motionAvailable = available
                assertTrue(h.executor.execute(h.route).isSuccess)
                assertTrue("padHold" in h.events)
                assertEquals(mode.name, !available, action in h.events)
            }
            val denied = Harness(List(14) { FrameState(atTarget = it >= 3) }, mode = mode)
            denied.touch.deny = action
            assertTrue(denied.executor.execute(denied.route).abortBatch)
            assertEquals(listOf(action, "revoke"), denied.events.dropWhile { it != action }
                .filterNot { it == "releaseAllAndWait" })

            val stale = Harness(List(16) { FrameState(atTarget = it >= 4) }, mode = mode)
            stale.onLocate = { if (it == 2) stale.runtime.nextFrame(100)?.bgr?.release() }
            assertTrue(stale.executor.execute(stale.route).isSuccess)
            assertFalse(action in stale.events)
        }
        val held = Harness(List(16) { FrameState(atTarget = it >= 5) }, mode = MoveMode.Run)
        held.onLocate = { if (it == 3) held.runtime.nextFrame(100)?.bgr?.release() }
        assertTrue(held.executor.execute(held.route).isSuccess)
        assertEquals(listOf("buttonDown:sprint", "locate:3", "buttonUp:sprint", "locate:5"),
            held.events.filter { it.endsWith(":sprint") || it.startsWith("locate") }.drop(2).take(4))

        val release = Harness(listOf(FrameState(), FrameState(), FrameState(motion = MotionStatus.Swim)),
            mode = MoveMode.Run)
        release.touch.deny = "buttonUp:sprint"
        assertThrows(TouchReleaseException::class.java) { release.executor.execute(release.route) }
        assertEquals(listOf("buttonUp:sprint", "revoke"), release.events.takeLastWhile { it != "buttonDown:sprint" }
            .filter { it.endsWith(":sprint") || it == "revoke" })
    }

    @Test
    fun `recovery needs nine new stationary samples after swimming and stops on an airborne retreat frame`() {
        // 1 到达上一点，2..10 仅八个确认样本，11..21 游泳，22..31 重新确认并采满九个。
        for (lossAt in listOf(32, 33)) {
            val h = Harness((1..lossAt + 12).map { index ->
                FrameState(atTarget = index == 1 || index > lossAt, motion = when (index) {
                    in 11..21 -> MotionStatus.Swim
                    lossAt -> MotionStatus.Fly
                    else -> MotionStatus.Ground
                })
            }, mode = MoveMode.Run)
            h.onLocate = { h.advance(1100) }
            val result = h.executor.execute(h.route.copy(waypoints = h.route.waypoints + h.route.waypoints))
            assertTrue(h.events.toString(), result.isSuccess)
            assertEquals(30, h.events.count { it == "padHold" })
            assertEquals(2, h.events.count { it == "buttonDown:sprint" })
            assertFalse("locate:$lossAt" in h.events)
            assertTrue("locate:${lossAt + 1}" in h.events)
        }
    }

    @Test
    fun `sprint stops on cancellation disconnect session loss or frame timeout without further dispatch`() {
        for (failure in listOf("stop", "disconnect", "session", "timeout")) {
            val frames = List(2) { FrameState() } + when (failure) {
                "timeout" -> emptyList()
                "session" -> listOf(FrameState(session = 2))
                else -> listOf(FrameState())
            }
            val h = Harness(frames, mode = MoveMode.Run)
            h.onLocate = { if (it == 3) {
                if (failure == "stop") h.runtime.cancel() else h.stopReason = "断链"
            } }
            if (failure == "stop" || failure == "disconnect") {
                assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
            } else {
                assertTrue(h.executor.execute(h.route).abortBatch)
            }
            assertTrue("buttonDown:sprint" in h.events)
            assertEquals(failure, listOf("revoke"), h.events.dropWhile { it != "buttonDown:sprint" }
                .drop(1).filterNot { it == "releaseAllAndWait" || it == "locate:3" })
        }
    }

    @Test
    fun `lost position after popup during recovery aborts before returning to movement`() {
        val h = Harness(
            List(11) { FrameState(atTarget = it == 0) } +
                List(3) { FrameState(mainUi = false, close = 7 to 8) } +
                FrameState(lost = true) + List(15) { FrameState(atTarget = true) },
        )
        h.onLocate = { h.advance(1100) }
        val result = h.executor.execute(h.route.copy(waypoints = h.route.waypoints + h.route.waypoints))
        assertTrue("tap:7:8" in h.events)
        assertTrue(result.abortBatch)
        assertTrue("locate:15" in h.events)
        assertFalse("locate:16" in h.events)
    }

    @Test
    fun `recovery discards a superseded fix only when motion is available`() {
        for (available in listOf(true, false)) {
            // 首次回退定位期间插入额外帧。未接入时仍应先全释放并开始回退。
            val fix = if (available) 12 else 11
            val h = Harness((1..fix + 16).map { index ->
                FrameState(atTarget = index == 1 || index >= fix + 2, motion =
                    if (index == fix + 1) MotionStatus.Swim else MotionStatus.Ground)
            })
            h.motionAvailable = available
            h.onLocate = {
                h.advance(1100)
                if (it == fix) h.runtime.nextFrame(100)?.bgr?.release()
            }
            val result = h.executor.execute(h.route.copy(waypoints = h.route.waypoints + h.route.waypoints))
            assertTrue("locate:$fix" in h.events)
            assertTrue(result.isSuccess)
            assertEquals("releaseAllAndWait", h.events[h.events.indexOf("locate:$fix") - 1])
            val afterFix = h.events.dropWhile { it != "locate:$fix" }.drop(1)
            assertEquals(if (available) "locate:${fix + 2}" else "releaseAllAndWait", afterFix.first())
            assertEquals(if (available) 10 else 9, h.events.count { it == "padHold" })
        }
    }

    @Test
    fun `sprint releases on extra frame before waiting for another guarded frame`() {
        val h = Harness(listOf(FrameState(), FrameState(), FrameState(motion = MotionStatus.Swim)),
            mode = MoveMode.Run)
        var consumed = false
        h.onSleep = {
            if (!consumed && "buttonDown:sprint" in h.events) {
                consumed = true
                h.runtime.nextFrame(100)?.bgr?.release()
            }
        }
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertEquals(listOf("buttonDown:sprint", "buttonUp:sprint", "revoke"),
            h.events.filter { it.endsWith(":sprint") || it == "revoke" })
    }

    @Test fun `gadget timer stays paused on the approach to a retried walking point`() {
        val h = Harness(List(40) { FrameState(atTarget = it >= 4) }, timer = 1)
        h.onLocate = { if (it == 1) throw RetryException("retry walking point") }
        h.readGadget = { ready }
        assertTrue(h.executor.execute(h.route).isSuccess)
        assertEquals(3, h.events.count { it == "padHold" })
        assertEquals(0, h.requests)
    }

    @Test fun `gadget timer keeps the last dispatch across route executors in the same batch`() {
        val states = MutableList(80) { FrameState(atTarget = it >= 3) }
        val h = Harness(states, timer = 60000)
        h.readGadget = { ready }
        assertTrue(h.executor.execute(h.route).isSuccess)
        assertEquals(1, h.requests)
        states.fill(FrameState())
        var moves = 0
        h.onLocate = { if (++moves == 3) h.nextFrame = FrameState(atTarget = true) }
        assertTrue(h.newExecutor().execute(h.route).isSuccess)
        assertEquals(4, moves)
        assertEquals(1, h.requests)
    }

    @Test fun `gadget timer checks current ground without waiting or releasing movement`() {
        val h = Harness(List(80) { FrameState(atTarget = it >= 6) }, timer = 250)
        val reads = mutableListOf<Long>()
        h.readGadget = {
            reads += h.nowMs()
            if (reads.size == 1) GadgetEvidence(equipped = true, ocr = "12") else ready
        }
        assertTrue(h.executor.execute(h.route).isSuccess)
        assertEquals(listOf(10200L, 10300L, 10600L), reads)
        assertEquals(2, h.requests)
        assertEquals(10600L, h.executor.lastGadgetAtMs)
        val tap = h.events.indexOf("tap:65:65")
        assertFalse("releaseAllAndWait" in h.events.subList(tap, h.events.lastIndexOf("padHold")))
    }

    @Test fun `gadget point owns approach and only actual dispatch delays next moving timer`() {
        for (accepted in listOf(false, true)) {
            val h = Harness(List(80) { FrameState(atTarget = it == 4 || it >= 12) }, timer = 2000, gadget = true, params = "0")
            val point = h.route.waypoints.single()
            val walk = point.copy(action = null, actionCode = null)
            val route = h.route.copy(waypoints = listOf(point, walk))
            h.readGadget = {
                if (accepted && h.requests == 1) h.advance(501)
                ready
            }
            if (!accepted) h.touch.receipt = DispatchReceipt.NOT_ACCEPTED
            h.touch.onTap = {
                if (h.requests == 1) h.touch.receipt = DispatchReceipt.ACCEPTED
            }
            assertTrue(h.executor.execute(route).isSuccess)
            assertEquals(4, h.events.takeWhile { it != "tap:65:65" }.count { it == "padHold" })
            assertEquals(if (accepted) 1 else 2, h.requests)
            assertEquals(if (accepted) 10500L else 10600L, h.executor.lastGadgetAtMs)
        }
    }

    @Test fun `gadget timer rejects stale or conflicting ground and rechecks focus after recognition`() {
        for (case in listOf("late", "cooking", "close", "focus", "stop", "capture", "permit")) {
            val h = Harness(List(40) {
                FrameState(atTarget = it >= 2, cooking = case == "cooking",
                    close = if (case == "close") 4 to 5 else null)
            }, timer = 100, review = case == "focus", eventOnly = true)
            h.readGadget = {
                when (case) {
                    "late" -> h.advance(501)
                    "focus" -> h.client = "other"
                    "stop" -> h.runtime.cancel()
                    "capture" -> h.capturing = false
                    "permit" -> h.touch.permitActive = false
                }
                ready
            }
            when (case) {
                "stop" -> assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
                "focus", "capture", "permit" -> assertTrue(h.executor.execute(h.route).abortBatch)
                else -> h.executor.execute(h.route)
            }
            assertEquals(case, 0, h.requests)
        }
    }

    @Test fun `gadget replay suppresses timer and rejected point but preserves distinct points and executions`() {
        val h = Harness(List(100) { FrameState(atTarget = it !in 4..5) }, gadget = true, params = "0", timer = 1)
        val point = h.route.waypoints.single()
        val walk = point.copy(action = null, actionCode = null)
        val route = h.route.copy(waypoints = listOf(walk, point, point))
        h.readGadget = { ready }
        h.touch.receipt = DispatchReceipt.NOT_ACCEPTED
        var retried = false
        h.touch.onRelease = {
            if (!retried && h.requests == 1) {
                retried = true
                throw RetryException("retry after rejected point")
            }
        }
        assertTrue(h.executor.execute(route).isSuccess)
        assertTrue(retried)
        assertEquals(2, h.events.count { it == "padHold" })
        assertEquals(2, h.requests)
        assertTrue(h.executor.execute(route).isSuccess)
        assertEquals(4, h.requests)
    }

    @Test fun `gadget timer lost receipt aborts batch before further movement even if cleanup fails`() {
        for (released in listOf(true, false)) {
            val h = Harness(List(40) { FrameState(atTarget = it >= 5) }, timer = 1)
            h.readGadget = { ready }
            h.touch.receipt = DispatchReceipt.UNKNOWN
            h.touch.revokeResult = released
            if (released) assertTrue(h.executor.execute(h.route).abortBatch)
            else assertThrows(TouchReleaseException::class.java) { h.executor.execute(h.route) }
            assertEquals(null, h.executor.lastGadgetAtMs)
            assertEquals(1, h.requests)
            assertTrue("revoke" in h.events)
            assertTrue(h.events.dropWhile { it != "revoke" }.drop(1).all { it == "releaseAllAndWait" })
        }
    }

    @Test fun `gadget timer reports unavailable evidence without probing or repeating every frame`() {
        for (case in listOf("未标定", "地面", "未知", "未装备")) {
            val motion = if (case == "地面") MotionStatus.Swim else MotionStatus.Ground
            val h = Harness(List(40) { FrameState(atTarget = it >= 5, motion = motion) }, timer = 100)
            if (case != "未标定") h.readGadget = {
                assertEquals(MotionStatus.Ground, motion)
                GadgetEvidence(emptySlot = case == "未装备")
            }
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(0, h.requests)
            assertEquals(h.logs.toString(), 1, h.logs.count { "小道具" in it && case in it })
        }
    }

    @Test fun `gadget stop or lost permit at pickup deadline prevents same frame pickup`() {
        for (case in listOf("stop", "permit", "receipt")) {
            val h = Harness(List(40) { FrameState(atTarget = it >= 5) }, timer = 100)
            h.readGadget = {
                if (h.nowMs() < 10400L) GadgetEvidence() else {
                    if (case == "stop") h.runtime.cancel()
                    if (case == "permit") h.touch.permitActive = false
                    ready
                }
            }
            h.touch.onTap = { if (h.requests > 0) h.touch.permitActive = false }
            if (case == "stop") assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
            else assertTrue(h.executor.execute(h.route).abortBatch)
            assertEquals(if (case == "receipt") 1 else 0, h.requests)
            assertEquals(h.events.toString(), 1, h.events.count { it == "tap:90:90" })
            assertTrue("revoke" in h.events)
        }
    }

    @Test fun `gadget rejected timer remains due without logging every frame`() {
        val h = Harness(List(40) { FrameState(atTarget = it >= 5) }, timer = 2000)
        h.readGadget = { ready }
        h.touch.receipt = DispatchReceipt.NOT_ACCEPTED
        assertTrue(h.executor.execute(h.route).isSuccess)
        assertEquals(4, h.requests)
        assertEquals(null, h.executor.lastGadgetAtMs)
        assertEquals(1, h.logs.count { "未派发" in it })
    }

    @Test fun `gadget uncalibrated never probes even with timer enabled`() {
        val h = Harness(List(80) { FrameState(atTarget = it >= 5) }, gadget = true, params = "not_wait", timer = 1)
        val result = h.executor.execute(h.route)
        assertTrue(h.logs.toString(), result.isSuccess)
        assertEquals(0, h.events.count { it == "tap:65:65" })
    }

    @Test fun `gadget requires unambiguous evidence and strict seconds`() {
        val equipped = GadgetEvidence(equipped = true)
        val ready = equipped.copy(available = true)
        assertEquals(GadgetState.Ready, ready.state())
        assertEquals(GadgetState.Unequipped, GadgetEvidence(emptySlot = true).state())
        for (invalid in listOf(GadgetEvidence(), equipped, GadgetEvidence(available = true),
            ready.copy(emptySlot = true), ready.copy(ocr = "5"), equipped.copy(emptySlot = true))) {
            assertEquals(GadgetState.Unknown, invalid.state())
        }
        for (text in listOf("", " ", "3秒", "2 3", "1.2.3", "-1", "+1", "1e1", "NaN", "Infinity", "1O", "100.1")) {
            assertEquals(text, GadgetState.Unknown, ready.copy(ocr = text).state())
            assertEquals(text, GadgetState.Unknown, equipped.copy(ocr = text).state())
        }
        assertEquals(GadgetState.Unknown, equipped.copy(ocr = "100.000000000000001").state())
        assertEquals(GadgetState.Cooling(100.0), equipped.copy(ocr = "100").state())
        assertEquals(GadgetState.Cooling(2.5), equipped.copy(ocr = "2,5").state())
        assertEquals(GadgetState.Cooling(0.1), equipped.copy(ocr = "0.1").state())
        assertEquals(GadgetState.Unknown, ready.copy(ocr = "0").state())
    }

    @Test fun `gadget ready point requests once and confirms new cooldown after release`() {
        for (param in listOf("not_wait", "0")) {
            val h = gadgetHarness(param)
            h.readGadget = {
                if (h.requests == 0) ready else {
                    assertEquals("releaseAllAndWait", h.events.last())
                    ready.copy(available = false, ocr = "3,5")
                }
            }
            h.touch.onTap = { if (h.events.last() == "tap:65:65") h.advance(30) }
            val result = h.executor.execute(h.route)
            assertTrue(h.logs.toString(), result.isSuccess)
            assertEquals(1, h.requests)
            assertTrue(h.logs.toString(), h.logs.any { "小道具生效已确认" in it })
        }
    }

    private val ready = GadgetEvidence(equipped = true, available = true)
    private fun gadgetHarness(param: String = "0") =
        Harness(List(80) { FrameState(atTarget = true) }, gadget = true, params = param)

    @Test fun `gadget waits for verified cooldown then uses only fresh ready`() {
        for (param in listOf("", "1.5", "1e300", "0", "not_wait", "0.5")) {
            val h = gadgetHarness(param)
            val times = mutableListOf<Long>()
            h.readGadget = {
                if (h.requests > 0) GadgetEvidence(equipped = true, ocr = "3") else {
                    times += h.nowMs()
                    when (times.size) {
                        1 -> GadgetEvidence(equipped = true, ocr = "1,0")
                        2 -> GadgetEvidence(equipped = true, ocr = "0.9")
                        else -> ready
                    }
                }
            }
            assertTrue(h.executor.execute(h.route).isSuccess)
            val wait = param in listOf("", "1.5", "1e300")
            assertEquals(param, if (wait) 1 else 0, h.requests)
            assertEquals(param, if (wait) listOf(0L, 100L, 1100L) else listOf(0L), times.map { it - times.first() })
        }
    }

    @Test fun `gadget compares capture arrivals with both displayed precisions and waits at most twice`() {
        fun checkReadings(expected: Int, vararg displays: String, latency: Long = 0) {
            val h = gadgetHarness("10")
            val readings = displays.iterator()
            h.readGadget = {
                when {
                    h.requests > 0 -> GadgetEvidence(equipped = true, ocr = "5")
                    readings.hasNext() -> GadgetEvidence(equipped = true, ocr = readings.next()).also {
                        if (!readings.hasNext()) h.advance(latency)
                    }
                    else -> ready
                }
            }
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(displays.toList().toString(), expected, h.requests)
        }
        checkReadings(0, "1.00", "0.80", latency = 100)
        checkReadings(1, "1.00", "0,90", latency = 200)
        checkReadings(1, "2", "0.8")
        checkReadings(0, "1.0", "0.80")
        checkReadings(0, "1.0", "0.9", latency = 501)
        checkReadings(1, "2", "1", "0.2", "0.1")
        checkReadings(0, "2", "1", "0.2", "0.1", "0.2", "0.1")
    }

    @Test fun `gadget handles dialogue and anomalies during cooldown without restarting budget`() {
        for (case in listOf("expired", "expiredLost", "dialogue", "close", "release", "air")) {
            val h = Harness(List(250) { FrameState(atTarget = true) }, gadget = true, params = "20")
            var start = 0L
            var reads = 0
            val close = FrameState(mainUi = false, close = 4 to 5)
            val dialogue = FrameState(mainUi = false, dialogue = true)
            h.readGadget = {
                when (++reads) {
                    1 -> {
                        start = h.nowMs()
                        GadgetEvidence(equipped = true, ocr = "15.0")
                    }
                    2 -> GadgetEvidence(equipped = true, ocr = "14.9")
                    3 -> ready
                    else -> GadgetEvidence(equipped = true, ocr = "5")
                }
            }
            h.onSleep = {
                if (reads == 2 && h.nowMs() - start >= 10000) {
                    if ("revoke" !in h.events) {
                        h.nextFrame = if (case == "close") close else dialogue
                        if (case == "release") h.touch.revokeResult = false
                    } else if (case == "expiredLost") h.nextFrame = FrameState(lost = true)
                    else if (case == "close" && "tap:4:5" !in h.events) h.nextFrame = close
                }
            }
            h.touch.onRevoke = {
                if ("reopen" !in h.events) assertTrue(h.nowMs() - start in 10000L..10100L)
                if (case.startsWith("expired")) h.advance(10000)
                if (case == "close") h.nextFrame = close
            }
            h.onLocate = {
                if ("revoke" in h.events && case == "air") h.nextFrame = FrameState(motion = MotionStatus.Fly)
            }
            if (case == "release") {
                assertThrows(TouchReleaseException::class.java) { h.executor.execute(h.route) }
                assertEquals(0, h.requests)
                assertFalse("reopen" in h.events)
                continue
            }
            val result = h.executor.execute(h.route)
            assertEquals(case, case == "expiredLost", result.abortBatch)
            assertEquals(case, case != "expiredLost", result.isSuccess)
            assertTrue(case, "revoke" in h.events)
            assertEquals(case, if (case in listOf("dialogue", "close")) 1 else 0, h.requests)
            if (case == "close") assertTrue("tap:4:5" in h.events)
            if (case.startsWith("expired")) assertEquals(2, reads)
            assertTrue(case, h.events.indexOfLast { it.startsWith("locate:") } > h.events.indexOf("reopen"))
        }
    }

    @Test fun `gadget revokes on stop disconnect or lost permit during wait and before dispatch`() {
        for (case in listOf("stop", "disconnect", "permit", "capture", "ready")) {
            val h = gadgetHarness("3")
            var reads = 0
            h.readGadget = {
                when (++reads) {
                    1 -> GadgetEvidence(equipped = true, ocr = "1.0")
                    2 -> GadgetEvidence(equipped = true, ocr = "0.9")
                    else -> ready.also { if (case == "ready") h.touch.permitActive = false }
                }
            }
            h.onSleep = {
                if (reads == 2) when (case) {
                    "stop" -> h.runtime.cancel()
                    "disconnect" -> h.stopReason = "断链"
                    "permit" -> h.touch.permitActive = false
                    "capture" -> h.capturing = false
                }
            }
            if (case == "stop" || case == "disconnect") {
                assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
            } else assertTrue(case, h.executor.execute(h.route).abortBatch)
            assertEquals(case, if (case == "ready") 3 else 2, reads)
            assertEquals(case, 0, h.requests)
            assertTrue(case, "revoke" in h.events)
            assertTrue(case, h.events.drop(h.events.indexOf("revoke") + 1).all { it == "releaseAllAndWait" })
        }
    }

    @Test fun `gadget rejects non decimal budgets and charges OCR to fractional deadline`() {
        for (param in listOf("1f", "0x1p2", "-1", "1e309", "NaN", "not_wait_more", "0.125", "0.126")) {
            val h = gadgetHarness(param)
            h.readGadget = {
                if (h.requests == 0) ready.also { h.advance(125) }
                else GadgetEvidence(equipped = true, ocr = "1")
            }
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(param, if (param == "0.126") 1 else 0, h.requests)
            if (!param.startsWith("0.")) assertTrue(param, h.logs.any { "参数无效" in it })
        }
    }

    @Test fun `gadget samples integer cooldown a full tick apart and requires a decrease`() {
        for (stuck in listOf(false, true)) {
            val h = Harness(List(120) { FrameState(atTarget = true) }, gadget = true, params = "10")
            var start = 0L
            h.readGadget = {
                if (start == 0L) start = h.nowMs()
                val elapsed = h.nowMs() - start
                when {
                    h.requests > 0 -> GadgetEvidence(equipped = true, ocr = "10")
                    elapsed < 1000 || stuck -> GadgetEvidence(equipped = true, ocr = "8")
                    elapsed < 8000 -> GadgetEvidence(equipped = true, ocr = "7")
                    else -> ready
                }
            }
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(if (stuck) 0 else 1, h.requests)
            if (!stuck) assertEquals(start + 8100, h.executor.lastGadgetAtMs)
        }
    }

    @Test fun `gadget zero needs fresh ready and cooldown never permits a retry`() {
        val zero = ready.copy(available = false, ocr = "0,0")
        val cooling = zero.copy(ocr = "0.1")
        for (next in listOf(ready, zero, cooling, GadgetEvidence(), GadgetEvidence(emptySlot = true))) {
            val h = gadgetHarness()
            var reads = 0
            h.readGadget = {
                if (h.requests > 0) h.advance(100)
                if (++reads == 1) zero else next
            }
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(next.toString(), if (next == ready) 1 else 0, h.requests)
        }
        for (param in listOf("0", "not_wait", "", "20", "not_wait_extra", "-1", "NaN", "Infinity")) {
            val h = gadgetHarness(param)
            h.readGadget = { if (param in listOf("0", "not_wait", "", "20")) cooling else ready }
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(param, 0, h.requests)
        }
    }

    @Test fun `gadget both entries carry the original frame limit and exclusive point deadline`() {
        for ((param, limit) in listOf("0" to 10600L, "0.25" to 10349L, null to 10700L)) {
            val h = if (param == null) Harness(List(80) { FrameState(atTarget = it >= 6) }, timer = 2000)
                else gadgetHarness(param)
            h.readGadget = {
                if (h.requests == 0) ready.also { h.advance(50) }
                else GadgetEvidence(equipped = true, ocr = "2")
            }
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(1, h.requests)
            assertEquals(limit, h.touch.validThrough)
        }
    }

    @Test fun `gadget accepted without dispatch time aborts and releases`() {
        val h = gadgetHarness()
        h.readGadget = { ready }
        h.touch.omitTime = true
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertEquals(null, h.executor.lastGadgetAtMs)
        assertTrue("revoke" in h.events)
    }

    @Test fun `gadget delayed receipt cannot extend effect observation`() {
        val h = gadgetHarness()
        var dispatched = 0L
        h.readGadget = {
            if (h.requests == 0) ready else GadgetEvidence(equipped = true, ocr = "2")
        }
        h.touch.onTap = {
            if (h.requests == 1 && dispatched == 0L) {
                dispatched = h.nowMs()
                h.advance(501)
            }
        }
        assertTrue(h.executor.execute(h.route).isSuccess)
        assertEquals(dispatched, h.executor.lastGadgetAtMs)
        assertTrue(h.logs.any { "生效未确认" in it })
    }

    @Test fun `gadget observes delayed effect only within 500 ms of dispatch including receipt and release`() {
        for (elapsed in listOf(500L, 501L)) {
            val h = gadgetHarness()
            var dispatched = 0L
            h.touch.onTap = {
                if (h.requests == 1 && dispatched == 0L) {
                    dispatched = h.nowMs()
                    h.advance(100)
                    h.touch.onRelease = { h.advance(100); h.touch.onRelease = {} }
                }
            }
            var observations = 0
            h.readGadget = {
                if (h.requests == 0 || ++observations == 1) ready else {
                    h.advance(elapsed - 200)
                    GadgetEvidence(equipped = true, ocr = "2")
                }
            }
            assertTrue(h.executor.execute(h.route).isSuccess)
            assertEquals(dispatched, h.executor.lastGadgetAtMs)
            assertEquals(1, h.requests)
            val expected = if (elapsed == 500L) "生效已确认" else "生效未确认"
            assertTrue(h.logs.toString(), h.logs.any { expected in it })
        }
    }

    @Test fun `gadget missing receipt aborts and revokes even when submission throws`() {
        for (throws in listOf(false, true)) {
            val h = gadgetHarness()
            h.readGadget = { ready }
            h.touch.receipt = null
            h.touch.deny = "tap:65:65"
            h.touch.onTap = { if (throws && h.requests > 0) error("lost receipt") }
            val result = h.executor.execute(h.route)
            assertTrue(result.abortBatch)
            assertEquals(null, h.executor.lastGadgetAtMs)
            assertEquals(1, h.requests)
            val revoked = h.events.indexOf("revoke")
            assertTrue(revoked > h.events.indexOf("tap:65:65"))
            assertTrue(h.events.drop(revoked + 1).all { it == "releaseAllAndWait" })
        }
    }

    @Test fun `gadget explicit rejection never timestamps or retries and lost permit aborts`() {
        for (lost in listOf(false, true)) {
            val h = gadgetHarness()
            h.readGadget = { ready }
            h.touch.receipt = DispatchReceipt.NOT_ACCEPTED
            h.touch.onTap = { if (h.requests > 0) h.touch.permitActive = !lost }
            var retried = false
            h.touch.onRelease = {
                if (h.requests > 0 && !lost && !retried) {
                    retried = true
                    throw RetryException("retry segment")
                }
            }
            val result = h.executor.execute(h.route)
            assertEquals(lost, result.abortBatch)
            assertEquals(!lost, result.isSuccess)
            assertEquals(!lost, retried)
            assertEquals(1, h.requests)
            assertEquals(null, h.executor.lastGadgetAtMs)
            assertEquals(lost, "revoke" in h.events)
        }
    }

    @Test fun `gadget zero confirmation rejects stale unsafe and cross session frames`() {
        for (frame in listOf(FrameState(session = 2), FrameState(sequence = 1), FrameState(arrival = 1),
            FrameState(bigMap = true), FrameState(mainUi = false), FrameState(close = 4 to 5),
            FrameState(cooking = true), FrameState(motion = MotionStatus.Swim),
            FrameState(motion = MotionStatus.Unknown), FrameState(dialogue = true))) {
            val h = gadgetHarness()
            var first = true
            h.readGadget = {
                if (first) {
                    first = false
                    h.nextFrame = frame
                    GadgetEvidence(equipped = true, ocr = "0")
                } else error("invalid confirmation frame reached OCR: $frame")
            }
            val result = h.executor.execute(h.route)
            if (frame.session == 2L || frame.sequence == 1L) assertTrue(result.abortBatch)
            assertFalse(first)
            assertEquals(frame.toString(), 0, h.requests)
        }
    }

    @Test fun `gadget checks stop permit and elapsed time after OCR before tapping`() {
        for (case in listOf("stop", "permit", "late", "disconnect", "capture")) {
            val h = gadgetHarness()
            h.readGadget = {
                when (case) {
                    "stop" -> h.runtime.cancel()
                    "permit" -> h.touch.permitActive = false
                    "late" -> h.advance(501)
                    "disconnect" -> h.stopReason = "断链"
                    "capture" -> h.capturing = false
                }
                ready
            }
            when (case) {
                "stop", "disconnect" -> assertThrows(CancellationException::class.java) { h.executor.execute(h.route) }
                "late" -> assertTrue(h.executor.execute(h.route).isSuccess)
                else -> assertTrue(h.executor.execute(h.route).abortBatch)
            }
            assertEquals(case, 0, h.requests)
            assertEquals(case != "late", "revoke" in h.events)
        }
    }

    @Test fun `gadget unconfirmed release stops before observation or other business input`() {
        val h = gadgetHarness()
        h.readGadget = { assertEquals(0, h.requests); ready }
        h.touch.onTap = { if (h.requests > 0) h.touch.releaseResult = false }
        assertThrows(TouchReleaseException::class.java) { h.executor.execute(h.route) }
        assertTrue(h.executor.lastGadgetAtMs != null)
        assertEquals(1, h.requests)
        assertTrue(h.events.drop(h.events.indexOf("tap:65:65") + 1).all { it == "releaseAllAndWait" })
    }

    @Test fun `gadget legacy queue success alone cannot establish dispatch`() {
        val h = gadgetHarness()
        h.readGadget = { ready }
        h.touch.receipt = null
        assertTrue(h.executor.execute(h.route).abortBatch)
        assertEquals(1, h.requests)
        assertEquals(null, h.executor.lastGadgetAtMs)
        assertTrue("revoke" in h.events)
    }

    private fun groundReviewHarness() = Harness(List(15) { FrameState(atTarget = it >= 3) }, review = true)

    private data class FrameState(
        val sequence: Long? = null,
        val session: Long = 1,
        val arrival: Long? = null,
        val lost: Boolean = false,
        val motion: MotionStatus = MotionStatus.Ground,
        val second: MotionStatus? = null,
        val transition: Boolean = false,
        val bigMap: Boolean = false,
        val region: Boolean = false,
        val mapClose: Pair<Int, Int>? = null,
        val close: Pair<Int, Int>? = null,
        val kind: AnomalyCloseKind = AnomalyCloseKind.Close,
        val cooking: Boolean = false,
        val dialogue: Boolean = false,
        val option: Pair<Int, Int>? = null,
        val mainUi: Boolean = true,
        val atTarget: Boolean = false,
        val distance: Float = 100f,
    )

    private class ScriptedFrames(private val states: List<FrameState>, val arrival: () -> Long) : PathingFrameSource {
        private var consumed = 0
        private val byWidth = HashMap<Int, FrameState>()

        var nextFrame: FrameState? = null
        var capturing = true
        override fun isCapturing(): Boolean = capturing

        override fun acquireNewer(afterSequence: Long, timeoutMs: Long): CapturedBgrFrame? {
            if (consumed >= states.size) return null
            val width = consumed + 1
            consumed++
            val state = nextFrame ?: states[width - 1]
            nextFrame = null
            byWidth[width] = state
            return CapturedBgrFrame(width, 1, Mat(1, width, CvType.CV_8UC3),
                state.sequence ?: width.toLong(), state.session, state.arrival ?: arrival())
        }

        fun state(frame: Mat): FrameState = byWidth[frame.cols()]
            ?: error("unknown scripted frame width ${frame.cols()}")
    }

    private class ScriptVision(private val frames: ScriptedFrames) : PathingVision {
        var readGadget: (() -> GadgetEvidence)? = null
        override val gadgetAvailable get() = readGadget != null
        override fun gadgetEvidence(frame: Mat) = checkNotNull(readGadget).invoke()
        override var motionAvailable = true
        var onMotion: (Int) -> Unit = {}
        override fun motionEvidence(frame: Mat): MotionEvidence {
            onMotion(frame.cols())
            val state = frames.state(frame)
            return MotionEvidence(setOfNotNull(state.motion.takeUnless { it == MotionStatus.Unknown }, state.second),
                state.transition)
        }
        override fun isInMainUi(frame: Mat): Boolean = frames.state(frame).mainUi
        override fun isInBigMap(frame: Mat): Boolean = frames.state(frame).bigMap
        override fun calibratedCloseControl(frame: Mat) = frames.state(frame).close?.let {
            AnomalyCloseTarget(frames.state(frame).kind, it.first, it.second, 0.95)
        }
        override fun isCookingPage(frame: Mat) = frames.state(frame).cooking
        override fun inDialogue(frame: Mat): Boolean = frames.state(frame).dialogue
        override fun lastDialogueOption(frame: Mat): Pair<Int, Int>? = frames.state(frame).option
        override fun zhongliSkillVisible(frame: Mat): Boolean = false
    }

    private class RecordingTouchClient(private val events: MutableList<String>, val nowMs: () -> Long) : TouchClient {
        var deny: String? = null
        var receipt: DispatchReceipt? = DispatchReceipt.ACCEPTED
        override var permitActive = true
        var validThrough: Long? = null
        var omitTime = false
        override fun tapReceipt(x: Int, y: Int, durationMs: Long, gadget: GadgetTap?): DispatchReceipt {
            val explicit = receipt ?: return super.tapReceipt(x, y, durationMs, gadget)
            validThrough = gadget?.validThroughMs
            if (!omitTime && explicit == DispatchReceipt.ACCEPTED) gadget?.dispatchedAtMs = nowMs()
            tap(x, y, durationMs)
            return explicit
        }
        var tapResult = true
        var onRevoke = {}
        var revokeResult = true
        var releaseResult = true
        var reopenResult = true

        override fun padHold(x: Int, y: Int): Boolean = record("padHold")
        override fun padRelease(): Boolean = record("padRelease")
        override fun buttonDown(id: String, x: Int, y: Int): Boolean = record("buttonDown:$id")
        override fun buttonUp(id: String): Boolean = record("buttonUp:$id")
        var onTap = {}
        override fun tap(x: Int, y: Int, durationMs: Long): Boolean = record("tap:$x:$y", tapResult).also { onTap() }
        override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = record("swipe")
        override fun dragBegin(x: Int, y: Int): Boolean = record("dragBegin")
        override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean = record("dragStep")
        override fun dragEnd(): Boolean = record("dragEnd")
        override fun releaseAll(): Boolean = record("releaseAll")
        var onRelease = {}
        override fun releaseAllAndWait(timeoutMs: Long): Boolean =
            record("releaseAllAndWait", releaseResult).also { onRelease() }
        override fun revokePermitAndRelease(timeoutMs: Long): Boolean {
            events += "revoke"
            onRevoke()
            if (!revokeResult) return false
            return releaseAllAndWait(timeoutMs)
        }
        var reopenDeadline: Long? = null
        override fun reopenPermit(deadlineElapsedMs: Long?): Boolean {
            reopenDeadline = deadlineElapsedMs
            return record("reopen", reopenResult)
        }

        private fun record(name: String, ok: Boolean = true): Boolean {
            events += name
            return ok && name != deny
        }
    }

    private class Harness(
        states: List<FrameState>,
        overrideVision: PathingVision? = null,
        review: Boolean = false,
        eventOnly: Boolean = false,
        unknownAt: Int = 2,
        mode: MoveMode = MoveMode.Walk,
        guardian: String? = null,
        walker: String? = null,
        mapRecognition: Boolean = false,
        gadget: Boolean = false,
        timer: Int = 0,
        stopFlying: Boolean = false,
        params: String? = null,
    ) {
        val logs = ArrayList<String>()
        val events = ArrayList<String>()
        private val frames = ScriptedFrames(states) {
            if ("revoke" in events) advance(1)
            nowNs / 1_000_000
        }
        private val scripted = ScriptVision(frames)
        var nextFrame by frames::nextFrame
        var capturing by frames::capturing
        var readGadget by scripted::readGadget
        val requests get() = events.count { it == "tap:65:65" }
        var motionAvailable by scripted::motionAvailable
        var onMotion by scripted::onMotion
        private val vision = overrideVision ?: scripted
        val touch = RecordingTouchClient(events, ::nowMs)
        private var nowNs = 10_000L * 1_000_000L
        fun nowMs() = nowNs / 1_000_000L
        var connection = "connection"
        var client = "com.miHoYo.Yuanshen"
        var onMapControl = {}
        var stopReason: String? = null
        var onForeground = {}
        var onSleep = {}
        var onLocate: (Int) -> Unit = {}
        fun advance(ms: Long) { nowNs += ms * 1_000_000L }
        val runtime = PathingRuntime(
            frames = frames,
            sleep = { ms -> advance(ms); onSleep() },
            nanoTime = { nowNs },
            stopCheck = { stopReason },
            review = if (!review) null else ForegroundReview("com.miHoYo.Yuanshen", "connection", { nowNs / 1_000_000 }) {
                onForeground()
                val unknown = !eventOnly && events.count { it == "padHold" } >= unknownAt && "revoke" !in events
                ForegroundState(
                    if (unknown) ForegroundStatus.UNKNOWN else ForegroundStatus.FOREGROUND,
                    ForegroundReason.SYSTEM_OBSTRUCTION, "test", nowNs / 1_000_000,
                    connection, client,
                )
            },
        )
        private val layout = PathingLayout(
            referenceSize = IntSize(100, 100),
            miniMap = null,
            joystick = JoystickLayout(50, 50, 10),
            buttons = GameButton.entries.associateWith {
                when {
                    (mode == MoveMode.Fly || stopFlying) && it == GameButton.Attack -> ControlPoint(70, 70)
                    it == GameButton.Gadget -> ControlPoint(65, 65)
                    it == GameButton.Skill -> ControlPoint(75, 75)
                    else -> ControlPoint(80, 80)
                }
            },
            pickup = ControlPoint(90, 90),
        )
        private val input = GameInput(layout, 100, 100, touch)
        private val map = TeyvatTemplateMatchMap(FileMapAssetSource(File(".")))
        private val waypoint = Waypoint(
            gameX = 0.0,
            gameY = 0.0,
            kind = WaypointKind.Path,
            moveMode = mode,
            action = if (gadget) PathAction.UseGadget else if (stopFlying) PathAction.StopFlying else null,
            actionCode = if (gadget) "use_gadget" else if (stopFlying) "stop_flying" else null,
            actionParams = params,
            misidentification = if (mapRecognition) Misidentification(handlingMode = "mapRecognition")
                else Misidentification(),
        )
        val route = PathingRoute("yield", "Teyvat", null, null, listOf(waypoint))
        private var firstSnapshot = true
        val newExecutor = fun() = PathExecutor(
            party = if (guardian == null && walker == null) null else PathingParty(runtime, input, PartyRecognizer {
                val names = if (firstSnapshot) listOf("七七", "乙", "丙") else listOf("甲", "乙", "丙")
                firstSnapshot = false
                PartySnapshot(names.mapIndexed { index, name ->
                    VisibleAvatar(PartyAvatar(name, name, "Cryo", false, true, 10.0, 0.0),
                        IntRect(10, index * 20, 10, 10), 1f)
                })
            }, PathingSettings(mainAvatars = listOfNotNull(walker), guardianShortAvatars = listOfNotNull(guardian)),
                vision, {}, { nowNs / 1_000_000L }),
            runtime = runtime,
            input = input,
            locator = MiniMapLocator(MiniMapLayout(IntSize(100, 100), IntRect(50, 100, 100, 100))),
            settings = PathingSettings(useGadgetIntervalMs = timer),
            vision = vision,
            teleport = if (!mapRecognition) UnimplementedTeleport else object : PathingTeleport by MapTeleport(
                runtime, input, null, 100, 100, emptyList(),
                object : BigMapUi {
                    override fun isOpen(frame: Mat) = frames.state(frame).bigMap
                    override fun isRegionPanelOpen(frame: Mat) = frames.state(frame).region
                    override fun mapCloseButton(frame: Mat) = frames.state(frame).mapClose.also { onMapControl() }
                    override fun isWorldUi(frame: Mat) = frames.state(frame).mainUi && !isOpen(frame)
                }, log = {},
            ) {
                override fun positionFromBigMap(mapName: String): Point2f? = null
            },
            log = { logs += it },
            nowMs = { nowNs / 1_000_000L },
            map = map,
            positionProbe = { frame, track ->
                events += "locate:${frame.bgr.cols()}"
                onLocate(frame.bgr.cols())
                val state = frames.state(frame.bgr)
                if (state.lost) Point2f.DEFAULT else if (state.atTarget) {
                    Point2f(track.imageX.toFloat(), track.imageY.toFloat())
                } else {
                    Point2f(track.imageX.toFloat() - state.distance, track.imageY.toFloat())
                }
            },
        )
        val executor = newExecutor()
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            PathingTestData.ensureOpenCv()
        }
    }
}
