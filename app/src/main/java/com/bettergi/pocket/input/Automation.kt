package com.bettergi.pocket.input

import java.util.concurrent.CompletableFuture

sealed interface AutomationAction

data class ClickAction(
    val x: Int,
    val y: Int,
    val durationMs: Long = 50L,
) : AutomationAction

data class RealtimeActionEnvelope(
    val captureSessionId: Long,
    val captureSequence: Long,
    val taskGateEpoch: Long,
    val featureKey: String,
    val capturedAtElapsedMs: Long,
    val batch: InputBatch,
)

interface AutomationController {
    fun execute(session: InputSession?, action: AutomationAction): CompletableFuture<DispatchReceipt>

    fun execute(
        session: InputSession?,
        action: AutomationAction,
        envelope: RealtimeActionEnvelope,
        guard: (RealtimeActionEnvelope) -> Boolean,
    ): CompletableFuture<DispatchReceipt> = execute(session, action)
}

object NoOpAutomationController : AutomationController {
    override fun execute(
        session: InputSession?,
        action: AutomationAction,
    ): CompletableFuture<DispatchReceipt> =
        CompletableFuture.completedFuture(DispatchReceipt.NOT_ACCEPTED)
}

interface ActionEmitter {
    fun emit(action: AutomationAction)
}
