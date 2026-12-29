package com.bettergi.pocket.trigger

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.input.AutomationAction
import com.bettergi.pocket.recognition.CaptureContent
import com.bettergi.pocket.settings.TriggerSettings

object TriggerPriority {
    const val AUTO_SKIP = 20
    const val QUICK_TELEPORT = 21
    const val AUTO_PICK = 30
}

sealed interface FeatureDecision {
    data object Miss : FeatureDecision

    data class HitNoAction(val reason: String) : FeatureDecision

    data class RequestAction(
        val action: AutomationAction,
        val cooldownMs: Long = 0L,
        val cooldownKey: String = "",
    ) : FeatureDecision
}

/**
 * 一拍触发上下文。[content] 仅在有功能声明 [TriggerFeature.needsFrame] 时才会构建。
 */
class FeatureTick(
    val screenWidth: Int,
    val screenHeight: Int,
    val content: CaptureContent?,
    val capture: CaptureFrameMetadata? = null,
    val elapsedRealtimeMs: Long = 0L,
)

interface TriggerFeature {
    val key: String
    val priority: Int

    fun isEnabled(settings: TriggerSettings): Boolean

    /**
     * 本拍是否需要拷贝图像并做 OpenCV。
     * 不需要时引擎只丢弃积压帧，避免全屏 RGBA 拷贝和 Mat 转换。
     */
    fun needsFrame(settings: TriggerSettings): Boolean = isEnabled(settings)

    fun onTick(tick: FeatureTick, settings: TriggerSettings): FeatureDecision
}
