package com.bettergi.pocket.feature.autopick

import com.bettergi.pocket.input.ClickAction
import com.bettergi.pocket.settings.TriggerSettings
import com.bettergi.pocket.trigger.FeatureDecision
import com.bettergi.pocket.trigger.FeatureTick
import com.bettergi.pocket.trigger.TriggerPriority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AutoPickFeatureTest {
    @Test
    fun `auto pick interval is 800ms`() {
        assertEquals(800L, AutoPickFeature.CLICK_INTERVAL_MS)
    }

    @Test
    fun `auto pick stays disabled while unavailable`() {
        val feature = AutoPickFeature()
        if (!AutoPickFeature.AVAILABLE) {
            assertFalse(
                feature.isEnabled(
                    com.bettergi.pocket.settings.TriggerSettings(
                        screenShareEnabled = true,
                        autoPickEnabled = true,
                        autoSkipEnabled = false,
                        quickSkipDialogueEnabled = true,
                    ),
                ),
            )
        }
    }

    @Test
    fun `auto pick does not request frames`() {
        val feature = AutoPickFeature()
        assertFalse(
            feature.needsFrame(
                com.bettergi.pocket.settings.TriggerSettings(
                    screenShareEnabled = true,
                    autoPickEnabled = true,
                    autoSkipEnabled = false,
                    quickSkipDialogueEnabled = true,
                ),
            ),
        )
    }

    @Test
    fun `auto pick requests one action with its 800ms cooldown`() {
        val feature = AutoPickFeature(available = true)
        val decision = feature.onTick(
            FeatureTick(200, 100, content = null),
            TriggerSettings(
                screenShareEnabled = true,
                autoPickEnabled = true,
                autoSkipEnabled = false,
                quickSkipDialogueEnabled = true,
            ),
        )
        val action = decision as FeatureDecision.RequestAction
        assertEquals(ClickAction(100, 80), action.action)
        assertEquals(800L, action.cooldownMs)
        assertEquals(TriggerPriority.AUTO_PICK, feature.priority)
    }
}
