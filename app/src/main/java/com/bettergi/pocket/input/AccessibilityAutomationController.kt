package com.bettergi.pocket.input

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.bettergi.pocket.overlay.OverlayWindowController
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

class AccessibilityAutomationController internal constructor(
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    private val preparePassthrough: (Int, Int) -> Boolean,
    private val restorePassthrough: () -> Unit,
) : AutomationController {
    constructor(overlayController: OverlayWindowController) : this(
        schedule = mainScheduler(),
        preparePassthrough = overlayController::prepareClickPassthrough,
        restorePassthrough = { overlayController.restoreClickPassthrough() },
    )

    override fun execute(
        session: InputSession?,
        action: AutomationAction,
    ): CompletableFuture<DispatchReceipt> = executeInternal(session, action, null, null)

    override fun execute(
        session: InputSession?,
        action: AutomationAction,
        envelope: RealtimeActionEnvelope,
        guard: (RealtimeActionEnvelope) -> Boolean,
    ): CompletableFuture<DispatchReceipt> = executeInternal(session, action, envelope, guard)

    private fun executeInternal(
        session: InputSession?,
        action: AutomationAction,
        envelope: RealtimeActionEnvelope?,
        guard: ((RealtimeActionEnvelope) -> Boolean)?,
    ): CompletableFuture<DispatchReceipt> {
        val result = CompletableFuture<DispatchReceipt>()
        when (action) {
            is ClickAction -> executeClick(session, action, envelope, guard, result)
        }
        return result
    }

    private fun executeClick(
        session: InputSession?,
        action: ClickAction,
        envelope: RealtimeActionEnvelope?,
        guard: ((RealtimeActionEnvelope) -> Boolean)?,
        result: CompletableFuture<DispatchReceipt>,
    ) {
        if (session == null || !session.isActive()) {
            result.complete(DispatchReceipt.NOT_ACCEPTED)
            return
        }
        schedule(0L) {
            if (!session.isActive()) {
                result.complete(DispatchReceipt.NOT_ACCEPTED)
                return@schedule
            }
            if (!allows(envelope, guard)) {
                result.complete(DispatchReceipt.NOT_ACCEPTED)
                return@schedule
            }
            val armed = try {
                preparePassthrough(action.x, action.y)
            } catch (error: RuntimeException) {
                Log.w(TAG, "prepare click passthrough failed", error)
                false
            }
            val restored = AtomicBoolean(false)
            fun restore() {
                if (armed && restored.compareAndSet(false, true)) {
                    restorePassthrough()
                }
            }
            if (!session.isActive()) {
                restore()
                result.complete(DispatchReceipt.NOT_ACCEPTED)
                return@schedule
            }
            if (!allows(envelope, guard)) {
                restore()
                result.complete(DispatchReceipt.NOT_ACCEPTED)
                return@schedule
            }
            val dispatched = session.dispatch(
                InputGesture.Tap(action.x, action.y, action.durationMs),
                envelope,
            )
            dispatched.whenComplete { receipt, error ->
                val finalReceipt = if (error != null || receipt == null) {
                    DispatchReceipt.UNKNOWN
                } else {
                    receipt
                }
                if (finalReceipt == DispatchReceipt.ACCEPTED) {
                    if (armed) {
                        schedule(action.durationMs + RESTORE_TOUCH_DELAY_MS) { restore() }
                    }
                } else if (armed) {
                    schedule(0L) { restore() }
                }
                result.complete(finalReceipt)
            }
        }
    }

    private companion object {
        const val TAG = "BetterGI.Input"
        const val RESTORE_TOUCH_DELAY_MS = 40L

        fun allows(
            envelope: RealtimeActionEnvelope?,
            guard: ((RealtimeActionEnvelope) -> Boolean)?,
        ): Boolean {
            if (envelope == null || guard == null) return true
            return try {
                guard(envelope)
            } catch (_: RuntimeException) {
                false
            }
        }

        fun mainScheduler(): (Long, () -> Unit) -> Unit {
            val handler = Handler(Looper.getMainLooper())
            return { delayMs, task ->
                if (delayMs <= 0L) {
                    handler.post(Runnable(task))
                } else {
                    handler.postDelayed(Runnable(task), delayMs)
                }
            }
        }
    }
}
