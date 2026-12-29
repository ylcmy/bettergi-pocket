package com.bettergi.pocket.input

import java.util.concurrent.CompletableFuture

sealed interface AutomationAction

data class ClickAction(
    val x: Int,
    val y: Int,
    val durationMs: Long = 50L,
) : AutomationAction

interface AutomationController {
    fun execute(session: InputSession?, action: AutomationAction): CompletableFuture<DispatchReceipt>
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
