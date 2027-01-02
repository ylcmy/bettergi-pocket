package com.bettergi.pocket.pathing.input

import android.os.Handler
import android.os.Looper
import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.GadgetTap
import com.bettergi.pocket.overlay.OverlayWindowController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal interface PassthroughOverlay {
    fun prepareArea(x1: Int, y1: Int, x2: Int, y2: Int): Boolean
    fun restore(): Unit
}

internal interface MainThreadExecutor {
    fun isMain(): Boolean
    fun postDelayed(delayMs: Long, task: () -> Unit): Boolean
}

/**
 * 地图追踪的触控先让开挡住落点的悬浮窗，再把笔画交给无障碍服务。
 * 悬浮窗状态只在主线程改；跨进程派发在工作线程等待，避免占住应用主线程。
 */
class PassthroughTouchClient internal constructor(
    private val overlay: PassthroughOverlay,
    private val delegate: TouchClient,
    private val main: MainThreadExecutor,
    private val awaitWindowUpdate: () -> Boolean,
) : TouchClient {
    constructor(
        overlay: OverlayWindowController,
        delegate: TouchClient,
    ) : this(
        overlay = object : PassthroughOverlay {
            override fun prepareArea(x1: Int, y1: Int, x2: Int, y2: Int): Boolean =
                overlay.prepareAreaPassthrough(x1, y1, x2, y2)

            override fun restore() = overlay.restoreClickPassthrough()
        },
        delegate = delegate,
        main = AndroidMainThreadExecutor(),
        awaitWindowUpdate = {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                true
            } else {
                val ready = CountDownLatch(1)
                Handler(Looper.getMainLooper()).postDelayed({ ready.countDown() }, WINDOW_UPDATE_DELAY_MS)
                try {
                    ready.await(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
            }
        },
    )

    private var holdArmed = false
    private var dragArmed = false
    private var lastDragX = 0
    private var lastDragY = 0
    private val armedButtons = HashSet<String>()

    override fun padHold(x: Int, y: Int): Boolean {
        val armed = onMain(false) {
            if (holdArmed) {
                false
            } else {
                overlay.prepareArea(x, y, x, y)
            }
        }
        val ok = delegate.padHold(x, y)
        if (armed) {
            onMain(Unit) {
                if (ok) holdArmed = true else overlay.restore()
            }
        }
        return ok
    }

    override fun padRelease(): Boolean {
        val ok = delegate.padRelease()
        onMain(Unit) {
            if (holdArmed) {
                holdArmed = false
                overlay.restore()
            }
        }
        return ok
    }

    override fun buttonDown(id: String, x: Int, y: Int): Boolean {
        val armed = onMain(false) {
            if (id in armedButtons) {
                false
            } else {
                overlay.prepareArea(x, y, x, y)
            }
        }
        val ok = delegate.buttonDown(id, x, y)
        if (armed) {
            onMain(Unit) {
                if (ok) armedButtons += id else overlay.restore()
            }
        }
        return ok
    }

    override fun buttonUp(id: String): Boolean {
        val ok = delegate.buttonUp(id)
        onMain(Unit) {
            if (armedButtons.remove(id)) overlay.restore()
        }
        return ok
    }

    override val permitActive get() = delegate.permitActive

    override fun tap(x: Int, y: Int, durationMs: Long): Boolean =
        withTapPassthrough(x, y, durationMs) { delegate.tap(x, y, durationMs) }

    override fun tapReceipt(x: Int, y: Int, durationMs: Long, gadget: GadgetTap?): DispatchReceipt {
        var receipt = DispatchReceipt.NOT_ACCEPTED
        withTapPassthrough(x, y, durationMs) {
            receipt = delegate.tapReceipt(x, y, durationMs, gadget)
            receipt == DispatchReceipt.ACCEPTED
        }
        return receipt
    }

    private inline fun withTapPassthrough(x: Int, y: Int, durationMs: Long, tap: () -> Boolean): Boolean {
        val armed = onMain(false) { overlay.prepareArea(x, y, x, y) }
        if (armed && !main.isMain() && !awaitWindowUpdate()) {
            onMain(Unit) { overlay.restore() }
            return false
        }
        var ok = false
        try {
            ok = tap()
            return ok
        } finally {
            if (armed) scheduleRestore(if (ok) durationMs + RESTORE_DELAY_MS else 0L)
        }
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val armed = onMain(false) { overlay.prepareArea(x1, y1, x2, y2) }
        val ok = delegate.swipe(x1, y1, x2, y2, durationMs)
        if (armed) {
            scheduleRestore(if (ok) durationMs + RESTORE_DELAY_MS else 0L)
        }
        return ok
    }

    override fun dragBegin(x: Int, y: Int): Boolean {
        val armed = onMain(false) {
            lastDragX = x
            lastDragY = y
            if (dragArmed) {
                false
            } else {
                overlay.prepareArea(x, y, x, y)
            }
        }
        val ok = delegate.dragBegin(x, y)
        if (armed) {
            onMain(Unit) {
                if (ok) dragArmed = true else overlay.restore()
            }
        }
        return ok
    }

    override fun pinch(
        centerX: Int,
        centerY: Int,
        startSpan: Int,
        endSpan: Int,
        durationMs: Long,
    ): Boolean {
        val radius = (maxOf(startSpan, endSpan) + 1) / 2
        val armed = onMain(false) {
            overlay.prepareArea(centerX - radius, centerY, centerX + radius, centerY)
        }
        val ok = delegate.pinch(centerX, centerY, startSpan, endSpan, durationMs)
        if (armed) {
            scheduleRestore(if (ok) durationMs + RESTORE_DELAY_MS else 0L)
        }
        return ok
    }

    override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean {
        onMain(Unit) {
            if (!dragArmed && overlay.prepareArea(lastDragX, lastDragY, x, y)) {
                dragArmed = true
            }
            lastDragX = x
            lastDragY = y
        }
        val ok = delegate.dragStep(x, y, durationMs)
        if (!ok) {
            onMain(Unit) {
                if (dragArmed) {
                    dragArmed = false
                    overlay.restore()
                }
            }
        }
        return ok
    }

    override fun dragEnd(): Boolean {
        val ok = delegate.dragEnd()
        onMain(Unit) {
            if (dragArmed) {
                dragArmed = false
                scheduleRestore(RESTORE_DELAY_MS)
            }
        }
        return ok
    }

    override fun releaseAll(): Boolean {
        val ok = delegate.releaseAll()
        onMain(Unit) { restoreHolds() }
        return ok
    }

    override fun releaseAllAndWait(timeoutMs: Long): Boolean {
        if (main.isMain()) {
            releaseAll()
            return false
        }
        var interrupted = Thread.interrupted()
        try {
            // 不占住应用主线程；实际抬手完成后再恢复悬浮窗的触摸拦截。
            val ok = delegate.releaseAllAndWait(timeoutMs)
            interrupted = Thread.interrupted() || interrupted
            return onMain(true) { restoreHolds(); true } && ok
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    override fun revokePermitAndRelease(timeoutMs: Long): Boolean {
        val start = System.nanoTime()
        val ok = delegate.revokePermitAndRelease(timeoutMs)
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val restored = onMain(false, (timeoutMs - elapsed).coerceAtLeast(0L)) {
            restoreHolds()
            true
        }
        return ok && restored
    }

    override fun reopenPermit(deadlineElapsedMs: Long?): Boolean = delegate.reopenPermit(deadlineElapsedMs)

    private fun restoreHolds() {
        var armed = armedButtons.size
        armedButtons.clear()
        if (holdArmed) {
            holdArmed = false
            armed++
        }
        if (dragArmed) {
            dragArmed = false
            armed++
        }
        repeat(armed) { overlay.restore() }
    }

    private fun scheduleRestore(delayMs: Long) {
        val restored = AtomicBoolean(false)
        val task = {
            if (restored.compareAndSet(false, true)) overlay.restore()
        }
        if (!main.postDelayed(delayMs, task)) {
            task()
        }
    }

    private fun <T> onMain(fallback: T, timeoutMs: Long = SYNC_TIMEOUT_MS, block: () -> T): T {
        if (main.isMain()) return block()
        val latch = CountDownLatch(1)
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable>()
        val posted = main.postDelayed(0L) {
            try {
                result.set(block())
            } catch (caught: Throwable) {
                error.set(caught)
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return fallback
        val completed = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) return fallback
        error.get()?.let { throw it }
        return result.get()
    }

    private class AndroidMainThreadExecutor : MainThreadExecutor {
        private val handler = Handler(Looper.getMainLooper())
        override fun isMain(): Boolean = Looper.myLooper() == Looper.getMainLooper()
        override fun postDelayed(delayMs: Long, task: () -> Unit): Boolean {
            val runnable = Runnable(task)
            return if (delayMs <= 0L) handler.post(runnable) else handler.postDelayed(runnable, delayMs)
        }
    }

    private companion object {
        const val RESTORE_DELAY_MS = 40L
        const val WINDOW_UPDATE_DELAY_MS = 64L
        const val SYNC_TIMEOUT_MS = 3000L
    }
}
