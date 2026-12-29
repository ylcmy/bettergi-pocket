package com.bettergi.pocket.feature.autoskip

import com.bettergi.pocket.input.ClickAction
import com.bettergi.pocket.recognition.CaptureContent
import com.bettergi.pocket.recognition.area.Region
import com.bettergi.pocket.recognition.area.TranslationConverter
import com.bettergi.pocket.settings.TriggerSettings
import com.bettergi.pocket.trigger.FeatureDecision
import com.bettergi.pocket.trigger.FeatureTick
import com.bettergi.pocket.trigger.screenBottomCenter
import com.bettergi.pocket.trigger.TriggerPriority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import com.bettergi.pocket.recognition.opencv.OpenCvRuntime

class AutoSkipFeatureTest {
    @Test
    fun `selects the highest chat icon`() {
        val lower = Region(100, 400, 40, 20)
        val higher = Region(110, 120, 40, 20)
        val middle = Region(90, 250, 40, 20)
        val selected = AutoSkipFeature.selectTopChatIcon(listOf(lower, higher, middle))
        assertEquals(higher, selected)
    }

    @Test
    fun `empty hits yield no click target`() {
        assertNull(AutoSkipFeature.selectTopChatIcon(emptyList()))
    }

    @Test
    fun `skip click is bottom center of the screen`() {
        assertEquals(960 to 1060, screenBottomCenter(1920, 1080))
        assertEquals(1520 to 1884, screenBottomCenter(3040, 1904))
    }

    @Test
    fun `dialogue with an option requests only the option and carries option cooldown`() {
        var clicked = 0
        val feature = AutoSkipFeature(
            vision = AutoSkipVision { content ->
                AutoSkipObservation(
                    hitCount = 2,
                    topOption = Region(
                        width = 30,
                        height = 20,
                        prev = content.captureRectArea,
                        prevConverter = TranslationConverter(120, 300),
                    ),
                )
            },
            events = object : AutoSkipEvents {
                override fun onTalkHistoryMatched() = Unit
                override fun onChatIconsRecognized(count: Int, topX: Int, topY: Int) = Unit
                override fun onChatIconClicked(x: Int, y: Int) {
                    clicked += 1
                }
            },
        )

        withContent { content ->
            val decision = feature.onTick(
                FeatureTick(200, 100, content),
                enabledSettings(quickSkip = true),
            )
            val action = decision as FeatureDecision.RequestAction
            assertEquals(ClickAction(135, 310), action.action)
            assertEquals(400L, action.cooldownMs)
            assertEquals("option", action.cooldownKey)
            assertEquals(1, clicked)
        }
        assertEquals(TriggerPriority.AUTO_SKIP, feature.priority)
    }

    @Test
    fun `dialogue without options requests only quick skip`() {
        val feature = AutoSkipFeature(
            vision = AutoSkipVision { AutoSkipObservation(hitCount = 0, topOption = null) },
        )
        withContent { content ->
            val decision = feature.onTick(
                FeatureTick(200, 100, content),
                enabledSettings(quickSkip = true),
            )
            val action = decision as FeatureDecision.RequestAction
            assertEquals(ClickAction(100, 80), action.action)
            assertEquals(0L, action.cooldownMs)
            assertEquals("skip", action.cooldownKey)
        }
    }

    @Test
    fun `dialogue without options and quick skip disabled is a blocking hit`() {
        val feature = AutoSkipFeature(
            vision = AutoSkipVision { AutoSkipObservation(hitCount = 0, topOption = null) },
        )
        withContent { content ->
            val decision = feature.onTick(
                FeatureTick(200, 100, content),
                enabledSettings(quickSkip = false),
            )
            assertTrue(decision is FeatureDecision.HitNoAction)
        }
    }

    @Test
    fun `non dialogue is a miss`() {
        val feature = AutoSkipFeature(vision = AutoSkipVision { null })
        withContent { content ->
            val decision = feature.onTick(
                FeatureTick(200, 100, content),
                enabledSettings(quickSkip = true),
            )
            assertEquals(FeatureDecision.Miss, decision)
        }
        assertTrue(feature.needsFrame(enabledSettings(quickSkip = true)))
    }
    private fun enabledSettings(quickSkip: Boolean) = TriggerSettings(
        screenShareEnabled = true,
        autoPickEnabled = false,
        autoSkipEnabled = true,
        quickSkipDialogueEnabled = quickSkip,
    )

    private inline fun withContent(block: (CaptureContent) -> Unit) {
        val mat = Mat(100, 200, CvType.CV_8UC3)
        val content = try {
            CaptureContent.fromBgr(mat, 200, 100)
        } catch (error: Throwable) {
            mat.release()
            throw error
        }
        content.use(block)
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            assertTrue(OpenCvRuntime.ensureLoaded())
        }
    }
}
