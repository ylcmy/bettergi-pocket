package com.bettergi.pocket.pathing.input

import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.GadgetTap
import com.bettergi.pocket.input.InputGesture
import com.bettergi.pocket.input.InputSession
import java.util.concurrent.TimeUnit

/** 主进程侧的会话触控客户端，经有序通道转到 `:a11y` 进程的 [com.bettergi.pocket.input.GestureComposer]。 */
class AccessibilityTouchClient(
    private val session: InputSession,
) : TouchClient {
    override fun padHold(x: Int, y: Int): Boolean = dispatch(InputGesture.PadHold(x, y))

    override fun padRelease(): Boolean = dispatch(InputGesture.PadRelease)

    override fun buttonDown(id: String, x: Int, y: Int): Boolean =
        dispatch(InputGesture.ButtonDown(id, x, y))

    override fun buttonUp(id: String): Boolean = dispatch(InputGesture.ButtonUp(id))

    override val permitActive get() = session.isActive()

    override fun tapReceipt(x: Int, y: Int, durationMs: Long, gadget: GadgetTap?) =
        receipt(InputGesture.Tap(x, y, durationMs, gadget))

    override fun tap(x: Int, y: Int, durationMs: Long): Boolean =
        dispatch(InputGesture.Tap(x, y, durationMs))

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        dispatch(InputGesture.Swipe(x1, y1, x2, y2, durationMs))

    override fun dragBegin(x: Int, y: Int): Boolean = dispatch(InputGesture.DragBegin(x, y))

    override fun pinch(centerX: Int, centerY: Int, startSpan: Int, endSpan: Int, durationMs: Long): Boolean =
        dispatch(InputGesture.Pinch(centerX, centerY, startSpan, endSpan, durationMs))

    override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean =
        dispatch(InputGesture.DragStep(x, y, durationMs))

    override fun dragEnd(): Boolean = dispatch(InputGesture.DragEnd)

    override fun releaseAll(): Boolean = session.cleanupAndWait()

    override fun releaseAllAndWait(timeoutMs: Long): Boolean = session.cleanupAndWait(timeoutMs)

    override fun revokePermitAndRelease(timeoutMs: Long): Boolean = session.cancelAndWait(timeoutMs)

    override fun reopenPermit(deadlineElapsedMs: Long?): Boolean = false

    private fun dispatch(gesture: InputGesture): Boolean = receipt(gesture) == DispatchReceipt.ACCEPTED

    private fun receipt(gesture: InputGesture): DispatchReceipt {
        return try {
            session.dispatch(gesture).get(RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            session.dispatchUnknown()
            if (error is InterruptedException) Thread.currentThread().interrupt()
            DispatchReceipt.UNKNOWN
        }
    }

    private companion object {
        const val RESULT_TIMEOUT_MS = 4500L
    }
}
