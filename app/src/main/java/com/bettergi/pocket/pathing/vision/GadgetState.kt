package com.bettergi.pocket.pathing.vision

sealed interface GadgetState {
    data object Ready : GadgetState
    data class Cooling(val seconds: Double) : GadgetState
    data object Unequipped : GadgetState
    data object Unknown : GadgetState
}

data class GadgetEvidence(
    val equipped: Boolean = false,
    val available: Boolean = false,
    val emptySlot: Boolean = false,
    // null 表示没有倒计时区域，空字符串表示尝试读取但未识别。
    val ocr: String? = null,
) {
    internal val displaySeconds = ocr?.trim()?.takeIf { NUMBER.matches(it) }?.replace(',', '.')?.toBigDecimalOrNull()
    val needsConfirmation get() = equipped && !emptySlot && displaySeconds?.signum() == 0

    fun state(): GadgetState = when {
        emptySlot && !equipped && !available && ocr == null -> GadgetState.Unequipped
        emptySlot || !equipped -> GadgetState.Unknown
        available && ocr == null -> GadgetState.Ready
        !available && displaySeconds != null && displaySeconds <= MAX_SECONDS && displaySeconds.toDouble() > 0 ->
            GadgetState.Cooling(displaySeconds.toDouble())
        else -> GadgetState.Unknown
    }

    private companion object {
        val MAX_SECONDS = 100.toBigDecimal()
        val NUMBER = Regex("[0-9]+([.,][0-9]+)?")
    }
}
