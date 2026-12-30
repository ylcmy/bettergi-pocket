package com.bettergi.pocket.capture

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import com.bettergi.pocket.recognition.RecognitionAssets
import com.bettergi.pocket.recognition.area.GameUiCalibration
import com.bettergi.pocket.recognition.area.GameUiCalibrator
import com.bettergi.pocket.recognition.opencv.MatOps
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

internal class CaptureRotationListener(
    private val rotation: () -> Int?,
    private val renew: () -> Unit,
) : DisplayManager.DisplayListener {
    private var previous = rotation()

    override fun onDisplayChanged(displayId: Int) {
        if (displayId != Display.DEFAULT_DISPLAY) return
        val current = rotation()
        if (previous == current) return
        previous = current
        renew()
    }

    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit
}

private data class DisplaySpec(
    val width: Int,
    val height: Int,
    val densityDpi: Int,
)

class ScreenCaptureController private constructor(
    private val context: Context,
    private val livenessSink: CaptureLivenessSink,
    private val elapsedRealtimeMs: () -> Long,
    private val newSessionId: () -> Long,
    private val onStoppedExternally: () -> Unit,
    private val frameWorker: CaptureFrameWorker,
) {
    constructor(
        context: Context,
        livenessSink: CaptureLivenessSink = CaptureLivenessSink.NONE,
        elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
        newSessionId: () -> Long = defaultSessionIds(),
        onStoppedExternally: () -> Unit = {},
    ) : this(
        context,
        livenessSink,
        elapsedRealtimeMs,
        newSessionId,
        onStoppedExternally,
        CaptureFrameWorker(),
    )

    internal constructor(
        context: Context,
        frameWorker: CaptureFrameWorker,
        livenessSink: CaptureLivenessSink = CaptureLivenessSink.NONE,
        elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
        newSessionId: () -> Long = defaultSessionIds(),
        onStoppedExternally: () -> Unit = {},
    ) : this(
        context,
        livenessSink,
        elapsedRealtimeMs,
        newSessionId,
        onStoppedExternally,
        frameWorker,
    )

    private val lock = Any()
    private val eventDispatchLock = Any()
    private val eventQueue = ArrayDeque<CaptureLivenessEvent>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeline = CaptureSessionTimeline(elapsedRealtimeMs, newSessionId)
    private val recoveryRunnable = Runnable { recoverStalledReader() }

    private var mediaProjection: MediaProjection? = null
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private var rotationListener: CaptureRotationListener? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val imageReaderSlot = CaptureReaderSlot<ImageReader> { it.close() }
    private var closed = false
    private var callback: MediaProjection.Callback? = null
    private var capturedVisible: Boolean? = null
    private var projectionGeneration = 0L
    private var densityDpi: Int = DisplayMetrics.DENSITY_DEVICE_STABLE
    private var rgbaScratch = ByteArray(0)
    private var cachedMetadata: CaptureFrameMetadata? = null
    private var pendingImage: Image? = null
    private var pendingMetadata: CaptureFrameMetadata? = null
    private var lastRecoverElapsedMs = 0L
    private var calibrationElapsedMs = 0L
    private val uiCalibrator by lazy { GameUiCalibrator.load(RecognitionAssets(context.assets)) }

    private val imageListener = ImageReader.OnImageAvailableListener { reader ->
        onImageAvailable(reader)
    }

    fun isRunning(): Boolean = synchronized(lock) {
        mediaProjection != null &&
            virtualDisplay != null &&
            imageReaderSlot.current != null &&
            timeline.currentSession() != null
    }

    fun capturedSize(): Pair<Int, Int>? = synchronized(lock) {
        val reader = imageReaderSlot.current ?: return null
        if (reader.width <= 0 || reader.height <= 0) return null
        reader.width to reader.height
    }

    fun snapshot(): CaptureSessionSnapshot = synchronized(lock) { timeline.snapshot() }

    fun start(resultCode: Int, data: Intent) {
        synchronized(lock) {
            if (closed) return
            val events = ArrayList<CaptureLivenessEvent>()
            stopCurrentLocked(CaptureStopReason.STOPPED, events)

            val manager =
                context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = try {
                manager.getMediaProjection(resultCode, data)
            } catch (_: RuntimeException) {
                null
            }
            if (projection != null) {
                capturedVisible = null
                mediaProjection = projection
                val generation = ++projectionGeneration
                val callback = object : MediaProjection.Callback() {
                    override fun onStop() {
                        handleProjectionStoppedExternally(generation, projection)
                    }

                    override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                        synchronized(lock) {
                            if (generation != projectionGeneration || mediaProjection !== projection) return
                            capturedVisible = isVisible
                            val session = timeline.currentSession() ?: return
                            enqueueEventsLocked(listOf(CaptureLivenessEvent.Visibility(session.sessionId, isVisible)))
                        }
                        publishEvents()
                    }

                    override fun onCapturedContentResize(width: Int, height: Int) {
                        handleCapturedContentResize(generation, projection, width, height)
                    }
                }
                this.callback = callback
                try {
                    projection.registerCallback(callback, mainHandler)
                    rotationListener = CaptureRotationListener(
                        { displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation },
                        { renewSession(CaptureStopReason.ROTATED) },
                    ).also { displayManager.registerDisplayListener(it, mainHandler) }
                    val spec = defaultDisplaySpec()
                    densityDpi = spec.densityDpi
                    if (!createVirtualDisplayLocked(
                            spec.width,
                            spec.height,
                            spec.densityDpi,
                            events,
                        )
                    ) {
                        stopCurrentLocked(CaptureStopReason.FAILED, events)
                    }
                } catch (error: RuntimeException) {
                    Log.w(TAG, "无法启动屏幕采集", error)
                    stopCurrentLocked(CaptureStopReason.FAILED, events)
                }
            }
            enqueueEventsLocked(events)
        }
        publishEvents()
    }

    fun stop() {
        synchronized(lock) {
            if (closed) return
            val events = ArrayList<CaptureLivenessEvent>()
            stopCurrentLocked(CaptureStopReason.STOPPED, events)
            enqueueEventsLocked(events)
        }
        publishEvents()
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val events = ArrayList<CaptureLivenessEvent>()
            stopCurrentLocked(CaptureStopReason.STOPPED, events)
            enqueueEventsLocked(events)
        }
        publishEvents()
        frameWorker.close()
    }

    /**
     * 丢弃未读取的最新画面和缓存，不再竞争 ImageReader 队列。
     * 到达时间和活性已经在真正新图像回调时记录，这里不会刷新它们。
     */
    fun discardLatestImages() {
        synchronized(lock) {
            closePendingImageLocked()
            clearCacheLocked()
        }
    }

    /**
     * 只在识别需要时调用：把监听器保留的最新图像转成 BGR。
     * 没有新图时返回缓存，帧身份保持不变，也不刷新采集活性。
     */
    fun acquireLatestBgr(): CapturedBgrFrame? = synchronized(lock) {
        val pending = pendingImage
        val metadata = pendingMetadata
        if (pending != null && metadata != null) {
            pendingImage = null
            pendingMetadata = null
            try {
                val packed = rgbaScratch(metadata.width * metadata.height * 4)
                MatOps.copyRgbaImage(pending, packed)
                val bgr = MatOps.rgbaToBgr(metadata.width, metadata.height, packed)
                cachedMetadata = metadata
                maybeCalibrateLocked(bgr, metadata)
                return CapturedBgrFrame(
                    width = metadata.width,
                    height = metadata.height,
                    bgr = bgr,
                    sequence = metadata.sequence,
                    sessionId = metadata.sessionId,
                    arrivalElapsedMs = metadata.arrivalElapsedMs,
                )
            } finally {
                pending.close()
            }
        }

        val cached = cachedMetadata ?: return null
        if (elapsedRealtimeMs() - cached.arrivalElapsedMs > CACHE_MAX_AGE_MS) {
            return null
        }
        return CapturedBgrFrame(
            width = cached.width,
            height = cached.height,
            bgr = MatOps.rgbaToBgr(cached.width, cached.height, rgbaScratch),
            sequence = cached.sequence,
            sessionId = cached.sessionId,
            arrivalElapsedMs = cached.arrivalElapsedMs,
        )
    }

    /**
     * 取一张比 [afterSequence] 更新的画面。没有新帧时等待，最多 [timeoutMs]。
     * [afterSessionId] 变化时重新建立基线，只接受当前会话的新画面。
     */
    fun acquireNewerBgr(
        afterSessionId: Long?,
        afterSequence: Long,
        timeoutMs: Long,
    ): CapturedBgrFrame? {
        val deadline = elapsedRealtimeMs() + timeoutMs.coerceAtLeast(0L)
        while (true) {
            val frame = acquireLatestBgr()
            if (frame != null) {
                val newer = when {
                    afterSessionId == null -> frame.sequence > afterSequence
                    frame.sessionId != afterSessionId -> true
                    else -> frame.sequence > afterSequence
                }
                if (newer) return frame
                frame.bgr.release()
            }
            val now = elapsedRealtimeMs()
            if (now >= deadline) return null
            try {
                Thread.sleep(min(POLL_INTERVAL_MS, deadline - now))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
    }

    fun acquireNewerBgr(afterSequence: Long, timeoutMs: Long): CapturedBgrFrame? {
        return acquireNewerBgr(null, afterSequence, timeoutMs)
    }

    /**
     * 旋转或无障碍重连后丢弃旧会话和旧画面，使用新的 ImageReader 建立新会话。
     * 新会话在收到真正的首帧前不会向调用方提供画面。
     */
    fun renewSession(reason: CaptureStopReason = CaptureStopReason.RECONNECTED): Boolean {
        var renewed = false
        var stopped = false
        synchronized(lock) {
            if (closed) return false
            if (mediaProjection == null || virtualDisplay == null || imageReaderSlot.current == null) return false
            val events = ArrayList<CaptureLivenessEvent>()
            val reader = imageReaderSlot.current ?: return false
            val width = reader.width
            val height = reader.height
            if (width <= 0 || height <= 0) return false
            renewed = replaceImageReaderLocked(reason, width, height, resize = false, events)
            if (renewed) lastRecoverElapsedMs = 0L
            stopped = !renewed
            enqueueEventsLocked(events)
        }
        publishEvents()
        if (stopped) notifyStoppedExternally()
        return renewed
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return

        var stored = false
        try {
            synchronized(lock) {
                if (closed || reader !== imageReaderSlot.current || mediaProjection == null) return
                val event = timeline.acceptSourceFrame(
                    sourceTimestampNanos = image.timestamp,
                    width = image.width,
                    height = image.height,
                ) ?: return

                closePendingImageLocked()
                pendingImage = image
                pendingMetadata = event.metadata
                stored = true
                enqueueEventsLocked(listOf(event))
                scheduleRecoveryLocked()
            }
            publishEvents()
        } finally {
            if (!stored) {
                try {
                    image.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun handleProjectionStoppedExternally(
        generation: Long,
        projection: MediaProjection,
    ) {
        val events = ArrayList<CaptureLivenessEvent>()
        var notify = false
        synchronized(lock) {
            if (generation != projectionGeneration || mediaProjection !== projection) return
            val callback = callback
            mediaProjection = null
            this.callback = null
            projectionGeneration += 1L
            releaseDisplayLocked(CaptureStopReason.EXTERNAL, events)
            if (callback != null) {
                try {
                    projection.unregisterCallback(callback)
                } catch (_: Throwable) {
                }
            }
            enqueueEventsLocked(events)
            notify = true
        }
        publishEvents()
        if (notify) notifyStoppedExternally()
    }

    private fun handleCapturedContentResize(
        generation: Long,
        projection: MediaProjection,
        width: Int,
        height: Int,
    ) {
        var stoppedUnexpectedly = false
        synchronized(lock) {
            if (generation != projectionGeneration || mediaProjection !== projection) return
            if (width <= 0 || height <= 0) return
            val current = imageReaderSlot.current ?: return
            if (current.width == width && current.height == height) return

            val events = ArrayList<CaptureLivenessEvent>()
            if (replaceImageReaderLocked(
                    CaptureStopReason.RESIZED,
                    width,
                    height,
                    resize = true,
                    events,
                )
            ) {
                lastRecoverElapsedMs = 0L
                Log.i(TAG, "captured content resized to ${width}x$height")
            } else {
                stoppedUnexpectedly = true
            }
            enqueueEventsLocked(events)
        }
        publishEvents()
        if (stoppedUnexpectedly) notifyStoppedExternally()
    }

    private fun createVirtualDisplayLocked(
        width: Int,
        height: Int,
        densityDpi: Int,
        events: MutableList<CaptureLivenessEvent>,
    ): Boolean {
        val projection = mediaProjection ?: return false
        val reader = try {
            newImageReaderLocked(width, height)
        } catch (error: RuntimeException) {
            Log.w(TAG, "无法创建屏幕采集 ImageReader", error)
            return false
        }
        imageReaderSlot.adopt(reader)
        events += timeline.start(width, height)
        val display = try {
            projection.createVirtualDisplay(
                "BetterGIPocketShare",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null,
            )
        } catch (error: RuntimeException) {
            Log.w(TAG, "无法创建屏幕采集 VirtualDisplay", error)
            null
        }
        if (display == null) {
            releaseDisplayLocked(CaptureStopReason.FAILED, events)
            return false
        }
        virtualDisplay = display
        scheduleRecoveryLocked()
        return true
    }

    private fun newImageReaderLocked(width: Int, height: Int): ImageReader {
        val handler = frameWorker.handler()
        return ImageReader.newInstance(
            width,
            height,
            PixelFormat.RGBA_8888,
            IMAGE_READER_MAX_IMAGES,
        ).also { reader ->
            reader.setOnImageAvailableListener(imageListener, handler)
        }
    }

    private fun recoverStalledReader() {
        var stoppedUnexpectedly = false
        synchronized(lock) {
            if (closed) return
            val current = imageReaderSlot.current ?: return
            if (virtualDisplay == null) return
            val session = timeline.currentSession() ?: return
            val now = elapsedRealtimeMs()
            val lastActivity = timeline.currentFrame()?.arrivalElapsedMs ?: session.startedElapsedMs
            if (now - lastActivity < RECOVER_AFTER_MS) {
                scheduleRecoveryLocked()
                return
            }
            if (lastRecoverElapsedMs > 0L && now - lastRecoverElapsedMs < RECOVER_COOLDOWN_MS) {
                frameWorker.handlerOrNull()?.postDelayed(
                    recoveryRunnable,
                    (RECOVER_COOLDOWN_MS - (now - lastRecoverElapsedMs)).coerceAtLeast(1L),
                )
                return
            }

            val width = current.width
            val height = current.height
            if (width <= 0 || height <= 0) return

            val events = ArrayList<CaptureLivenessEvent>()
            if (replaceImageReaderLocked(
                    CaptureStopReason.QUEUE_RECOVERED,
                    width,
                    height,
                    resize = false,
                    events,
                )
            ) {
                lastRecoverElapsedMs = now
                Log.w(TAG, "screen capture produced no frames for ${now - lastActivity}ms; recreated ImageReader")
            } else {
                stoppedUnexpectedly = true
            }
            enqueueEventsLocked(events)
        }
        publishEvents()
        if (stoppedUnexpectedly) notifyStoppedExternally()
    }

    private fun replaceImageReaderLocked(
        reason: CaptureStopReason,
        width: Int,
        height: Int,
        resize: Boolean,
        events: MutableList<CaptureLivenessEvent>,
    ): Boolean {
        val display = virtualDisplay ?: return false
        val replacementEvents = imageReaderSlot.replace(
            timeline = timeline,
            width = width,
            height = height,
            reason = reason,
            create = { newImageReaderLocked(width, height) },
            install = { replacement ->
                display.setSurface(replacement.surface)
                if (resize) display.resize(width, height, densityDpi)
            },
        )
        return if (replacementEvents == null) {
            Log.w(TAG, "替换屏幕采集 ImageReader 失败")
            stopCurrentLocked(CaptureStopReason.FAILED, events)
            false
        } else {
            events += replacementEvents
            closePendingImageLocked()
            clearCacheLocked()
            calibrationElapsedMs = 0L
            GameUiCalibration.clear()
            scheduleRecoveryLocked()
            true
        }
    }

    private fun scheduleRecoveryLocked() {
        val handler = frameWorker.handlerOrNull() ?: return
        handler.removeCallbacks(recoveryRunnable)
        val session = timeline.currentSession() ?: return
        if (virtualDisplay == null || imageReaderSlot.current == null) return
        val lastActivity = timeline.currentFrame()?.arrivalElapsedMs ?: session.startedElapsedMs
        val due = lastActivity + RECOVER_AFTER_MS - elapsedRealtimeMs()
        handler.postDelayed(recoveryRunnable, due.coerceAtLeast(0L))
    }

    private fun stopCurrentLocked(
        reason: CaptureStopReason,
        events: MutableList<CaptureLivenessEvent>,
    ) {
        val projection = mediaProjection
        val callback = callback
        mediaProjection = null
        this.callback = null
        projectionGeneration += 1L
        releaseDisplayLocked(reason, events)
        if (projection != null && callback != null) {
            try {
                projection.unregisterCallback(callback)
            } catch (_: Throwable) {
            }
        }
        try {
            projection?.stop()
        } catch (_: Throwable) {
        }
    }

    private fun releaseDisplayLocked(
        reason: CaptureStopReason,
        events: MutableList<CaptureLivenessEvent>,
    ) {
        rotationListener?.let(displayManager::unregisterDisplayListener)
        rotationListener = null
        frameWorker.removeCallbacks(recoveryRunnable)
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        } finally {
            virtualDisplay = null
        }
        imageReaderSlot.closeCurrent()
        closePendingImageLocked()
        clearCacheLocked()
        lastRecoverElapsedMs = 0L
        calibrationElapsedMs = 0L
        GameUiCalibration.clear()
        timeline.stop(reason)?.let(events::add)
    }

    private fun closePendingImageLocked() {
        try {
            pendingImage?.close()
        } catch (_: Throwable) {
        } finally {
            pendingImage = null
            pendingMetadata = null
        }
    }

    private fun clearCacheLocked() {
        cachedMetadata = null
    }

    private fun maybeCalibrateLocked(bgr: org.opencv.core.Mat, metadata: CaptureFrameMetadata) {
        if (metadata.arrivalElapsedMs - calibrationElapsedMs < CALIBRATION_INTERVAL_MS) return
        calibrationElapsedMs = metadata.arrivalElapsedMs
        try {
            val previous = GameUiCalibration.current
            if (previous != null &&
                previous.frameSize != com.bettergi.pocket.recognition.IntSize(
                    metadata.width,
                    metadata.height,
                )
            ) {
                GameUiCalibration.clear()
            }
            uiCalibrator.detect(bgr, GameUiCalibration.current)?.let { geometry ->
                if (geometry != GameUiCalibration.current) Log.i(TAG, "HUD 自动标定: $geometry")
                GameUiCalibration.current = geometry
            }
        } catch (error: Exception) {
            Log.w(TAG, "HUD 标定失败，保留原有适配", error)
        }
    }

    private fun enqueueEventsLocked(events: Collection<CaptureLivenessEvent>) {
        if (events.isEmpty()) return
        for (event in events) {
            eventQueue.addLast(event)
            // A replacement reader keeps the projection, so Android may not repeat its visibility callback.
            if (event is CaptureLivenessEvent.SessionStarted) {
                capturedVisible?.let { eventQueue.addLast(CaptureLivenessEvent.Visibility(event.session.sessionId, it)) }
            }
        }
    }

    private fun publishEvents() {
        synchronized(eventDispatchLock) {
            while (true) {
                val event = synchronized(lock) {
                    eventQueue.removeFirstOrNull() ?: return
                }
                try {
                    livenessSink.onEvent(event)
                } catch (error: RuntimeException) {
                    Log.w(TAG, "采集活性通知失败", error)
                }
            }
        }
    }

    private fun notifyStoppedExternally() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onStoppedExternally()
        } else {
            mainHandler.post { onStoppedExternally() }
        }
    }

    private fun rgbaScratch(size: Int): ByteArray {
        if (rgbaScratch.size != size) {
            rgbaScratch = ByteArray(size)
        }
        return rgbaScratch
    }

    private fun defaultDisplaySpec(): DisplaySpec {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            ?: error("DEFAULT_DISPLAY is missing")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val displayContext = context.createDisplayContext(display)
            val windowManager = displayContext.getSystemService(WindowManager::class.java)
            val bounds = windowManager.maximumWindowMetrics.bounds
            return DisplaySpec(
                width = bounds.width(),
                height = bounds.height(),
                densityDpi = displayContext.resources.displayMetrics.densityDpi,
            )
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        return DisplaySpec(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
    }

    private companion object {
        const val TAG = "BetterGI.Capture"
        const val IMAGE_READER_MAX_IMAGES = 3
        const val CACHE_MAX_AGE_MS = 2500L
        const val CALIBRATION_INTERVAL_MS = 3000L
        const val RECOVER_AFTER_MS = 800L
        const val RECOVER_COOLDOWN_MS = 2500L
        const val POLL_INTERVAL_MS = 16L
        val nextSessionId = AtomicLong(SystemClock.elapsedRealtimeNanos())

        fun defaultSessionIds(): () -> Long = { nextSessionId.getAndIncrement() }
    }
}
