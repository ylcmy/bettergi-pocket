package com.bettergi.pocket.pathing.vision

import org.opencv.core.Mat

data class MotionEvidence(val matches: Set<MotionStatus>, val transitioning: Boolean)

enum class AnomalyCloseKind { Cooking, Close, Back }

data class AnomalyCloseTarget(val kind: AnomalyCloseKind, val x: Int, val y: Int, val score: Double)

enum class MotionStatus {
    Unknown,
    Ground,
    Climb,
    Fly,
    Swim,
}

/**
 * 手机画面识别。模板还没标定前用 [UnavailablePathingVision]，相关分支不会误触发。
 */
interface PathingVision {
    val motionAvailable: Boolean get() = false

    fun motionEvidence(frame: Mat): MotionEvidence? = null

    fun motionStatus(frame: Mat): MotionStatus {
        if (!motionAvailable || !isInMainUi(frame)) return MotionStatus.Unknown
        val evidence = motionEvidence(frame) ?: return MotionStatus.Unknown
        if (evidence.transitioning) return MotionStatus.Unknown
        return evidence.matches.singleOrNull() ?: MotionStatus.Unknown
    }

    fun isInMainUi(frame: Mat): Boolean

    fun isInBigMap(frame: Mat): Boolean

    /** 仅由已标定的异常控件提供，地图模板不参与。 */
    fun calibratedCloseControl(frame: Mat): AnomalyCloseTarget? = null

    fun isCookingPage(frame: Mat): Boolean = false

    fun anomalyCloseTarget(frame: Mat): AnomalyCloseTarget? {
        val target = calibratedCloseControl(frame) ?: return null
        if (isInBigMap(frame) || isInMainUi(frame)) return null
        return when (target.kind) {
            AnomalyCloseKind.Cooking -> target.takeIf { isCookingPage(frame) }
            AnomalyCloseKind.Close, AnomalyCloseKind.Back ->
                target.takeUnless { isCookingPage(frame) || inDialogue(frame) }
        }
    }

    fun inDialogue(frame: Mat): Boolean

    /** 对话选项里优先点最后一个。没有则返回 null。 */
    fun lastDialogueOption(frame: Mat): Pair<Int, Int>?

    fun zhongliSkillVisible(frame: Mat): Boolean

    /** 小道具 CD 秒数。无法识别时返回 null，按没有 CD 处理。 */
    fun gadgetCooldownSeconds(frame: Mat): Double?
}

object UnavailablePathingVision : PathingVision {
    override fun isInMainUi(frame: Mat) = false
    override fun isInBigMap(frame: Mat) = false
    override fun inDialogue(frame: Mat) = false
    override fun lastDialogueOption(frame: Mat) = null
    override fun zhongliSkillVisible(frame: Mat) = false
    override fun gadgetCooldownSeconds(frame: Mat) = null
}
