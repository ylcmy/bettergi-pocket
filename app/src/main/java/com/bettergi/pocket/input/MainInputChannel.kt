package com.bettergi.pocket.input

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed interface InputGesture {
    val kind: String

    data class Tap(val x: Int, val y: Int, val durationMs: Long = 50L, val gadget: GadgetTap? = null) : InputGesture {
        override val kind: String = "tap"
    }

    data class PadHold(val x: Int, val y: Int) : InputGesture {
        override val kind: String = "pad_hold"
    }

    data object PadRelease : InputGesture {
        override val kind: String = "pad_release"
    }

    data class ButtonDown(val id: String, val x: Int, val y: Int) : InputGesture {
        override val kind: String = "button_down"
    }

    data class ButtonUp(val id: String) : InputGesture {
        override val kind: String = "button_up"
    }

    data class Swipe(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val durationMs: Long = 80L,
    ) : InputGesture {
        override val kind: String = "swipe"
    }

    data class Pinch(
        val centerX: Int,
        val centerY: Int,
        val startSpan: Int,
        val endSpan: Int,
        val durationMs: Long = 400L,
    ) : InputGesture {
        override val kind: String = "pinch"
    }

    data class DragBegin(val x: Int, val y: Int) : InputGesture {
        override val kind: String = "drag_begin"
    }

    data class DragStep(val x: Int, val y: Int, val durationMs: Long = 20L) : InputGesture {
        override val kind: String = "drag_step"
    }

    data object DragEnd : InputGesture {
        override val kind: String = "drag_end"
    }
}

interface InputBridge {
    fun openPermit(task: InputTask, batchId: Long): PermitGrant

    fun openPermit(task: InputTask, batchId: Long, boundPackage: String?): PermitGrant =
        openPermit(task, batchId)

    fun reopenPermit(review: PermitReview, batchId: Long): PermitGrant =
        PermitGrant(reason = "不支持前台复核")

    fun revokePermit(permit: InputPermit): Boolean

    fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean

    fun reportUnknown(permit: InputPermit, reason: String): Boolean

    fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt

    fun dispatch(
        permit: InputPermit,
        gesture: InputGesture,
        envelope: RealtimeActionEnvelope?,
    ): DispatchReceipt = dispatch(permit, gesture)
}

class InputSession internal constructor(
    val permit: InputPermit,
    private val channel: MainInputChannel,
) {
    @Volatile
    private var active = true

    @Volatile
    internal var closedWithCleanup = false

    @Volatile
    internal var closedCleanupResult: Boolean? = null

    fun isActive(): Boolean = active

    internal fun deactivate() {
        active = false
    }

    fun dispatch(gesture: InputGesture): CompletableFuture<DispatchReceipt> {
        return dispatch(gesture, null)
    }

    fun dispatch(
        gesture: InputGesture,
        envelope: RealtimeActionEnvelope?,
    ): CompletableFuture<DispatchReceipt> {
        if (!active) return CompletableFuture.completedFuture(DispatchReceipt.NOT_ACCEPTED)
        return channel.dispatch(this, gesture, envelope)
    }

    internal fun dispatchUnknown() {
        deactivate()
        channel.dispatchUnknown(this)
    }

    fun cleanup(timeoutMs: Long = DEFAULT_CLEANUP_TIMEOUT_MS): CompletableFuture<Boolean> {
        return channel.cleanup(this, timeoutMs)
    }

    fun cleanupAndWait(timeoutMs: Long = DEFAULT_CLEANUP_TIMEOUT_MS): Boolean {
        return try {
            cleanup(timeoutMs).get(timeoutMs + RESULT_GRACE_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        }
    }

    fun cancel(): CompletableFuture<Boolean> {
        deactivate()
        return channel.close(this, cleanup = true)
    }

    fun cancelAndWait(timeoutMs: Long = DEFAULT_CLEANUP_TIMEOUT_MS + RESULT_GRACE_MS): Boolean {
        return try {
            cancel().get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val DEFAULT_CLEANUP_TIMEOUT_MS = 3000L
        private const val RESULT_GRACE_MS = 1000L
    }
}

class MainInputChannel(
    private val bridge: InputBridge,
    private val batchIds: () -> Long = defaultBatchIds(),
    controlExecutor: Executor? = null,
    rpcExecutor: Executor? = null,
    private val nowElapsedMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private val ownsControl = controlExecutor == null
    private val ownsRpc = rpcExecutor == null
    private val control: Executor = controlExecutor
        ?: Executors.newSingleThreadExecutor(daemonThreads("BetterGI-InputControl"))
    private val rpc: Executor = rpcExecutor
        ?: Executors.newCachedThreadPool(daemonThreads("BetterGI-InputBridge"))
    private val lifecycle = ArrayDeque<OpenRequest>()
    private var active: InputSession? = null
    private var closing: Closing? = null
    private var opening = false
    private var inFlight: DispatchRequest? = null
    private val dispatchQueue = ArrayDeque<DispatchRequest>()

    @Volatile
    private var closed = false

    private sealed interface RpcResult<out T> {
        data class Success<T>(val value: T) : RpcResult<T>
        data class Failure(val error: Throwable) : RpcResult<Nothing>
    }

    private class OpenRequest(
        val task: InputTask,
        val boundPackage: String?,
        val result: CompletableFuture<InputSession?>,
        val review: PermitReview? = null,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    private class DispatchRequest(
        val session: InputSession,
        val gesture: InputGesture,
        val envelope: RealtimeActionEnvelope?,
        val result: CompletableFuture<DispatchReceipt>,
    )

    private class Closing(
        val session: InputSession,
        val cleanupRequested: Boolean,
        val result: CompletableFuture<Boolean>,
    ) {
        val waiters = ArrayList<CompletableFuture<Boolean>>().apply { add(result) }
        var revokeDone = false
        var cleanupStarted = false
        var cleanupDone = !cleanupRequested
        var cleanupResult = true
        var reportStarted = false
        var reportInFlight = false
    }

    internal fun reopen(review: PermitReview): InputSession? {
        val request = OpenRequest(InputTask.PATHING, review.previous.packageName, CompletableFuture(), review)
        val session = awaitOpen(request) ?: return null
        if (!request.expired()) return session
        session.cancel()
        return null
    }

    private fun OpenRequest.expired(): Boolean =
        cancelled.get() || (review != null && nowElapsedMs() >= review.deadlineElapsedMs)

    fun open(
        task: InputTask,
        timeoutMs: Long = OPEN_TIMEOUT_MS,
    ): InputSession? = open(task, null, timeoutMs)

    fun open(
        task: InputTask,
        boundPackage: String?,
        timeoutMs: Long = OPEN_TIMEOUT_MS,
    ): InputSession? = awaitOpen(OpenRequest(task, boundPackage, CompletableFuture()), timeoutMs)

    private fun awaitOpen(request: OpenRequest, timeoutMs: Long = OPEN_TIMEOUT_MS): InputSession? {
        if (closed || request.expired()) return null
        control.execute { submitOpen(request) }
        return try {
            val wait = request.review?.let { it.deadlineElapsedMs - nowElapsedMs() } ?: timeoutMs
            request.result.get(wait, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            synchronized(request) {
                if (request.result.isDone) request.result.getNow(null) else {
                    request.cancelled.set(true)
                    null
                }
            }
        } catch (_: InterruptedException) {
            val late = synchronized(request) {
                if (request.result.isDone) {
                    request.result.getNow(null)
                } else {
                    request.cancelled.set(true)
                    null
                }
            }
            late?.cancel()
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        }
    }

    internal fun dispatch(
        session: InputSession,
        gesture: InputGesture,
        envelope: RealtimeActionEnvelope? = null,
    ): CompletableFuture<DispatchReceipt> {
        val result = CompletableFuture<DispatchReceipt>()
        if (closed || !session.isActive()) {
            result.complete(DispatchReceipt.NOT_ACCEPTED)
            return result
        }
        control.execute {
            if (closed || !session.isActive() || active !== session || closing != null || opening) {
                result.complete(DispatchReceipt.NOT_ACCEPTED)
            } else {
                dispatchQueue.addLast(DispatchRequest(session, gesture, envelope, result))
                pumpDispatches()
            }
        }
        return result
    }

    internal fun cleanup(
        session: InputSession,
        timeoutMs: Long,
    ): CompletableFuture<Boolean> {
        val result = CompletableFuture<Boolean>()
        if (closed) {
            result.complete(false)
            return result
        }
        control.execute {
            val currentClosing = closing
            if (currentClosing?.session === session && currentClosing.cleanupRequested) {
                currentClosing.waiters += result
                return@execute
            }
            if (session.closedWithCleanup && session.closedCleanupResult != null) {
                result.complete(session.closedCleanupResult == true)
                return@execute
            }
            val scope = session.permit.batch
            submitRpc(
                action = { bridge.releaseBatch(scope, timeoutMs) },
                onFailure = { false },
            ) { value ->
                session.closedCleanupResult = value
                result.complete(value)
            }
        }
        return result
    }

    internal fun close(
        session: InputSession,
        cleanup: Boolean,
    ): CompletableFuture<Boolean> {
        val result = CompletableFuture<Boolean>()
        if (closed) {
            result.complete(false)
            return result
        }
        control.execute {
            when {
                active === session && closing == null -> {
                    startClosing(session, cleanup, result)
                }
                closing?.session === session -> {
                    closing?.waiters?.add(result)
                }
                session.closedWithCleanup -> {
                    result.complete(session.closedCleanupResult == true)
                }
                else -> result.complete(true)
            }
        }
        return result
    }

    fun close() {
        closed = true
        if (ownsControl) (control as? ExecutorService)?.shutdownNow()
        if (ownsRpc) (rpc as? ExecutorService)?.shutdownNow()
    }

    private fun submitOpen(request: OpenRequest) {
        if (closed || request.expired() || (request.review != null && active != null)) {
            request.result.complete(null)
            return
        }
        val current = active
        if (current != null && closing == null && !opening &&
            current.isActive() && current.permit.task == request.task &&
            (request.boundPackage == null || current.permit.packageName == request.boundPackage)
        ) {
            request.result.complete(current)
            return
        }
        lifecycle.addLast(request)
        if (current != null && closing == null) {
            current.deactivate()
            startClosing(current, cleanup = true, result = CompletableFuture())
        } else {
            pumpLifecycle()
        }
    }

    private fun pumpLifecycle() {
        if (closed || opening || closing != null || active != null) return
        while (lifecycle.isNotEmpty()) {
            val request = lifecycle.removeFirst()
            if (request.expired()) {
                request.result.complete(null)
                continue
            }
            opening = true
            val batchId = batchIds()
            submitRpc(
                action = {
                    if (request.expired()) {
                        PermitGrant(reason = "许可申请已取消")
                    } else if (request.review != null) {
                        bridge.reopenPermit(request.review, batchId)
                    } else if (request.boundPackage == null) {
                        bridge.openPermit(request.task, batchId)
                    } else {
                        bridge.openPermit(request.task, batchId, request.boundPackage)
                    }
                },
                onFailure = { PermitGrant(reason = "桥接不可用") },
            ) { grant ->
                val permit = grant.permit
                val invalid = request.expired() ||
                    permit == null ||
                    permit.task != request.task ||
                    (request.review != null && permit.connectionId != request.review.previous.connectionId) ||
                    (request.boundPackage != null && permit.packageName != request.boundPackage)
                if (invalid) {
                    if (permit == null) finishOpen(request, null) else revokeUnexposed(request, permit)
                    return@submitRpc
                }
                val session = InputSession(permit, this)
                val exposed = synchronized(request) {
                    if (request.expired()) {
                        false
                    } else {
                        active = session
                        opening = false
                        request.result.complete(session)
                        true
                    }
                }
                if (exposed) {
                    pumpLifecycle()
                } else {
                    revokeUnexposed(request, permit)
                }
            }
            return
        }
    }

    private fun revokeUnexposed(request: OpenRequest, permit: InputPermit) {
        submitRpc(
            action = { bridge.revokePermit(permit) },
            onFailure = { false },
        ) { finishOpen(request, null) }
    }

    private fun finishOpen(request: OpenRequest, session: InputSession?) {
        opening = false
        request.result.complete(session)
        pumpLifecycle()
    }

    private fun startClosing(
        session: InputSession,
        cleanup: Boolean,
        result: CompletableFuture<Boolean>,
        unknownReason: String? = null,
    ) {
        if (closing != null) {
            result.complete(false)
            return
        }
        session.deactivate()
        if (active === session) active = null
        while (dispatchQueue.isNotEmpty()) {
            dispatchQueue.removeFirst().result.complete(DispatchReceipt.NOT_ACCEPTED)
        }
        val state = Closing(session, cleanup, result)
        closing = state
        if (unknownReason != null) {
            state.reportStarted = true
            state.reportInFlight = true
            submitRpc(
                action = { bridge.reportUnknown(session.permit, unknownReason) },
                onFailure = { false },
            ) {
                state.reportInFlight = false
                state.revokeDone = true
                startCleanupIfNeeded(state)
                finishClosingIfReady(state)
            }
        } else {
            submitRpc(
                action = { bridge.revokePermit(session.permit) },
                onFailure = { false },
            ) {
                state.revokeDone = true
                startCleanupIfNeeded(state)
                finishClosingIfReady(state)
            }
        }
    }

    private fun startCleanupIfNeeded(state: Closing) {
        if (!state.cleanupRequested || state.cleanupStarted || !state.revokeDone) return
        state.cleanupStarted = true
        submitRpc(
            action = { bridge.releaseBatch(state.session.permit.batch, CLEANUP_TIMEOUT_MS) },
            onFailure = { false },
        ) { ok ->
            state.cleanupResult = ok
            state.cleanupDone = true
            finishClosingIfReady(state)
        }
    }

    private fun finishClosingIfReady(state: Closing) {
        if (closing !== state) return
        if (!state.revokeDone || !state.cleanupDone || state.reportInFlight || inFlight != null) return
        closing = null
        state.session.closedWithCleanup = state.cleanupRequested
        state.session.closedCleanupResult = if (state.cleanupRequested) state.cleanupResult else null
        val result = state.cleanupResult
        state.waiters.forEach { it.complete(result) }
        pumpLifecycle()
    }

    private fun pumpDispatches() {
        if (closed || opening || closing != null || inFlight != null) return
        val session = active ?: return
        while (dispatchQueue.isNotEmpty()) {
            val request = dispatchQueue.removeFirst()
            if (!request.session.isActive() || request.session !== session) {
                request.result.complete(DispatchReceipt.NOT_ACCEPTED)
                continue
            }
            inFlight = request
            submitRpc(
                action = { bridge.dispatch(request.session.permit, request.gesture, request.envelope) },
                onFailure = { DispatchReceipt.UNKNOWN },
            ) { result ->
                inFlight = null
                val gadget = (request.gesture as? InputGesture.Tap)?.gadget
                val receipt = if (result == DispatchReceipt.ACCEPTED && gadget != null && gadget.dispatchedAtMs == null) {
                    DispatchReceipt.UNKNOWN
                } else result
                handleDispatchFinished(request.session, receipt)
                request.result.complete(receipt)
            }
            return
        }
    }

    internal fun dispatchUnknown(session: InputSession) {
        control.execute { handleDispatchFinished(session, DispatchReceipt.UNKNOWN) }
    }

    private fun handleDispatchFinished(
        session: InputSession,
        receipt: DispatchReceipt,
    ) {
        val state = closing
        if (receipt == DispatchReceipt.UNKNOWN) {
            session.deactivate()
            if (state?.session === session) {
                if (!state.reportStarted) {
                    state.reportStarted = true
                    state.reportInFlight = true
                    submitRpc(
                        action = { bridge.reportUnknown(session.permit, "派发结果未知") },
                        onFailure = { false },
                    ) {
                        state.reportInFlight = false
                        finishClosingIfReady(state)
                    }
                } else {
                    finishClosingIfReady(state)
                }
            } else if (active === session) {
                startClosing(
                    session,
                    cleanup = true,
                    result = CompletableFuture(),
                    unknownReason = "派发结果未知",
                )
            }
            return
        }
        if (state?.session === session) {
            finishClosingIfReady(state)
            return
        }
        if (receipt == DispatchReceipt.NOT_ACCEPTED) {
            session.deactivate()
            if (active === session && closing == null) {
                startClosing(
                    session,
                    cleanup = true,
                    result = CompletableFuture(),
                )
            }
            return
        }
        pumpDispatches()
    }

    private fun <T> submitRpc(
        action: () -> T,
        onFailure: () -> T,
        onResult: (T) -> Unit,
    ) {
        if (closed) return
        rpc.execute {
            val result: RpcResult<T> = try {
                RpcResult.Success(action())
            } catch (error: Throwable) {
                RpcResult.Failure(error)
            }
            if (!closed) {
                control.execute {
                    if (closed) return@execute
                    val value = when (result) {
                        is RpcResult.Success -> result.value
                        is RpcResult.Failure -> onFailure()
                    }
                    onResult(value)
                }
            }
        }
    }

    private companion object {
        const val OPEN_TIMEOUT_MS = 3500L
        const val CLEANUP_TIMEOUT_MS = InputSession.DEFAULT_CLEANUP_TIMEOUT_MS
        val nextBatch = AtomicLong(System.currentTimeMillis())

        fun defaultBatchIds(): () -> Long = { nextBatch.getAndIncrement() }

        fun daemonThreads(prefix: String): ThreadFactory = ThreadFactory { runnable ->
            Thread(runnable, "$prefix-${Thread.currentThread().name}").apply { isDaemon = true }
        }
    }
}
