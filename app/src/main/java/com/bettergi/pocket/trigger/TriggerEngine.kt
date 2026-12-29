package com.bettergi.pocket.trigger

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureSessionSnapshot
import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.capture.ScreenCaptureController
import com.bettergi.pocket.input.AutomationController
import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.InputSession
import com.bettergi.pocket.input.InputTask
import com.bettergi.pocket.input.MainInputChannel
import com.bettergi.pocket.input.RealtimeActionEnvelope
import com.bettergi.pocket.input.sharedInputChannel
import com.bettergi.pocket.pathing.TaskGate
import com.bettergi.pocket.pathing.TaskGateSnapshot
import com.bettergi.pocket.recognition.CaptureContent
import com.bettergi.pocket.settings.TriggerSettings
import com.bettergi.pocket.settings.TriggerSettingsRepository
import java.util.concurrent.atomic.AtomicLong

internal interface TriggerSettingsSource {
    fun get(): TriggerSettings
    fun addListener(listener: (TriggerSettings) -> Unit)
    fun removeListener(listener: (TriggerSettings) -> Unit)
}

internal interface TriggerCaptureSource {
    fun isRunning(): Boolean
    fun discardLatestImages()
    fun acquireLatestBgr(): CapturedBgrFrame?
    fun capturedSize(): Pair<Int, Int>?
    fun snapshot(): CaptureSessionSnapshot? = null
}

internal interface TriggerScheduler {
    fun post(delayMs: Long, task: () -> Unit): Boolean
    fun cancel()
    fun release()
}

class TriggerEngine internal constructor(
    private val settingsSource: TriggerSettingsSource,
    private val captureSource: TriggerCaptureSource,
    private val features: List<TriggerFeature>,
    private val actionController: AutomationController,
    private val inputChannel: MainInputChannel,
    private val scheduler: TriggerScheduler,
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val taskGateSnapshot: () -> TaskGateSnapshot = { TaskGate.snapshot() },
) {
    constructor(
        settingsRepository: TriggerSettingsRepository,
        captureController: ScreenCaptureController,
        features: List<TriggerFeature>,
        actionController: AutomationController,
    ) : this(
        settingsSource = object : TriggerSettingsSource {
            override fun get(): TriggerSettings = settingsRepository.get()
            override fun addListener(listener: (TriggerSettings) -> Unit) =
                settingsRepository.addListener(listener)
            override fun removeListener(listener: (TriggerSettings) -> Unit) =
                settingsRepository.removeListener(listener)
        },
        captureSource = object : TriggerCaptureSource {
            override fun isRunning(): Boolean = captureController.isRunning()
            override fun discardLatestImages() = captureController.discardLatestImages()
            override fun acquireLatestBgr(): CapturedBgrFrame? = captureController.acquireLatestBgr()
            override fun capturedSize(): Pair<Int, Int>? = captureController.capturedSize()
            override fun snapshot(): CaptureSessionSnapshot = captureController.snapshot()
        },
        features = features,
        actionController = actionController,
        inputChannel = sharedInputChannel,
        scheduler = AndroidTriggerScheduler(),
    )

    private class PendingAction(
        val id: Long,
        val featureKey: String,
        val session: InputSession,
        val settings: TriggerSettings,
        val taskGateEpoch: Long,
        val captureSessionId: Long,
        val cooldownKey: String,
        val cooldownMs: Long,
    )

    private data class ReadyFrame(
        val metadata: CaptureFrameMetadata,
        val captured: CapturedBgrFrame?,
    )

    private val sessionLock = Any()
    private val stateLock = Any()
    private val lifecycleGeneration = AtomicLong(0L)
    private val pendingActions = HashMap<String, PendingAction>()
    private val cooldownUntilMs = HashMap<String, Long>()
    private var nextRequestId = 0L

    @Volatile
    private var running = false

    @Volatile
    private var session: InputSession? = null

    @Volatile
    private var sessionFeatureKey: String? = null

    @Volatile
    private var sessionSettings: TriggerSettings? = null

    private var observedGateEpoch: Long? = null
    private var requiredArrivalAfterMs = Long.MIN_VALUE
    private var lastConsumedSessionId: Long? = null
    private var lastConsumedSequence = 0L

    private val settingsListener: (TriggerSettings) -> Unit = { settings ->
        val current = session
        if (current != null && settings != sessionSettings) {
            lifecycleGeneration.incrementAndGet()
            cancelSession()
        }
    }

    private val taskGateListener: (TaskGateSnapshot) -> Unit = {
        lifecycleGeneration.incrementAndGet()
        cancelSession()
    }

    init {
        settingsSource.addListener(settingsListener)
        TaskGate.addListener(taskGateListener)
    }

    fun start() {
        if (running) return
        running = true
        scheduler.post(0L, ::tick)
    }

    fun stop() {
        running = false
        lifecycleGeneration.incrementAndGet()
        cancelSession()
        scheduler.cancel()
    }

    fun onInputUnavailable() {
        lifecycleGeneration.incrementAndGet()
        cancelSession()
    }

    fun release() {
        stop()
        settingsSource.removeListener(settingsListener)
        TaskGate.removeListener(taskGateListener)
        scheduler.release()
    }

    private fun tick() {
        if (!running) return
        val gate = taskGateSnapshot()
        observeTaskGate(gate)
        if (gate.exclusiveRunning) {
            lifecycleGeneration.incrementAndGet()
            cancelSession()
            scheduler.post(WAIT_CAPTURE_MS) { tick() }
            return
        }
        val settings = settingsSource.get()
        if (!settings.screenShareEnabled) {
            stop()
            return
        }
        if (!captureSource.isRunning()) {
            lifecycleGeneration.incrementAndGet()
            cancelSession()
            scheduler.post(WAIT_CAPTURE_MS) { tick() }
            return
        }
        val enabled = orderedEnabled(settings)
        if (enabled.isEmpty()) {
            lifecycleGeneration.incrementAndGet()
            cancelSession()
            captureSource.discardLatestImages()
            scheduler.post(TICK_INTERVAL_MS) { tick() }
            return
        }

        val key = keyOf(enabled)
        val activeSession = acquireSession(key, settings)
        val needFrame = enabled.any { it.needsFrame(settings) }
        val ready = prepareFrame(needFrame, gate) ?: run {
            if (running) scheduler.post(TICK_INTERVAL_MS) { tick() }
            return
        }

        var decision: FeatureDecision = FeatureDecision.Miss
        var hitFeature: TriggerFeature? = null
        var content: CaptureContent? = null
        try {
            if (needFrame) {
                val captured = ready.captured
                    ?: error("missing captured frame for frame-based tick")
                content = CaptureContent.fromBgr(
                    captured.bgr,
                    captured.width,
                    captured.height,
                )
            }
            val tick = FeatureTick(
                screenWidth = ready.metadata.width,
                screenHeight = ready.metadata.height,
                content = content,
                capture = ready.metadata,
                elapsedRealtimeMs = elapsedRealtimeMs(),
            )
            for (feature in enabled) {
                val next = feature.onTick(tick, settings)
                if (next !is FeatureDecision.Miss) {
                    hitFeature = feature
                    decision = next
                    break
                }
                if (!isFrameStillCurrent(ready.metadata, gate.epoch)) break
            }
        } catch (error: Exception) {
            Log.e(TAG, "recognize frame failed", error)
            hitFeature = null
            decision = FeatureDecision.Miss
        } finally {
            if (content != null) {
                content.close()
            } else {
                ready.captured?.bgr?.release()
            }
        }

        val feature = hitFeature
        if (feature != null && decision is FeatureDecision.RequestAction) {
            submit(
                feature = feature,
                decision = decision,
                metadata = ready.metadata,
                settings = settings,
                gate = gate,
                activeSession = activeSession,
            )
        }
        if (running) {
            scheduler.post(TICK_INTERVAL_MS) { tick() }
        }
    }

    private fun prepareFrame(
        needFrame: Boolean,
        gate: TaskGateSnapshot,
    ): ReadyFrame? {
        val captured = if (needFrame) captureSource.acquireLatestBgr() else null
        if (needFrame && captured == null) return null
        val snapshot = captureSource.snapshot()
        val metadata = captured?.let {
            CaptureFrameMetadata(
                sessionId = it.sessionId,
                sequence = it.sequence,
                arrivalElapsedMs = it.arrivalElapsedMs,
                width = it.width,
                height = it.height,
            )
        } ?: snapshot?.lastFrame
        if (metadata == null) {
            captured?.bgr?.release()
            return null
        }
        if (!acceptFrame(metadata, snapshot, gate)) {
            captured?.bgr?.release()
            return null
        }
        return ReadyFrame(metadata, captured)
    }

    private fun acceptFrame(
        metadata: CaptureFrameMetadata,
        snapshot: CaptureSessionSnapshot?,
        gate: TaskGateSnapshot,
    ): Boolean {
        if (gate.exclusiveRunning || gate.epoch != observedGateEpoch) return false
        if (!running || !captureSource.isRunning()) return false
        if (metadata.sequence <= 0L) return false
        if (snapshot != null) {
            if (!snapshot.running) return false
            val currentSession = snapshot.session ?: return false
            val latest = snapshot.lastFrame ?: return false
            if (metadata.sessionId != currentSession.sessionId) return false
            if (latest.sessionId != metadata.sessionId) return false
            if (latest.sequence < metadata.sequence) return false
        }
        if (metadata.sessionId != lastConsumedSessionId) {
            lastConsumedSessionId = metadata.sessionId
            lastConsumedSequence = 0L
        }
        if (metadata.sequence <= lastConsumedSequence) return false
        lastConsumedSequence = metadata.sequence

        if (metadata.arrivalElapsedMs <= requiredArrivalAfterMs) return false
        val now = elapsedRealtimeMs()
        if (now < metadata.arrivalElapsedMs) return false
        if (now - metadata.arrivalElapsedMs > MAX_ACTION_AGE_MS) return false
        val latestSequence = snapshot?.lastFrame?.sequence
        if (latestSequence != null && latestSequence > metadata.sequence) return false
        return true
    }

    private fun isFrameStillCurrent(
        metadata: CaptureFrameMetadata,
        gateEpoch: Long,
    ): Boolean {
        if (!running || !captureSource.isRunning()) return false
        val gate = taskGateSnapshot()
        if (gate.exclusiveRunning || gate.epoch != gateEpoch) return false
        val now = elapsedRealtimeMs()
        if (now < metadata.arrivalElapsedMs || now - metadata.arrivalElapsedMs > MAX_ACTION_AGE_MS) {
            return false
        }
        val snapshot = captureSource.snapshot() ?: return true
        if (!snapshot.running) return false
        val currentSession = snapshot.session ?: return false
        val latest = snapshot.lastFrame ?: return false
        return currentSession.sessionId == metadata.sessionId &&
            latest.sessionId == metadata.sessionId &&
            latest.sequence == metadata.sequence
    }

    private fun submit(
        feature: TriggerFeature,
        decision: FeatureDecision.RequestAction,
        metadata: CaptureFrameMetadata,
        settings: TriggerSettings,
        gate: TaskGateSnapshot,
        activeSession: InputSession?,
    ) {
        if (activeSession == null || !activeSession.isActive() || session !== activeSession) return
        if (!isFrameStillCurrent(metadata, gate.epoch)) return
        val currentSettings = settingsSource.get()
        if (!running || currentSettings != settings || !currentSettings.screenShareEnabled) return
        if (!feature.isEnabled(currentSettings)) return
        val currentGate = taskGateSnapshot()
        if (currentGate.exclusiveRunning || currentGate.epoch != gate.epoch) return
        val currentSnapshot = captureSource.snapshot()
        if (currentSnapshot != null && (
                !currentSnapshot.running ||
                    currentSnapshot.session?.sessionId != metadata.sessionId ||
                    currentSnapshot.lastFrame?.sequence != metadata.sequence
                )
        ) {
            return
        }
        val now = elapsedRealtimeMs()
        if (now < metadata.arrivalElapsedMs || now - metadata.arrivalElapsedMs > MAX_ACTION_AGE_MS) {
            return
        }

        val cooldownKey = cooldownKey(feature, decision)
        val pending = synchronized(stateLock) {
            if (pendingActions.containsKey(feature.key)) return
            val coolingUntil = cooldownUntilMs[cooldownKey]
            if (decision.cooldownMs > 0L && coolingUntil != null && now < coolingUntil) return
            val item = PendingAction(
                id = ++nextRequestId,
                featureKey = feature.key,
                session = activeSession,
                settings = settings,
                taskGateEpoch = gate.epoch,
                captureSessionId = metadata.sessionId,
                cooldownKey = cooldownKey,
                cooldownMs = decision.cooldownMs,
            )
            pendingActions[feature.key] = item
            item
        }
        val envelope = RealtimeActionEnvelope(
            captureSessionId = metadata.sessionId,
            captureSequence = metadata.sequence,
            taskGateEpoch = gate.epoch,
            featureKey = feature.key,
            capturedAtElapsedMs = metadata.arrivalElapsedMs,
            batch = activeSession.permit.batch,
        )
        val future = try {
            actionController.execute(
                activeSession,
                decision.action,
                envelope,
                guard = { candidate ->
                    allowsEnvelope(candidate, feature, settings, activeSession)
                },
            )
        } catch (error: Exception) {
            Log.w(TAG, "submit realtime action failed", error)
            clearPendingIfCurrent(pending)
            return
        }
        future.whenComplete { receipt, error ->
            val accepted = error == null && receipt == DispatchReceipt.ACCEPTED
            val current = clearPendingIfCurrent(pending)
            if (accepted && current && isPendingStillCurrent(pending) && pending.cooldownMs > 0L) {
                val until = elapsedRealtimeMs() + pending.cooldownMs
                synchronized(stateLock) {
                    val previous = cooldownUntilMs[pending.cooldownKey] ?: Long.MIN_VALUE
                    if (until > previous) cooldownUntilMs[pending.cooldownKey] = until
                }
            }
        }
    }

    private fun clearPendingIfCurrent(pending: PendingAction): Boolean = synchronized(stateLock) {
        if (pendingActions[pending.featureKey]?.id == pending.id) {
            pendingActions.remove(pending.featureKey)
            true
        } else {
            false
        }
    }

    private fun isPendingStillCurrent(pending: PendingAction): Boolean {
        if (!running || session !== pending.session || !pending.session.isActive()) return false
        if (!captureSource.isRunning()) return false
        val gate = taskGateSnapshot()
        if (gate.exclusiveRunning || gate.epoch != pending.taskGateEpoch) return false
        val settings = settingsSource.get()
        if (settings != pending.settings || !settings.screenShareEnabled) return false
        val feature = featuresByKey()[pending.featureKey] ?: return false
        if (!feature.isEnabled(settings)) return false
        val snapshot = captureSource.snapshot() ?: return true
        return snapshot.running && snapshot.session?.sessionId == pending.captureSessionId
    }

    private fun allowsEnvelope(
        envelope: RealtimeActionEnvelope,
        feature: TriggerFeature,
        settings: TriggerSettings,
        expectedSession: InputSession,
    ): Boolean {
        if (!running || session !== expectedSession || !expectedSession.isActive()) return false
        if (envelope.batch != expectedSession.permit.batch) return false
        val gate = taskGateSnapshot()
        if (gate.exclusiveRunning || gate.epoch != envelope.taskGateEpoch) return false
        val currentSettings = settingsSource.get()
        if (!currentSettings.screenShareEnabled || currentSettings != settings) return false
        if (!feature.isEnabled(currentSettings)) return false
        if (!captureSource.isRunning()) return false
        val now = elapsedRealtimeMs()
        if (now < envelope.capturedAtElapsedMs || now - envelope.capturedAtElapsedMs > MAX_ACTION_AGE_MS) {
            return false
        }
        val snapshot = captureSource.snapshot() ?: return true
        if (!snapshot.running) return false
        val currentSession = snapshot.session ?: return false
        val latest = snapshot.lastFrame ?: return false
        return currentSession.sessionId == envelope.captureSessionId &&
            latest.sessionId == envelope.captureSessionId &&
            latest.sequence == envelope.captureSequence
    }

    private fun observeTaskGate(gate: TaskGateSnapshot) {
        if (observedGateEpoch == gate.epoch) return
        observedGateEpoch = gate.epoch
        lastConsumedSessionId = null
        lastConsumedSequence = 0L
        requiredArrivalAfterMs = if (gate.exclusiveRunning) {
            Long.MIN_VALUE
        } else {
            gate.exclusiveExitedAtElapsedMs ?: Long.MIN_VALUE
        }
    }

    private fun cooldownKey(
        feature: TriggerFeature,
        decision: FeatureDecision.RequestAction,
    ): String = if (decision.cooldownKey.isBlank()) {
        feature.key
    } else {
        "${feature.key}:${decision.cooldownKey}"
    }

    private fun orderedEnabled(settings: TriggerSettings): List<TriggerFeature> =
        features.filter { it.isEnabled(settings) }
            .sortedWith(compareBy<TriggerFeature> { it.priority }.thenBy { it.key })

    private fun acquireSession(
        key: String,
        settings: TriggerSettings,
    ): InputSession? {
        val existing = session
        if (existing != null && existing.isActive() && sessionFeatureKey == key &&
            sessionSettings == settings
        ) {
            return existing
        }
        val generation = lifecycleGeneration.get()
        if (existing != null) cancelSession(existing)
        val opened = inputChannel.open(InputTask.REALTIME) ?: return null
        synchronized(sessionLock) {
            if (!running || lifecycleGeneration.get() != generation || taskGateSnapshot().exclusiveRunning) {
                opened.cancel()
                return null
            }
            session = opened
            sessionFeatureKey = key
            sessionSettings = settings
            return opened
        }
    }

    private fun cancelSession(expected: InputSession? = null) {
        val cancelled: InputSession?
        synchronized(sessionLock) {
            val current = session
            if (expected != null && current !== expected) return
            cancelled = current
            session = null
            sessionFeatureKey = null
            sessionSettings = null
        }
        cancelled?.cancel()
    }

    private fun featuresByKey(): Map<String, TriggerFeature> =
        features.associateBy { it.key }

    private fun keyOf(enabled: List<TriggerFeature>): String =
        enabled.joinToString(",") { "${it.priority}:${it.key}" }

    private class AndroidTriggerScheduler : TriggerScheduler {
        private val thread = HandlerThread("TriggerEngine").apply { start() }
        private val handler = Handler(thread.looper)
        override fun post(delayMs: Long, task: () -> Unit): Boolean {
            val runnable = Runnable(task)
            return if (delayMs <= 0L) handler.post(runnable) else handler.postDelayed(runnable, delayMs)
        }

        override fun cancel() {
            handler.removeCallbacksAndMessages(null)
        }

        override fun release() {
            cancel()
            thread.quitSafely()
        }
    }

    private companion object {
        const val TAG = "BetterGI.Engine"
        const val TICK_INTERVAL_MS = 100L
        const val WAIT_CAPTURE_MS = 300L
        const val MAX_ACTION_AGE_MS = 500L
    }
}
