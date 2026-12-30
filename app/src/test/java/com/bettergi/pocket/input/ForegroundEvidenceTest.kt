package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureSessionInfo
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundEvidenceTest {
    private var now = 1_000L
    private val authority = ForegroundEvidenceAuthority(
        selfPackage = "com.bettergi.pocket",
        nowElapsedMs = { now },
        windowEvidenceTtlMs = 1_500L,
    )

    private fun gameWindow(
        packageName: String? = OFFICIAL,
        bounds: IntRect = FULL_SCREEN,
        visible: Boolean? = true,
        active: Boolean? = true,
        focused: Boolean? = true,
        kind: WindowKind = WindowKind.APPLICATION,
        display: IntSize = DISPLAY,
    ) = WindowEvidence(
        packageName = packageName,
        kind = kind,
        bounds = bounds,
        visible = visible,
        active = active,
        focused = focused,
    )

    @Test
    fun `connection starts unknown and exact fullscreen game becomes foreground`() {
        authority.connect("conn-1")
        val initial = authority.snapshot()
        assertEquals(ForegroundStatus.UNKNOWN, initial.status)
        assertEquals(ForegroundReason.WAITING_WINDOW_EVIDENCE, initial.reasonCode)
        assertEquals("conn-1", initial.connectionId)
        assertEquals(1_000L, initial.observedAtElapsedMs)

        now = 1_100L
        val state = authority.observeWindows(
            displaySize = DISPLAY,
            windows = listOf(gameWindow()),
        )
        assertEquals(ForegroundStatus.FOREGROUND, state.status)
        assertEquals(ForegroundReason.TRUSTED_GAME, state.reasonCode)
        assertEquals(OFFICIAL, state.packageName)
        assertEquals("conn-1", state.connectionId)
        assertEquals(1_100L, state.observedAtElapsedMs)
    }

    @Test
    fun `own non-focused overlay does not leave game foreground`() {
        authority.connect("conn-1")
        authority.observeWindows(DISPLAY, listOf(gameWindow()))

        now = 1_200L
        val withOverlay = authority.observeWindows(
            DISPLAY,
            listOf(
                gameWindow(
                    packageName = "com.bettergi.pocket",
                    bounds = IntRect(10, 20, 120, 120),
                    active = false,
                    focused = false,
                    kind = WindowKind.OVERLAY,
                ),
                gameWindow(),
            ),
        )
        assertEquals(ForegroundStatus.FOREGROUND, withOverlay.status)
        assertEquals(OFFICIAL, withOverlay.packageName)
        assertEquals(1_200L, withOverlay.observedAtElapsedMs)

        now = 1_250L
        val overlayOnly = authority.observeWindows(
            DISPLAY,
            listOf(gameWindow(
                packageName = "com.bettergi.pocket",
                bounds = IntRect(10, 20, 120, 120),
                active = false,
                focused = false,
                kind = WindowKind.OVERLAY,
            )),
        )
        assertEquals("own overlay-only update must not erase the game evidence", ForegroundStatus.FOREGROUND, overlayOnly.status)
        assertEquals(1_200L, overlayOnly.observedAtElapsedMs)
    }

    @Test
    fun `evidence expires without fresh window observation`() {
        authority.connect("conn-1")
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        now = 2_500L
        assertEquals(ForegroundStatus.FOREGROUND, authority.snapshot().status)
        now = 2_501L
        val expired = authority.snapshot()
        assertEquals(ForegroundStatus.UNKNOWN, expired.status)
        assertEquals(ForegroundReason.EVIDENCE_EXPIRED, expired.reasonCode)
        assertNull(expired.packageName)
    }

    @Test
    fun `other fullscreen app is background and unsupported lookalike is never game`() {
        authority.connect("conn-1")
        val other = authority.observeWindows(
            DISPLAY,
            listOf(gameWindow(packageName = "com.example.other")),
        )
        assertEquals(ForegroundStatus.BACKGROUND, other.status)
        assertEquals(ForegroundReason.OTHER_APP, other.reasonCode)
        assertNull(other.packageName)

        val lookalike = authority.observeWindows(
            DISPLAY,
            listOf(gameWindow(packageName = "com.miHoYo.ys.huawei")),
        )
        assertEquals(
            "broad discovery names must not become trusted game clients",
            ForegroundStatus.BACKGROUND,
            lookalike.status,
        )
        assertEquals(ForegroundReason.OTHER_APP, lookalike.reasonCode)
    }

    @Test
    fun `system shade dialogs lock split small mismatch and missing visibility are unknown`() {
        authority.connect("conn-1")
        val blocked = listOf(
            gameWindow(packageName = "com.android.systemui", kind = WindowKind.SYSTEM_UI) to ForegroundReason.SYSTEM_OBSTRUCTION,
            gameWindow(packageName = "com.android.permissioncontroller", kind = WindowKind.PERMISSION_DIALOG) to ForegroundReason.SYSTEM_OBSTRUCTION,
            gameWindow(packageName = "android", kind = WindowKind.LOCK_SCREEN) to ForegroundReason.LOCK_SCREEN,
            gameWindow(kind = WindowKind.SPLIT_SCREEN) to ForegroundReason.SPLIT_OR_SMALL_WINDOW,
            gameWindow(bounds = IntRect(0, 0, 540, 2400)) to ForegroundReason.SPLIT_OR_SMALL_WINDOW,
            gameWindow(focused = false) to ForegroundReason.VISIBILITY_UNAVAILABLE,
            gameWindow(visible = null) to ForegroundReason.VISIBILITY_UNAVAILABLE,
            gameWindow(packageName = "com.bettergi.pocket", active = true, focused = true, kind = WindowKind.APPLICATION) to ForegroundReason.OWN_WINDOW_ACTIVE,
            gameWindow(packageName = null) to ForegroundReason.PACKAGE_EVIDENCE_MISSING,
        )
        blocked.forEachIndexed { index, (window, expectedReason) ->
            now += 10L
            val state = authority.observeWindows(DISPLAY, listOf(window))
            assertEquals("case $index", ForegroundStatus.UNKNOWN, state.status)
            assertEquals("case $index", expectedReason, state.reasonCode)
            assertNull("case $index", state.packageName)
        }
    }

    @Test
    fun `non-active system chrome is ignored but conflicting active games are unknown`() {
        authority.connect("conn-1")
        val withStatusBar = authority.observeWindows(
            DISPLAY,
            listOf(
                gameWindow(
                    packageName = "com.android.systemui",
                    bounds = IntRect(0, 0, 1080, 80),
                    active = false,
                    focused = false,
                    kind = WindowKind.SYSTEM_UI,
                ),
                gameWindow(),
            ),
        )
        assertEquals(ForegroundStatus.FOREGROUND, withStatusBar.status)

        val conflict = authority.observeWindows(
            DISPLAY,
            listOf(
                gameWindow(OFFICIAL),
                gameWindow("com.miHoYo.GenshinImpact"),
            ),
        )
        assertEquals(ForegroundStatus.UNKNOWN, conflict.status)
        assertEquals(ForegroundReason.SIGNAL_CONFLICT, conflict.reasonCode)
    }

    @Test
    fun `reconnect clears old foreground evidence and ignores old connection`() {
        authority.connect("conn-1")
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        assertEquals(ForegroundStatus.FOREGROUND, authority.snapshot().status)

        val reconnected = authority.connect("conn-2")
        assertEquals(ForegroundStatus.UNKNOWN, reconnected.status)
        assertEquals("conn-2", reconnected.connectionId)
        assertNull(reconnected.packageName)
        assertEquals(ForegroundStatus.UNKNOWN, authority.snapshot().status)
    }

    @Test
    fun `usage cannot replace a trusted game transition`() {
        authority.connect("conn-1")
        now = 1_100L
        val noWindowTicket = authority.beginUsageQuery()
        assertNotNull(noWindowTicket)
        assertTrue(authority.completeUsageQuery(
            noWindowTicket!!,
            UsageObservation(OFFICIAL, foreground = true),
        ))
        assertEquals(ForegroundStatus.UNKNOWN, authority.snapshot().status)

        now = 1_200L
        val missingPackage = authority.observeWindows(DISPLAY, listOf(gameWindow(packageName = null)))
        assertEquals(ForegroundReason.PACKAGE_EVIDENCE_MISSING, missingPackage.reasonCode)
        val ticket = authority.beginUsageQuery()
        now = 1_250L
        assertTrue(authority.completeUsageQuery(
            ticket!!,
            UsageObservation(OFFICIAL, foreground = true),
        ))
        val confirmed = authority.snapshot()
        assertEquals(ForegroundStatus.UNKNOWN, confirmed.status)
        assertNull(confirmed.packageName)
    }

    @Test
    fun `fresh usage conflict or obstruction turns trusted window unknown`() {
        authority.connect("conn-1")
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        now = 1_100L
        val otherApp = authority.beginUsageQuery()!!
        now = 1_120L
        assertTrue(authority.completeUsageQuery(
            otherApp,
            UsageObservation("com.example.other", foreground = true),
        ))
        val conflict = authority.snapshot()
        assertEquals(ForegroundStatus.UNKNOWN, conflict.status)
        assertEquals(ForegroundReason.SIGNAL_CONFLICT, conflict.reasonCode)

        now = 1_200L
        val shade = authority.beginUsageQuery()!!
        now = 1_220L
        assertTrue(authority.completeUsageQuery(
            shade,
            UsageObservation("com.android.systemui", foreground = true),
        ))
        val obstructed = authority.snapshot()
        assertEquals(ForegroundStatus.UNKNOWN, obstructed.status)
        assertEquals(ForegroundReason.SYSTEM_OBSTRUCTION, obstructed.reasonCode)
    }

    @Test
    fun `usage background event for the trusted game is treated as conflict`() {
        authority.connect("conn-1")
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        now = 1_100L
        val ticket = authority.beginUsageQuery()!!
        now = 1_120L
        assertTrue(authority.completeUsageQuery(
            ticket,
            UsageObservation(OFFICIAL, foreground = false),
        ))
        val conflict = authority.snapshot()
        assertEquals(ForegroundStatus.UNKNOWN, conflict.status)
        assertEquals(ForegroundReason.SIGNAL_CONFLICT, conflict.reasonCode)
    }

    @Test
    fun `newer negative window evidence fences delayed usage query`() {
        authority.connect("conn-1")
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        now = 1_100L
        val delayed = authority.beginUsageQuery()!!
        now = 1_200L
        authority.observeWindows(
            DISPLAY,
            listOf(gameWindow(packageName = "com.android.systemui", kind = WindowKind.SYSTEM_UI)),
        )
        now = 1_250L
        assertFalse(authority.completeUsageQuery(
            delayed,
            UsageObservation(OFFICIAL, foreground = true),
        ))
        val state = authority.snapshot()
        assertEquals(ForegroundStatus.UNKNOWN, state.status)
        assertEquals(ForegroundReason.SYSTEM_OBSTRUCTION, state.reasonCode)
    }

    @Test
    fun `overlapping delayed query and duplicate completion cannot overwrite latest result`() {
        authority.connect("conn-1")
        now = 1_100L
        val older = authority.beginUsageQuery()!!
        now = 1_150L
        val newer = authority.beginUsageQuery()!!
        now = 1_200L
        assertTrue(authority.completeUsageQuery(newer, UsageObservation(OFFICIAL, foreground = true)))
        assertFalse("duplicate completion must be ignored", authority.completeUsageQuery(
            newer,
            UsageObservation("com.example.other", foreground = true),
        ))
        assertFalse("older in-flight query must not land after newer one", authority.completeUsageQuery(
            older,
            UsageObservation("com.example.other", foreground = true),
        ))
    }

    @Test
    fun `business input requires matching capture session fresh new frame and bound package`() {
        authority.connect("conn-1")
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        assertTrue(authority.businessInputBlockReason(OFFICIAL)!!.contains("采集"))

        now = 1_100L
        authority.onCaptureSessionStarted(CaptureSessionInfo(7L, 1080, 2400, now))
        assertTrue(authority.businessInputBlockReason(OFFICIAL)!!.contains("画面"))

        now = 1_120L
        authority.onCaptureFrame(CaptureFrameMetadata(7L, 1L, now, 1080, 2400))
        assertNull(authority.businessInputBlockReason(OFFICIAL))
        assertNotNull(
            "a batch cannot switch to another supported client",
            authority.businessInputBlockReason("com.miHoYo.GenshinImpact"),
        )

        now = 1_621L
        assertTrue(authority.businessInputBlockReason(OFFICIAL)!!.contains("过期"))
        authority.onCaptureFrame(CaptureFrameMetadata(7L, 1L, now, 1080, 2400))
        assertTrue("duplicate frame must not refresh evidence", authority.businessInputBlockReason(OFFICIAL)!!.contains("过期"))
        authority.onCaptureFrame(CaptureFrameMetadata(99L, 2L, now, 1080, 2400))
        assertTrue("old-session frame must be ignored", authority.businessInputBlockReason(OFFICIAL)!!.contains("过期"))
        authority.onCaptureFrame(CaptureFrameMetadata(7L, 2L, now, 1080, 2400))
        assertNull(authority.businessInputBlockReason(OFFICIAL))

        authority.onCaptureSessionStarted(CaptureSessionInfo(8L, 720, 1600, now))
        assertEquals(ForegroundStatus.UNKNOWN, authority.snapshot().status)
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        assertTrue(authority.businessInputBlockReason(OFFICIAL)!!.contains("尺寸"))
        authority.onCaptureSessionStopped(8L)
        assertNotNull(authority.businessInputBlockReason(OFFICIAL))
    }

    @Test
    fun `reconnect rejects old in-flight query and clears capture evidence`() {
        authority.connect("conn-1")
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        val oldTicket = authority.beginUsageQuery()!!
        authority.onCaptureSessionStarted(CaptureSessionInfo(1L, 1080, 2400, now))
        now = 1_100L
        authority.onCaptureFrame(CaptureFrameMetadata(1L, 1L, now, 1080, 2400))
        assertNull(authority.businessInputBlockReason(OFFICIAL))

        authority.connect("conn-2")
        assertFalse(authority.completeUsageQuery(
            oldTicket,
            UsageObservation(OFFICIAL, foreground = true),
            observedAtElapsedMs = 1_200L,
        ))
        now = 1_200L
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        assertTrue(authority.businessInputBlockReason(OFFICIAL)!!.contains("采集"))
    }

    @Test
    fun `expired usage conflict does not replace fresh trusted windows`() {
        authority.connect("conn-1")
        now = 1_000L
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        val ticket = authority.beginUsageQuery()!!
        now = 1_120L
        assertTrue(authority.completeUsageQuery(
            ticket,
            UsageObservation("com.example.other", foreground = true),
        ))
        assertEquals(ForegroundStatus.UNKNOWN, authority.snapshot().status)

        now = 2_000L
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        assertEquals(ForegroundStatus.UNKNOWN, authority.snapshot().status)

        now = 4_201L
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        val expired = authority.snapshot()
        assertEquals(ForegroundStatus.FOREGROUND, expired.status)
        assertEquals(ForegroundReason.TRUSTED_GAME, expired.reasonCode)
    }

    @Test
    fun `a client switch needs a frame captured after the new game entered`() {
        authority.connect("one")
        authority.onCaptureSessionStarted(CaptureSessionInfo(7, 1080, 2400, now))
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        authority.onCaptureFrame(CaptureFrameMetadata(7, 1, now, 1080, 2400))
        now += 10
        authority.observeWindows(DISPLAY, listOf(gameWindow("com.miHoYo.GenshinImpact")))
        assertNotNull(authority.businessInputBlockReason(null))
        authority.onCaptureFrame(CaptureFrameMetadata(7, 2, now, 1080, 2400))
        assertNull(authority.businessInputBlockReason(null))
    }

    @Test
    fun `static game needs continuous visibility and cannot resume from a cached transition`() {
        authority.connect("one")
        authority.onCaptureSessionStarted(CaptureSessionInfo(7, 1080, 2400, now))
        fun poll() = authority.observeProjection(DISPLAY, locked = false).status
        authority.onCaptureFrame(CaptureFrameMetadata(7, 1, now, 1080, 2400))
        authority.windowChanged(OFFICIAL, fullScreen = true)
        assertEquals(ForegroundStatus.UNKNOWN, poll())
        authority.captureVisibility(7, true)
        assertEquals(ForegroundStatus.FOREGROUND, poll())
        for (sequence in 2L..7L) {
            now += 400
            authority.onCaptureFrame(CaptureFrameMetadata(7, sequence, now, 1080, 2400))
            assertEquals(ForegroundStatus.FOREGROUND, poll())
        }
        authority.captureVisibility(7, false)
        assertEquals(ForegroundStatus.UNKNOWN, poll())
        authority.captureVisibility(7, true)
        assertEquals(ForegroundStatus.UNKNOWN, poll())
        authority.windowChanged(OFFICIAL, fullScreen = true)
        assertEquals(ForegroundStatus.FOREGROUND, poll())
        now += 1600
        authority.onCaptureFrame(CaptureFrameMetadata(7, 8, now, 1080, 2400))
        assertEquals(ForegroundStatus.UNKNOWN, poll())
    }

    @Test
    fun `repeated usage reads cannot renew an old record or erase a newer veto`() {
        authority.connect("one")
        authority.observeWindows(DISPLAY, listOf(gameWindow()))
        now += 50
        val veto = UsageObservation("other", true, now)
        assertTrue(authority.completeUsageQuery(authority.beginUsageQuery()!!, veto))
        now += 500
        assertFalse(authority.completeUsageQuery(authority.beginUsageQuery()!!, veto))
        assertFalse(authority.completeUsageQuery(authority.beginUsageQuery()!!, UsageObservation(OFFICIAL, true, 1001)))
        assertEquals(ForegroundStatus.UNKNOWN, authority.snapshot().status)
    }

    @Test
    fun `replacement capture cannot revive an expired or previous session game transition`() {
        authority.connect("one")
        authority.onCaptureSessionStarted(CaptureSessionInfo(7, 1080, 2400, now))
        authority.windowChanged(OFFICIAL, fullScreen = true)
        authority.captureVisibility(7, true)
        authority.onCaptureFrame(CaptureFrameMetadata(7, 1, now, 1080, 2400))
        assertEquals(ForegroundStatus.FOREGROUND, authority.observeProjection(DISPLAY, false).status)
        authority.onCaptureSessionStopped(7)
        assertEquals(ForegroundStatus.UNKNOWN, authority.snapshot().status)
        authority.onCaptureSessionStarted(CaptureSessionInfo(8, 1080, 2400, now))
        authority.captureVisibility(8, true)
        authority.onCaptureFrame(CaptureFrameMetadata(8, 1, now, 1080, 2400))
        assertEquals(ForegroundStatus.UNKNOWN, authority.observeProjection(DISPLAY, false).status)
        authority.windowChanged(OFFICIAL, fullScreen = true)
        authority.captureVisibility(7, false)
        assertEquals(ForegroundStatus.FOREGROUND, authority.observeProjection(DISPLAY, false).status)
    }

    private val permits = InputPermitAuthority(
        permitAllowed = { authority.businessInputBlockReason(it.packageName) == null },
    )
    private val stops = mutableListOf<Long>()
    private val guard = ForegroundPermitGuard(authority, permits) { _, _, unknownAt -> stops += unknownAt }

    private fun transitionTo(pkg: String) {
        authority.windowChanged(pkg, true)
        guard.refresh { authority.observeProjection(DISPLAY, false) }
    }

    @Test
    fun `second obstruction between ground fixes stops review even if both polls see the game`() {
        val route = startRoute()
        transitionTo("com.android.systemui")
        assertNull(permits.activePermit())
        now += 50
        transitionTo("com.android.systemui")
        assertEquals(listOf(1000L), stops)

        transitionTo(OFFICIAL)
        now += 50
        frame(2)
        assertEquals(ForegroundStatus.FOREGROUND, authority.snapshot().status)
        transitionTo("com.android.systemui")
        transitionTo(OFFICIAL)
        now += 50
        frame(3)
        assertNull(authority.businessInputBlockReason(OFFICIAL))

        assertEquals(listOf(1000L, -1L), stops)
        assertNull(guard.reopen(PermitReview(route, 2000L), 2).permit)
        assertNull(permits.activePermit())
    }

    @Test
    fun `brief background between reads after unknown revocation still sends a hard stop`() {
        val route = startRoute()
        transitionTo("com.android.systemui")
        assertNull(permits.activePermit())
        transitionTo(OFFICIAL)
        assertEquals(ForegroundStatus.FOREGROUND, authority.snapshot().status)
        transitionTo("other.app")
        transitionTo(OFFICIAL)
        assertEquals(ForegroundStatus.FOREGROUND, authority.snapshot().status)
        assertEquals(listOf(1000L, -1L), stops)
        assertNull(guard.reopen(PermitReview(route, now + 1000), 2).permit)
    }

    @Test
    fun `authority rejects a delayed bridge request even with a later caller deadline`() {
        val route = startRoute()
        transitionTo("com.android.systemui")
        now += 500
        frame(2)
        transitionTo("com.android.systemui")
        now += 500
        frame(3)
        transitionTo(OFFICIAL)
        assertNull(authority.businessInputBlockReason(OFFICIAL))
        assertNull(guard.reopen(PermitReview(route, now + 500), 2).permit)
        assertNull(permits.activePermit())
    }

    @Test
    fun `continuous unknown notifications still allow one renewal before both deadlines`() {
        val route = startRoute()
        transitionTo("com.android.systemui")
        now += 200
        transitionTo("com.android.systemui")
        assertEquals(listOf(1000L), stops)
        transitionTo(OFFICIAL)
        frame(2)
        val review = PermitReview(route, now + 800)
        val next = guard.reopen(review, 2).permit!!
        assertEquals(route.copy(batchId = 2), next)
        permits.revoke(next)
        assertNull(guard.reopen(review, 3).permit)
    }

    private val liveness = CaptureLivenessCoordinator(
        nowElapsedMs = { now },
        scheduler = CaptureDeadlineScheduler { _, _ -> CaptureScheduledTask {} },
        onStalled = { permits.revokeActive() },
    )

    private fun frame(sequence: Long) {
        val metadata = CaptureFrameMetadata(7, sequence, now, 1080, 2400)
        guard.refresh {
            assertTrue(liveness.onFrame(metadata))
            assertTrue(authority.onCaptureFrame(metadata))
        }
    }

    private fun startRoute(): InputPermit {
        authority.connect(permits.connect())
        val session = CaptureSessionInfo(7, 1080, 2400, now)
        liveness.onSessionStarted(session)
        authority.onCaptureSessionStarted(session)
        authority.captureVisibility(7, true)
        authority.windowChanged(OFFICIAL, true)
        frame(1)
        authority.observeProjection(DISPLAY, false)
        return permits.open(InputTask.PATHING, 1, OFFICIAL).permit!!
    }

    @Test
    fun `late frame cannot rescue route when hold watchdog has not run`() {
        val route = startRoute()
        liveness.onHoldChanged(true)
        now += 600
        frame(2)
        assertEquals(DispatchReceipt.NOT_ACCEPTED, permits.dispatch(route) { true }.receipt)
    }

    @Test
    fun `fresh frames after expiry cannot reopen the old route batch`() {
        val route = startRoute()
        now += 501
        frame(2)
        now += 100
        frame(3)
        assertNull(authority.businessInputBlockReason(OFFICIAL))
        assertNull(permits.open(InputTask.PATHING, route.batchId, OFFICIAL).permit)
        assertFalse(permits.dispatch(route) { true }.reachedSystem)
    }

    @Test
    fun `fresh transition after window expiry cannot restore the old route`() {
        val route = startRoute()
        for (sequence in 2L..4L) {
            now += 500
            frame(sequence)
        }
        now++
        authority.windowChanged(OFFICIAL, true)
        val state = guard.refresh { authority.observeProjection(DISPLAY, false) }
        assertEquals(ForegroundStatus.FOREGROUND, state.status)
        assertFalse(permits.dispatch(route) { true }.reachedSystem)
    }

    @Test
    fun `continuous frames at the deadline keep the same route live`() {
        val route = startRoute()
        liveness.onHoldChanged(true)
        for (sequence in 2L..6L) {
            now += 500
            frame(sequence)
            guard.refresh { authority.observeProjection(DISPLAY, false) }
        }
        assertEquals(DispatchReceipt.ACCEPTED, permits.dispatch(route) { true }.receipt)
    }

    private companion object {
        const val OFFICIAL = "com.miHoYo.Yuanshen"
        val DISPLAY = IntSize(1080, 2400)
        val FULL_SCREEN = IntRect(0, 0, 1080, 2400)
    }
}
