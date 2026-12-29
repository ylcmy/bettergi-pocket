package com.bettergi.pocket.feature.autoskip

import android.util.Log
import com.bettergi.pocket.input.ClickAction
import com.bettergi.pocket.recognition.CaptureContent
import com.bettergi.pocket.recognition.RecognitionAssets
import com.bettergi.pocket.recognition.area.Region
import com.bettergi.pocket.settings.TriggerSettings
import com.bettergi.pocket.trigger.FeatureDecision
import com.bettergi.pocket.trigger.FeatureTick
import com.bettergi.pocket.trigger.TriggerPriority
import com.bettergi.pocket.trigger.TriggerFeature
import com.bettergi.pocket.trigger.screenBottomCenter

internal data class AutoSkipObservation(
    val hitCount: Int,
    val topOption: Region?,
)

internal fun interface AutoSkipVision {
    fun observe(content: CaptureContent): AutoSkipObservation?
}

/**
 * 自动对话：匹配到对话历史后视为正在剧情中；
 * 有选项时只选择最上方的对话选项，只有无可选选项时才请求快进。
 */
class AutoSkipFeature internal constructor(
    private val vision: AutoSkipVision,
    private val events: AutoSkipEvents? = null,
) : TriggerFeature {
    constructor(
        assets: RecognitionAssets,
        events: AutoSkipEvents? = null,
    ) : this(
        vision = AutoSkipVision { content ->
            if (!isDialogueScene(content, assets)) return@AutoSkipVision null
            val chatIcon = assets.get(TASK_NAME, "ChatIcon", content.captureRectArea)
            val hits = content.findMulti(chatIcon)
            AutoSkipObservation(hits.size, selectTopChatIcon(hits))
        },
        events = events,
    )

    override val key: String = "AutoSkip"
    override val priority: Int = TriggerPriority.AUTO_SKIP

    override fun isEnabled(settings: TriggerSettings): Boolean =
        settings.screenShareEnabled && settings.autoSkipEnabled

    override fun onTick(tick: FeatureTick, settings: TriggerSettings): FeatureDecision {
        val content = tick.content ?: return FeatureDecision.Miss
        val observation = vision.observe(content) ?: return FeatureDecision.Miss
        events?.onTalkHistoryMatched()

        val top = observation.topOption
        if (top != null) {
            val (topX, topY) = top.centerOnNativeCapture()
            events?.onChatIconsRecognized(observation.hitCount, topX, topY)
            Log.i(TAG, "click top chat icon at $topX,$topY score=${top.matchScore} count=${observation.hitCount}")
            events?.onChatIconClicked(topX, topY)
            return FeatureDecision.RequestAction(
                action = ClickAction(topX, topY),
                cooldownMs = OPTION_CLICK_COOLDOWN_MS,
                cooldownKey = COOLDOWN_OPTION,
            )
        }
        if (!settings.quickSkipDialogueEnabled) {
            return FeatureDecision.HitNoAction("dialogue_without_option")
        }
        val (skipX, skipY) = screenBottomCenter(tick.screenWidth, tick.screenHeight)
        return FeatureDecision.RequestAction(
            action = ClickAction(skipX, skipY),
            cooldownMs = 0L,
            cooldownKey = COOLDOWN_SKIP,
        )
    }

    companion object {
        const val TASK_NAME = "AutoSkip"
        const val OPTION_CLICK_COOLDOWN_MS = 400L
        private const val COOLDOWN_OPTION = "option"
        private const val COOLDOWN_SKIP = "skip"
        private const val TAG = "BetterGI.AutoSkip"

        fun selectTopChatIcon(hits: List<Region>): Region? = hits.minByOrNull { it.y }
    }
}
