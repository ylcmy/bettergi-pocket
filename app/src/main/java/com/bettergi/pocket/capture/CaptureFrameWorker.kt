package com.bettergi.pocket.capture

import android.os.Handler
import android.os.HandlerThread

internal class CaptureFrameWorker(
    private val threadName: String = "BetterGI-CaptureFrames",
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var closed = false

    fun handler(): Handler {
        check(!closed) { "capture frame worker is closed" }
        return handler ?: Handler(
            HandlerThread(threadName).apply { start() }.also { thread = it }.looper,
        ).also { handler = it }
    }

    fun handlerOrNull(): Handler? = if (closed) null else handler

    fun removeCallbacks(runnable: Runnable) {
        handler?.removeCallbacks(runnable)
    }

    fun isAlive(): Boolean = thread?.isAlive == true

    fun close() {
        if (closed) return
        closed = true
        val currentHandler = handler
        val currentThread = thread
        handler = null
        currentHandler?.removeCallbacksAndMessages(null)
        currentThread?.quitSafely()
        if (currentThread != null && currentThread !== Thread.currentThread()) {
            try {
                currentThread.join(CLOSE_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private companion object {
        const val CLOSE_JOIN_TIMEOUT_MS = 1_000L
    }
}
