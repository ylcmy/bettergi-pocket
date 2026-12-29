package com.bettergi.pocket.feature.autopick

import com.bettergi.pocket.input.ClickAction
import com.bettergi.pocket.settings.TriggerSettings
import com.bettergi.pocket.trigger.FeatureDecision
import com.bettergi.pocket.trigger.FeatureTick
import com.bettergi.pocket.trigger.TriggerFeature
import com.bettergi.pocket.trigger.TriggerPriority
import com.bettergi.pocket.trigger.screenBottomCenter

class AutoPickFeature internal constructor(
    private val available: Boolean,
) : TriggerFeature {
    constructor() : this(AVAILABLE)

    override val key: String = "AutoPick"
    override val priority: Int = TriggerPriority.AUTO_PICK

    override fun isEnabled(settings: TriggerSettings): Boolean =
        available && settings.screenShareEnabled && settings.autoPickEnabled

    override fun needsFrame(settings: TriggerSettings): Boolean = false

    override fun onTick(tick: FeatureTick, settings: TriggerSettings): FeatureDecision {
        val (x, y) = screenBottomCenter(tick.screenWidth, tick.screenHeight)
        return FeatureDecision.RequestAction(
            action = ClickAction(x, y),
            cooldownMs = CLICK_INTERVAL_MS,
        )
    }

    companion object {
        const val CLICK_INTERVAL_MS = 800L

        /** Temporarily disabled — set true to restore auto-pick UI and behavior. */
        const val AVAILABLE = false
    }
}
