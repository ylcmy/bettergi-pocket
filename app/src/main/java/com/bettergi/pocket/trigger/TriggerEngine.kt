package com.bettergi.pocket.trigger

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.capture.ScreenCaptureController
import com.bettergi.pocket.input.ActionEmitter
import com.bettergi.pocket.input.AutomationAction
import com.bettergi.pocket.input.AutomationController
import com.bettergi.pocket.input.InputSession
import com.bettergi.pocket.input.InputTask
import com.bettergi.pocket.input.MainInputChannel
import com.bettergi.pocket.input.sharedInputChannel
import com.bettergi.pocket.pathing.TaskGate
import com.bettergi.pocket.recognition.CaptureContent
import com.bettergi.pocket.settings.TriggerSettings
import com.bettergi.pocket.settings.TriggerSettingsRepository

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
        },
        features = features,
        actionController = actionController,
        inputChannel = sharedInputChannel,
        scheduler = AndroidTriggerScheduler(),
    )

    private val sessionLock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var session: InputSession? = null

    @Volatile
    private var sessionFeatureKey: String? = null

    @Volatile
    private var lifecycleGeneration = 0L

    private val settingsListener: (TriggerSettings) -> Unit = { settings ->
        val current = session
        val nextKey = featureKey(settings)
        if (current != null && (!settings.screenShareEnabled || nextKey != sessionFeatureKey)) {
            lifecycleGeneration += 1
            cancelSession()
        }
    }

    init {
        settingsSource.addListener(settingsListener)
    }

    fun start() {
        if (running) return
        running = true
        scheduler.post(0L, ::tick)
    }

    fun stop() {
        running = false
        lifecycleGeneration += 1
        cancelSession()
        scheduler.cancel()
    }

    fun onInputUnavailable() {
        lifecycleGeneration += 1
        cancelSession()
    }

    fun release() {
        stop()
        settingsSource.removeListener(settingsListener)
        scheduler.release()
    }

    private fun tick() {
        if (!running) return
        if (TaskGate.exclusiveRunning) {
            lifecycleGeneration += 1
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
            scheduler.post(WAIT_CAPTURE_MS) { tick() }
            return
        }
        val enabled = features.filter { it.isEnabled(settings) }
        if (enabled.isEmpty()) {
            lifecycleGeneration += 1
            cancelSession()
            captureSource.discardLatestImages()
            scheduler.post(TICK_INTERVAL_MS) { tick() }
            return
        }
        val key = keyOf(enabled)
        val activeSession = acquireSession(key)
        val emitter = BufferedActionEmitter()
        try {
            val needFrame = enabled.any { it.needsFrame(settings) }
            if (needFrame) {
                val captured = captureSource.acquireLatestBgr()
                if (captured != null) {
                    CaptureContent.fromBgr(captured.bgr, captured.width, captured.height).use { content ->
                        val tick = FeatureTick(captured.width, captured.height, content)
                        enabled.forEach { it.onTick(tick, settings, emitter) }
                    }
                } else {
                    val size = captureSource.capturedSize()
                    if (size != null) {
                        val tick = FeatureTick(size.first, size.second, content = null)
                        enabled.filterNot { it.needsFrame(settings) }
                            .forEach { it.onTick(tick, settings, emitter) }
                    }
                }
            } else {
                captureSource.discardLatestImages()
                val size = captureSource.capturedSize()
                if (size != null) {
                    val tick = FeatureTick(size.first, size.second, content = null)
                    enabled.forEach { it.onTick(tick, settings, emitter) }
                }
            }
            val currentSettings = settingsSource.get()
            val stillValid = running && !TaskGate.exclusiveRunning &&
                currentSettings.screenShareEnabled &&
                keyOf(features.filter { it.isEnabled(currentSettings) }) == key &&
                activeSession != null && activeSession.isActive() && session === activeSession
            if (stillValid) {
                emitter.flushTo(actionController, activeSession!!) {
                    running && !TaskGate.exclusiveRunning && activeSession.isActive() &&
                        session === activeSession
                }
            } else {
                emitter.clear()
                if (activeSession != null && (!activeSession.isActive() || session === activeSession)) {
                    lifecycleGeneration += 1
                    cancelSession(activeSession)
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "recognize frame failed", error)
        }
        if (running) {
            scheduler.post(TICK_INTERVAL_MS) { tick() }
        }
    }

    private fun acquireSession(key: String): InputSession? {
        val existing = session
        if (existing != null && existing.isActive() && sessionFeatureKey == key) return existing
        val generation = lifecycleGeneration
        if (existing != null) cancelSession(existing)
        val opened = inputChannel.open(InputTask.REALTIME) ?: return null
        synchronized(sessionLock) {
            if (!running || lifecycleGeneration != generation || TaskGate.exclusiveRunning) {
                opened.cancel()
                return null
            }
            session = opened
            sessionFeatureKey = key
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
        }
        cancelled?.cancel()
    }

    private fun featureKey(settings: TriggerSettings): String {
        if (!settings.screenShareEnabled) return ""
        return keyOf(features.filter { it.isEnabled(settings) })
    }

    private fun keyOf(enabled: List<TriggerFeature>): String =
        enabled.map { it.key }.sorted().joinToString(",")

    private class BufferedActionEmitter : ActionEmitter {
        private val pending = ArrayList<AutomationAction>(4)

        override fun emit(action: AutomationAction) {
            pending += action
        }

        fun clear() {
            pending.clear()
        }

        fun flushTo(
            controller: AutomationController,
            session: InputSession,
            canContinue: () -> Boolean,
        ) {
            for (action in pending) {
                if (!canContinue() || !session.isActive()) break
                controller.execute(session, action)
            }
            pending.clear()
        }
    }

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
    }
}
