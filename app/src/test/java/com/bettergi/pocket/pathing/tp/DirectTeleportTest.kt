package com.bettergi.pocket.pathing.tp

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.pathing.PathingLayout
import com.bettergi.pocket.pathing.PathingTestData
import com.bettergi.pocket.pathing.common.Point2f
import com.bettergi.pocket.pathing.executor.*
import com.bettergi.pocket.pathing.input.GameInput
import com.bettergi.pocket.pathing.input.TouchClient
import com.bettergi.pocket.pathing.map.*
import com.bettergi.pocket.pathing.minimap.MiniMapLayout
import com.bettergi.pocket.pathing.minimap.MiniMapLocator
import com.bettergi.pocket.pathing.model.*
import com.bettergi.pocket.pathing.settings.PathingSettings
import com.bettergi.pocket.pathing.vision.PathingVision
import com.bettergi.pocket.pathing.vision.UnavailablePathingVision
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.IntSize
import org.junit.Assert.*
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import java.io.File

class DirectTeleportTest : PathingFrameSource, BigMapUi, TouchClient {
    private val point = Waypoint(960.0, 544.0, WaypointKind.Teleport, MoveMode.Walk,
        null, null, null, Misidentification())
    private val taps = mutableListOf<Pair<Int, Int>>()
    private val writes = mutableListOf<Point2f>()
    private var ms = 10000L
    private var sequence = 0L
    private var stopReason: String? = null
    private val runtime = PathingRuntime(this, { ms += it }, { ms * 1000000 }) { stopReason }
    private val target = TpPoint(1, "waypoint", "蒙德城", "", 960.0, 544.0)
    private val button = 1700 to 950
    private val click = 960 to 544
    private val miniMap = 50 to 50

    @Test fun timeoutStopsBeforeNextSegment() {
        val result = execute(point, point)
        assertFalse(result.isSuccess)
        assertEquals(listOf(miniMap, click, button), taps)
        assertTrue(writes.isEmpty())
    }

    private var viewLeft = 0

    @Test fun staleMapProjectionCannotTapOutsideScreen() {
        viewLeft = 125
        assertFalse(execute(point).isSuccess)
        assertEquals(listOf(miniMap), taps)
        assertTrue(writes.isEmpty())
    }

    private var failedTap = 0

    @Test fun rejectedTapEndsRouteAtThatRequest() {
        for (index in 2..3) {
            taps.clear()
            failedTap = index
            val result = execute(point, point)
            assertFalse(result.isSuccess)
            assertTrue(result.errorMessage.orEmpty().contains("点击"))
            assertEquals(listOf(miniMap, click, button).take(index), taps)
            assertTrue(writes.isEmpty())
        }
    }

    private enum class Page { Map, Loading, World, Both }
    private var page = Page.World
    private var loading = emptyList<Page>()
    private var poll = 0
    private var duplicateAt = -1
    private var disconnectAt = -1

    @Test fun twoFreshWorldFramesDirectlyAfterMapConfirmArrival() {
        loading = listOf(Page.World, Page.World)
        val result = execute(point)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(2, poll)
        assertEquals(listOf(Point2f(960f, 544f)), writes)
    }

    @Test fun onlyDistinctWorldFramesAfterLeavingMapConfirmArrival() {
        loading = listOf(Page.Loading, Page.World, Page.World, Page.Both, Page.World,
            Page.Loading, Page.World, Page.World)
        duplicateAt = 3
        val result = execute(point)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(8, poll)
        assertEquals(listOf(Point2f(960f, 544f)), writes)
    }

    @Test fun captureSessionChangeAbortsWithoutWritingPosition() {
        loading = listOf(Page.Loading, Page.World, Page.World)
        disconnectAt = 3
        val result = execute(point, point)
        assertTrue(result.abortBatch)
        assertEquals(listOf(miniMap, click, button), taps)
        assertTrue(writes.isEmpty())
    }

    private val upper = TeleportRow("璃月港", 800, 140, "domain")
    private val lower = TeleportRow("蒙德城", 820, 250, "waypoint")
    private var showList = false
    private var stable = false
    private var scans = 0
    override fun teleportRows(frame: Mat): List<TeleportRow> {
        check(showList && page == Page.Map)
        scans++
        onScan()
        return listOf(lower, upper)
    }

    override fun isTeleportRowStable(previous: TeleportRow, current: TeleportRow, elapsedMs: Long) =
        if (stable) previous == current && elapsedMs > 0
        else super.isTeleportRowStable(previous, current, elapsedMs)

    @Test fun verifiedRowStillNeedsPanelAndConfirmedArrival() {
        showList = true
        stable = true
        loading = listOf(Page.Loading, Page.World, Page.World)
        val result = execute(point)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(2, scans)
        assertEquals(listOf(miniMap, click, 820 to 250, button), taps)
        assertEquals(listOf(Point2f(960f, 544f)), writes)
    }

    @Test fun unverifiedListTimesOutWithoutTappingOrStartingNextSegment() {
        showList = true
        val result = execute(point, point)
        assertFalse(result.isSuccess)
        assertTrue(scans >= 2)
        assertEquals(listOf(miniMap, click), taps)
        assertTrue(writes.isEmpty())
    }

    private var onScan: () -> Unit = {}

    @Test fun forcedListUsesTopRowAndCannotSkipPanelIdentityForNormalTargets() {
        showList = true
        stable = true
        loading = listOf(Page.World, Page.World)
        assertTrue(execute(point.copy(action = PathAction.ForceTp, actionCode = "force_tp")).isSuccess)
        assertEquals(listOf(miniMap, click, 800 to 140, button), taps)
        taps.clear()
        writes.clear()
        identity = TeleportIdentity("璃月港")
        assertFalse(execute(point).isSuccess)
        assertEquals(listOf(miniMap, click, 820 to 250), taps)
        assertTrue(writes.isEmpty())
    }

    @Test fun rejectedRowTapAbortsBeforePanel() {
        showList = true
        stable = true
        failedTap = 3
        assertFalse(execute(point, point).isSuccess)
        assertEquals(listOf(miniMap, click, 820 to 250), taps)
        assertTrue(writes.isEmpty())
    }

    @Test fun revokedPermitDuringRescanPreventsRowTap() {
        showList = true
        stable = true
        onScan = { if (scans == 2) stopReason = "许可失效" }
        assertThrows(java.util.concurrent.CancellationException::class.java) { execute(point) }
        assertEquals(listOf(miniMap, click), taps)
        assertTrue(writes.isEmpty())
    }

    @Test fun releaseFailureDuringRescanPreventsRowTap() {
        showList = true
        stable = true
        onScan = { releaseConfirmed = false }
        assertThrows(com.bettergi.pocket.pathing.input.TouchReleaseException::class.java) { execute(point) }
        assertEquals(listOf(miniMap, click), taps)
        assertTrue(writes.isEmpty())
    }

    @Test fun disconnectBeforeRescanPreventsRowTap() {
        showList = true
        stable = true
        onScan = { changeSessionAt = sequence + 1 }
        assertTrue(execute(point).abortBatch)
        assertEquals(listOf(miniMap, click), taps)
        assertTrue(writes.isEmpty())
    }

    @Test fun leavingMapBeforeRescanCannotUseOldList() {
        showList = true
        stable = true
        onScan = { page = Page.Loading }
        assertFalse(execute(point).isSuccess)
        assertEquals(1, scans)
        assertEquals(listOf(miniMap, click), taps)
        assertTrue(writes.isEmpty())
    }

    @Test fun rowAndPanelWithoutLoadingCannotWritePosition() {
        showList = true
        stable = true
        assertFalse(execute(point, point).isSuccess)
        assertEquals(listOf(miniMap, click, 820 to 250, button), taps)
        assertTrue(writes.isEmpty())
    }

    private var onPanel: () -> Unit = {}

    @Test fun cancellationDuringRecognitionPreventsFinalTap() =
        assertPanelStop { runtime.cancel() }

    @Test fun revokedPermitDuringRecognitionPreventsFinalTap() =
        assertPanelStop { stopReason = "许可失效" }

    private fun assertPanelStop(stop: () -> Unit) {
        onPanel = stop
        assertThrows(java.util.concurrent.CancellationException::class.java) { execute(point, point) }
        assertEquals(listOf(miniMap, click), taps)
        assertTrue(writes.isEmpty())
    }

    private var identity: TeleportIdentity? = null
    override fun teleportIdentity(frame: Mat) = identity

    @Test fun conflictingPanelStopsBeforeFinalRequest() {
        for (conflict in listOf(TeleportIdentity(name = "璃月港"), TeleportIdentity(type = "domain"))) {
            identity = conflict
            taps.clear()
            assertFalse(execute(point, point).isSuccess)
            assertEquals(listOf(miniMap, click), taps)
            assertTrue(writes.isEmpty())
        }
    }

    @Test fun forcedCoordinatesIgnorePlaceholderAndReturnExactLocation() {
        identity = TeleportIdentity("璃月港", "domain")
        loading = listOf(Page.Loading, Page.World, Page.World)
        val result = execute(point.copy(gameX = 962.0, action = PathAction.ForceTp, actionCode = "force_tp"))
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(listOf(miniMap, 962 to 544, button), taps)
        assertEquals(listOf(Point2f(962f, 544f)), writes)
    }

    private var changeSessionAt = Long.MAX_VALUE

    @Test fun disconnectWhileReadingZoomStopsRoute() = assertPreparationAbort(4)
    @Test fun disconnectWhileLocatingMapStopsRoute() = assertPreparationAbort(5)
    @Test fun disconnectBeforeCoordinateTapStopsRoute() = assertPreparationAbort(6)

    private fun assertPreparationAbort(at: Long) {
        changeSessionAt = at
        val result = execute(point, point)
        assertTrue(result.errorMessage, result.abortBatch)
        assertEquals(listOf(miniMap), taps)
        assertTrue(writes.isEmpty())
    }

    @Test fun unexpectedMapAfterArrivalStopsBeforeRetryOrNextSegment() {
        loading = listOf(Page.Loading, Page.World, Page.World, Page.Map)
        val result = execute(point, point.copy(kind = WaypointKind.Path, gameX = 1060.0), point)
        assertTrue(result.errorMessage, result.abortBatch)
        assertEquals(listOf(miniMap, click, button), taps)
        assertEquals(listOf(Point2f(960f, 544f)), writes)
    }

    @Test fun walkingTimeoutAfterConfirmedArrivalCanRepeatTeleport() {
        loading = listOf(Page.Loading, Page.World, Page.World)
        identity = TeleportIdentity("蒙德·城", "waypoint")
        val result = execute(point, point.copy(kind = WaypointKind.Path, gameX = 1060.0))
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(listOf(miniMap, click, button, miniMap, click, button), taps)
        assertEquals(List(2) { Point2f(960f, 544f) }, writes)
    }

    private fun execute(vararg points: Waypoint): PathingResult {
        PathingTestData.ensureOpenCv()
        page = Page.World
        val size = IntSize(1920, 1080)
        val input = GameInput(PathingLayout(size, null), 1920, 1080, this)
        val map = object : SceneMap by TeyvatTemplateMatchMap(FileMapAssetSource(File("."))) {
            override fun getBigMapPosition(greyBigMapMat: Mat) = Point2f(120f, 68f)
            override fun getBigMapRect(greyBigMapMat: Mat) = Rect(viewLeft, 0, 240, 135)
            override fun convertImageCoordinatesToGenshinMapCoordinates(imageCoordinates: Point2f) = imageCoordinates
            override fun convertGenshinMapCoordinatesToImageCoordinates(genshinMapCoordinates: Point2f?) =
                requireNotNull(genshinMapCoordinates)
        }
        val teleport = MapTeleport(runtime, input, MiniMapLocator(MiniMapLayout(size, IntRect(0, 0, 100, 100))),
            1920, 1080, listOf(target, target.copy(id = 2, x = 1200.0)), this, log = {}, sceneMap = map)
        // 定位由 positionProbe 提供，裁剪区置于帧外以跳过未标定的视角转动。
        val routeVision = object : PathingVision by UnavailablePathingVision {
            override fun isInMainUi(frame: Mat) = page == Page.World || page == Page.Both
            override fun isInBigMap(frame: Mat) = page == Page.Map || page == Page.Both
        }
        return PathExecutor(runtime, input, MiniMapLocator(MiniMapLayout(size, IntRect(-500, 0, 100, 100))),
            PathingSettings(), routeVision, teleport, {}, nowMs = { ms }, map = map,
            positionProbe = { _, waypoint ->
                if (writes.size == 1) {
                    ms += 240001
                    Point2f(960f, 544f)
                } else Point2f(waypoint.imageX.toFloat(), waypoint.imageY.toFloat())
            },
            setTeleportPosition = { x, y -> writes += Point2f(x, y) })
            .execute(PathingRoute("direct", "Teyvat", null, null, points.toList()))
    }

    override fun isCapturing() = true
    override fun acquireNewer(afterSequence: Long, timeoutMs: Long): CapturedBgrFrame {
        if (taps.lastOrNull() == button) {
            page = loading.getOrNull(poll) ?: loading.lastOrNull() ?: Page.Map
            poll++
        }
        if (poll != duplicateAt) sequence++
        return CapturedBgrFrame(8, 8, Mat(8, 8, CvType.CV_8UC3), sequence,
            if (sequence >= changeSessionAt || poll == disconnectAt) 8L else 7L, ms)
    }

    override fun isOpen(frame: Mat) = page == Page.Map || page == Page.Both
    override fun isWorldUi(frame: Mat) = page == Page.World || page == Page.Both
    override fun mapCloseButton(frame: Mat) = null
    override fun zoomLevel(frame: Mat) = 2.0
    override fun observedIcons(frame: Mat) = listOf(MapIcon(960.0, 544.0, setOf("waypoint")))
    override fun teleportButton(frame: Mat): Pair<Int, Int>? {
        if (showList && taps.last() == click) return null
        onPanel()
        return button
    }

    override fun tap(x: Int, y: Int, durationMs: Long): Boolean {
        taps += x to y
        poll = 0
        if (x to y == miniMap) page = Page.Map
        return taps.size != failedTap
    }
    private var releaseConfirmed = true
    override fun releaseAll() = releaseConfirmed || taps.isEmpty()

    @Test fun unconfirmedReleasePreventsFinalRequest() {
        releaseConfirmed = false
        assertThrows(com.bettergi.pocket.pathing.input.TouchReleaseException::class.java) { execute(point, point) }
        assertEquals(listOf(miniMap, click), taps)
        assertTrue(writes.isEmpty())
    }
    override fun padHold(x: Int, y: Int) = error("unexpected hold")
    override fun padRelease() = true
    override fun buttonDown(id: String, x: Int, y: Int) = error("unexpected button")
    override fun buttonUp(id: String) = true
    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = error("unexpected swipe")
    override fun dragBegin(x: Int, y: Int) = error("unexpected drag")
    override fun dragStep(x: Int, y: Int, durationMs: Long) = error("unexpected drag")
    override fun dragEnd() = true
}
