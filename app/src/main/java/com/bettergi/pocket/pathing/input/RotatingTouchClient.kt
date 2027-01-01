package com.bettergi.pocket.pathing.input

import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.GadgetTap

/** 路线让行时切换许可批次；旧批次释放结果保持幂等。 */
internal class RotatingTouchClient(
    private val reopen: (Long?) -> TouchClient?,
) : TouchClient {
    private var current: TouchClient? = null
    private var confirmedReleased = false

    fun replace(client: TouchClient) {
        current = client
        confirmedReleased = false
    }

    override fun padHold(x: Int, y: Int): Boolean = current?.padHold(x, y) ?: false
    override fun padRelease(): Boolean = current?.padRelease() ?: false
    override fun buttonDown(id: String, x: Int, y: Int): Boolean = current?.buttonDown(id, x, y) ?: false
    override fun buttonUp(id: String): Boolean = current?.buttonUp(id) ?: false
    override val permitActive get() = current?.permitActive == true
    override fun tapReceipt(x: Int, y: Int, durationMs: Long, gadget: GadgetTap?) =
        current?.tapReceipt(x, y, durationMs, gadget) ?: DispatchReceipt.NOT_ACCEPTED
    override fun tap(x: Int, y: Int, durationMs: Long): Boolean = current?.tap(x, y, durationMs) ?: false
    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        current?.swipe(x1, y1, x2, y2, durationMs) ?: false
    override fun pinch(centerX: Int, centerY: Int, startSpan: Int, endSpan: Int, durationMs: Long): Boolean =
        current?.pinch(centerX, centerY, startSpan, endSpan, durationMs) ?: false
    override fun dragBegin(x: Int, y: Int): Boolean = current?.dragBegin(x, y) ?: false
    override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean = current?.dragStep(x, y, durationMs) ?: false
    override fun dragEnd(): Boolean = current?.dragEnd() ?: false
    override fun releaseAll(): Boolean = current?.releaseAll() ?: confirmedReleased
    override fun releaseAllAndWait(timeoutMs: Long): Boolean =
        current?.releaseAllAndWait(timeoutMs) ?: confirmedReleased

    override fun revokePermitAndRelease(timeoutMs: Long): Boolean {
        val old = current ?: return confirmedReleased
        val ok = old.revokePermitAndRelease(timeoutMs)
        current = null
        confirmedReleased = ok
        return ok
    }

    override fun reopenPermit(deadlineElapsedMs: Long?): Boolean {
        if (current != null) return true
        val next = reopen(deadlineElapsedMs) ?: return false
        current = next
        confirmedReleased = false
        return true
    }
}
