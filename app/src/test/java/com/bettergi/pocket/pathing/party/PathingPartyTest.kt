package com.bettergi.pocket.pathing.party

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.pathing.*
import com.bettergi.pocket.pathing.executor.PathingFrameSource
import com.bettergi.pocket.pathing.executor.PathingRuntime
import com.bettergi.pocket.pathing.input.GameInput
import com.bettergi.pocket.pathing.input.TouchClient
import com.bettergi.pocket.pathing.input.TouchReleaseException
import com.bettergi.pocket.pathing.model.HandledException
import com.bettergi.pocket.pathing.model.PathAction
import com.bettergi.pocket.pathing.model.RetryException
import com.bettergi.pocket.pathing.settings.PathingSettings
import com.bettergi.pocket.pathing.vision.MotionStatus
import com.bettergi.pocket.pathing.vision.PathingVision
import com.bettergi.pocket.pathing.vision.UnavailablePathingVision
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.IntSize
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.util.concurrent.CancellationException

class PathingPartyTest {
    @Test fun `slow movement recheck skips the guardian without a segment retry`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(guardianShortAvatars = listOf("丽莎")))
        party.prepare(emptySet())
        game.events.clear()
        game.motionCostMs = 3_100
        assertFalse(party.renewGuardian())
        assertTrue(game.events.isEmpty())
    }

    @Test fun `unconfirmed skill release stops before switching back`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(mainAvatars = listOf("迪希雅"),
            guardianShortAvatars = emptyList(), guardianLongAvatars = listOf("钟离")))
        party.prepare(emptySet())
        game.events.clear()
        game.releaseSkill = false
        assertThrows(TouchReleaseException::class.java) { party.renewGuardian() }
        assertEquals(listOf("down:skill:钟离", "up:skill"), game.events)
    }

    @Test fun `third failed switch without ground does not blacklist the guardian`() {
        for (lost in listOf(MotionStatus.Unknown, MotionStatus.Swim)) {
            val game = FakeGame()
            val party = game.party(PathingSettings(guardianShortAvatars = listOf("丽莎")))
            party.prepare(emptySet())
            game.events.clear()
            game.switchingEnabled = false
            game.afterSwitch = { if (game.events.size == 3) game.motion = lost }
            assertFalse(party.renewGuardian())
            assertEquals(3, game.events.size)
            game.motion = MotionStatus.Ground
            game.switchingEnabled = true
            assertTrue(party.renewGuardian())
            assertTrue("skill:丽莎" in game.events)
        }
    }

    @Test fun `movement skips unknown and swimming after a guardian switch until ground returns`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(mainAvatars = listOf("迪希雅"), guardianShortAvatars = listOf("丽莎")))
        party.prepare(emptySet())
        game.events.clear()
        game.motion = MotionStatus.Unknown
        val start = game.time
        val releases = game.releases
        party.walk()
        assertFalse(party.renewGuardian())
        assertEquals(start, game.time)
        assertEquals(releases, game.releases)
        assertTrue(game.events.isEmpty())
        game.motion = MotionStatus.Ground
        game.afterSwitch = { game.motion = MotionStatus.Swim }
        assertFalse(party.renewGuardian())
        assertEquals("丽莎", game.active)
        assertEquals(listOf("switch"), game.events)
        game.motion = MotionStatus.Ground
        game.afterSwitch = {}
        assertTrue(party.renewGuardian())
        assertEquals(listOf("switch", "skill:丽莎", "switch"), game.events)
    }

    @Test fun `ground wait aborts on cancellation capture loss or repeated frame before switching`() {
        for (failure in listOf("cancel", "disconnect", "duplicate")) {
            val game = FakeGame()
            val party = game.party(PathingSettings())
            game.noFrameUntil = game.time + 500
            game.skipFirstTimeout = true
            game.onTimeout = {
                when (failure) {
                    "cancel" -> game.runtime.cancel()
                    "disconnect" -> game.capturing = false
                    "duplicate" -> game.repeatFrame = true
                }
            }
            assertThrows(CancellationException::class.java) { party.prepare(emptySet()) }
            assertEquals(1_500L, game.time)
            assertTrue(game.events.isEmpty())
        }
    }

    @Test fun `preparation and collection tolerate missing frames within the same three second budget`() {
        val game = FakeGame()
        val party = game.party(PathingSettings())
        val actions = setOf(PathAction.HydroCollect)
        game.noFrameUntil = game.time + 3_000
        assertThrows(RetryException::class.java) { party.prepare(actions) }
        assertEquals(4_000L, game.time)
        assertTrue(game.events.isEmpty())

        game.noFrameUntil = game.time + 1_000
        party.prepare(actions)
        val start = game.time
        game.noFrameUntil = start + 3_000
        assertThrows(RetryException::class.java) { party.collect(PathAction.HydroCollect) }
        assertEquals(start + 3_000, game.time)
        assertEquals(listOf("switch"), game.events)
        game.noFrameUntil = game.time + 1_000
        party.collect(PathAction.HydroCollect)
        assertTrue(game.events.contains("attack:芭芭拉"))
    }

    @Test fun `necessary switches wait at most three seconds but prepared team does not wait`() {
        val game = FakeGame().apply { motion = MotionStatus.Unknown }
        val party = game.party(PathingSettings())
        val actions = setOf(PathAction.HydroCollect)
        assertThrows(RetryException::class.java) { party.prepare(actions) }
        assertEquals(4_000L, game.time)
        assertTrue(game.events.isEmpty())
        game.motion = MotionStatus.Ground
        party.prepare(actions)
        game.motion = MotionStatus.Swim
        val start = game.time
        party.prepare(actions)
        assertEquals(start, game.time)
        assertThrows(RetryException::class.java) { party.collect(PathAction.HydroCollect) }
        assertEquals(start + 3_000, game.time)
        assertEquals(listOf("switch"), game.events)
    }

    @Test fun `unavailable motion keeps preparation and collection return only`() {
        val game = FakeGame().apply { available = false }
        val party = game.party(PathingSettings(mainAvatars = listOf("迪希雅"), guardianShortAvatars = listOf("丽莎")))
        party.prepare(setOf(PathAction.HydroCollect))
        party.walk()
        assertFalse(party.renewGuardian())
        assertEquals(listOf("switch"), game.events)
        party.collect(PathAction.HydroCollect)
        assertEquals(listOf("switch", "switch", "attack:芭芭拉", "switch"), game.events)
        assertEquals("迪希雅", game.active)
    }

    @Test fun `multiple walking candidates skip absent characters and honor configured order`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(mainAvatars = listOf("夜兰", "丽莎", "迪希雅")))
        party.prepare(emptySet())
        party.walk()
        assertEquals("丽莎", game.active)
    }

    @Test fun `multiple elemental candidates skip absent characters but explicit empty disables collection`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(elementAvatars = mapOf("Hydro" to listOf("心海", "芭芭拉"))))
        party.prepare(setOf(PathAction.HydroCollect))
        party.collect(PathAction.HydroCollect)
        assertTrue(game.events.contains("attack:芭芭拉"))
        val disabled = FakeGame()
        assertThrows(HandledException::class.java) {
            disabled.party(PathingSettings(elementAvatars = mapOf("Hydro" to emptyList())))
                .prepare(setOf(PathAction.HydroCollect))
        }
    }

    @Test fun `guardian short candidates are ordered and long candidates are fallback`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(guardianShortAvatars = listOf("七七", "丽莎", "芭芭拉"),
            guardianLongAvatars = listOf("钟离")))
        party.prepare(emptySet())
        assertTrue(party.renewGuardian())
        assertTrue(game.events.contains("skill:丽莎"))
        assertFalse(game.events.any { it.startsWith("down:skill") })
    }

    @Test fun `discovers hidden fourth member and follows reordered portrait positions`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(mainAvatars = listOf("迪希雅")))
        party.prepare(emptySet())
        assertEquals("钟离", game.active)
        party.walk()
        assertEquals("迪希雅", game.active)
        val taps = game.events.count { it == "switch" }
        party.walk()
        assertEquals(taps, game.events.count { it == "switch" })
    }

    @Test fun `element collection chooses normal attack and restores walking role`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(mainAvatars = listOf("迪希雅")))
        party.prepare(setOf(PathAction.HydroCollect))
        party.collect(PathAction.HydroCollect)
        assertTrue(game.events.contains("attack:芭芭拉"))
        assertFalse(game.events.any { it.startsWith("skill:") })
        assertEquals("迪希雅", game.active)
    }

    @Test fun `element skill waits for cooldown on repeated collection`() {
        val game = FakeGame()
        val party = game.party(PathingSettings())
        party.prepare(setOf(PathAction.PyroCollect))
        party.collect(PathAction.PyroCollect)
        val first = game.time
        party.collect(PathAction.PyroCollect)
        assertTrue(game.time - first >= 20_000)
        assertEquals(2, game.events.count { it == "skill:迪希雅" })
    }

    @Test fun `missing elemental character rejects route before elemental input`() {
        val game = FakeGame()
        val party = game.party(PathingSettings())
        assertThrows(HandledException::class.java) { party.prepare(setOf(PathAction.AnemoCollect)) }
        assertFalse(game.events.any { it.startsWith("skill:") || it.startsWith("attack:") })
    }

    @Test fun `all failed discovery switches abort instead of treating unchanged portraits as success`() {
        val game = FakeGame().apply { switchingEnabled = false }
        assertThrows(HandledException::class.java) { game.party(PathingSettings()).prepare(emptySet()) }
        assertEquals(9, game.events.count { it == "switch" })
    }

    @Test fun `discovery skips failed character and discovers team through another portrait`() {
        val game = FakeGame().apply { blockedAvatars += "钟离" }
        val party = game.party(PathingSettings(guardianShortAvatars = emptyList(), guardianLongAvatars = listOf("钟离")))
        party.prepare(emptySet())
        assertEquals("芭芭拉", game.active)
        val taps = game.events.count { it == "switch" }
        assertFalse(party.renewGuardian())
        assertEquals(taps, game.events.count { it == "switch" })
    }

    @Test fun `failed walker is skipped and next configured candidate is used`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(mainAvatars = listOf("迪希雅", "丽莎")))
        party.prepare(emptySet())
        game.blockedAvatars += "迪希雅"
        party.walk()
        assertEquals("丽莎", game.active)
        val taps = game.events.count { it == "switch" }
        party.walk()
        assertEquals(taps, game.events.count { it == "switch" })
        assertEquals(1, game.logs.count { "切换角色「迪希雅」失败" in it })
    }

    @Test fun `failed guardian skips skill and remains blocked after team invalidation`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(guardianShortAvatars = listOf("丽莎"), guardianLongAvatars = emptyList()))
        party.prepare(emptySet())
        game.blockedAvatars += "丽莎"
        val before = game.events.count { it == "switch" }
        assertFalse(party.renewGuardian())
        assertEquals(before + 3, game.events.count { it == "switch" })
        assertFalse(party.renewGuardian())
        assertEquals(before + 3, game.events.count { it == "switch" })
        party.invalidate()
        party.prepare(emptySet())
        val taps = game.events.count { it == "switch" }
        assertFalse(party.renewGuardian())
        assertEquals(taps, game.events.count { it == "switch" })
        assertFalse(game.events.any { it.startsWith("skill:") || it.startsWith("down:skill") })
    }

    @Test fun `failed elemental switch skips attacks and future attempts until a new route`() {
        val game = FakeGame()
        val party = game.party(PathingSettings())
        party.prepare(setOf(PathAction.HydroCollect))
        game.blockedAvatars += "芭芭拉"
        val before = game.events.count { it == "switch" }
        party.collect(PathAction.HydroCollect)
        assertEquals(before + 3, game.events.count { it == "switch" })
        party.collect(PathAction.HydroCollect)
        party.invalidate()
        party.prepare(setOf(PathAction.HydroCollect))
        val taps = game.events.count { it == "switch" }
        party.collect(PathAction.HydroCollect)
        assertEquals(taps, game.events.count { it == "switch" })
        assertFalse(game.events.any { it.startsWith("attack:") || it.startsWith("skill:") })

        game.blockedAvatars.clear()
        val nextParty = game.party(PathingSettings())
        nextParty.prepare(setOf(PathAction.HydroCollect))
        nextParty.collect(PathAction.HydroCollect)
        assertTrue(game.events.contains("attack:芭芭拉"))
    }

    @Test fun `guardian long skill respects interval and restores walker`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(mainAvatars = listOf("迪希雅"), guardianShortAvatars = emptyList(), guardianLongAvatars = listOf("钟离"), guardianIntervalSeconds = 12.0))
        party.prepare(emptySet())
        party.walk()
        assertTrue(party.renewGuardian())
        assertTrue(game.events.contains("down:skill:钟离"))
        assertTrue(game.events.contains("up:skill"))
        assertEquals("迪希雅", game.active)
        assertFalse(party.renewGuardian())
        game.time += 12_000
        assertTrue(party.renewGuardian())
    }

    @Test fun `cancellation releases held elemental skill`() {
        val game = FakeGame()
        val party = game.party(PathingSettings(guardianShortAvatars = emptyList(), guardianLongAvatars = listOf("钟离")))
        party.prepare(emptySet())
        game.cancelOnSkill = true
        assertThrows(CancellationException::class.java) { party.renewGuardian() }
        assertTrue(game.events.contains("up:skill"))
    }

    @Test fun `route guard runs before each character input`() {
        val game = FakeGame()
        val party = game.party(PathingSettings())
        game.recordGuard = true
        party.prepare(setOf(PathAction.HydroCollect))
        game.events.clear()

        party.collect(PathAction.HydroCollect)

        assertEquals(
            listOf("guard", "switch", "guard", "attack:芭芭拉", "guard", "switch"),
            game.events.zipWithNext().filter { it.second != "guard" }.flatMap { it.toList() },
        )
    }

    private class FakeGame : TouchClient {
        val team = listOf(
            PartyAvatar("迪希雅", "Dehya", "Pyro", false, true, 20.0, 0.0),
            PartyAvatar("钟离", "Zhongli", "Geo", false, false, 4.0, 12.0),
            PartyAvatar("芭芭拉", "Barbara", "Hydro", true, true, 32.0, 0.0),
            PartyAvatar("丽莎", "Lisa", "Electro", true, true, 1.0, 16.0),
        )
        var active = "迪希雅"
        var time = 1_000L
        var switchingEnabled = true
        var afterSwitch = {}
        var cancelOnSkill = false
        val blockedAvatars = HashSet<String>()
        val events = ArrayList<String>()
        val logs = ArrayList<String>()
        private val visible get() = team.filter { it.name != active }
        var recordGuard = false
        var available = true
        var motion = MotionStatus.Ground
        var motionCostMs = 0L
        private val vision = object : PathingVision by UnavailablePathingVision {
            override val motionAvailable get() = available
            override fun motionStatus(frame: Mat) = motion.also { time += motionCostMs }
            override fun isInMainUi(frame: Mat) = true.also { if (recordGuard) events += "guard" }
        }
        var capturing = true
        var skipFirstTimeout = false
        var repeatFrame = false
        var onTimeout = {}
        var noFrameUntil = 0L
        private val source = object : PathingFrameSource {
            override fun isCapturing() = capturing
            override fun acquireNewer(afterSequence: Long, timeoutMs: Long): CapturedBgrFrame? {
                if (time < noFrameUntil && !(skipFirstTimeout && afterSequence == 0L)) {
                    time += timeoutMs
                    onTimeout()
                    return null
                }
                val sequence = if (repeatFrame) afterSequence else afterSequence + 1
                return CapturedBgrFrame(1, 1, Mat(1, 1, CvType.CV_8UC3), sequence, sessionId = 42)
            }
        }
        val runtime = PathingRuntime(source, sleep = { time += it }, nanoTime = { time * 1_000_000 })
        fun party(settings: PathingSettings): PathingParty {
            val layout = PathingLayout(IntSize(500, 500), null,
                joystick = JoystickLayout(100, 400, 40),
                buttons = mapOf(GameButton.Attack to ControlPoint(300, 300), GameButton.Skill to ControlPoint(400, 400)))
            return PathingParty(runtime, GameInput(layout, 500, 500, this), PartyRecognizer {
                PartySnapshot(visible.mapIndexed { index, avatar -> VisibleAvatar(avatar, IntRect(10, index * 30, 10, 10), 1f) })
            }, settings, vision, { logs += it }, { time })
        }
        override fun tap(x: Int, y: Int, durationMs: Long): Boolean {
            when {
                x < 100 -> {
                    events += "switch"
                    val target = visible[y / 30].name
                    if (switchingEnabled && target !in blockedAvatars) active = target
                    afterSwitch()
                }
                x == 300 -> events += "attack:$active"
                x == 400 -> events += "skill:$active"
            }
            return true
        }
        override fun buttonDown(id: String, x: Int, y: Int): Boolean {
            events += "down:$id:$active"
            if (cancelOnSkill) runtime.cancel()
            return true
        }
        var releaseSkill = true
        override fun buttonUp(id: String): Boolean { events += "up:$id"; return releaseSkill }
        override fun padHold(x: Int, y: Int) = true
        override fun padRelease() = true
        override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = true
        override fun dragBegin(x: Int, y: Int) = true
        override fun dragStep(x: Int, y: Int, durationMs: Long) = true
        override fun dragEnd() = true
        var releases = 0
        override fun releaseAll(): Boolean { releases++; return true }
    }

    companion object {
        @JvmStatic @BeforeClass fun openCv() = PathingTestData.ensureOpenCv()
    }
}
