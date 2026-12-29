package com.bettergi.pocket.input

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureLivenessEvent
import com.bettergi.pocket.capture.CaptureSessionInfo
import com.bettergi.pocket.genshin.GenshinPackages
import java.io.File

data class InputRecoveryState(val required: Boolean, val reason: String?)

class InputAccessibilityService : AccessibilityService() {
    private var composer: GestureComposer? = null
    private var connectionId: String? = null
    private val captureHandler = Handler(Looper.getMainLooper())
    private val captureScheduler = object : CaptureDeadlineScheduler {
        override fun post(delayMs: Long, task: () -> Unit): CaptureScheduledTask {
            val runnable = Runnable(task)
            captureHandler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
            return CaptureScheduledTask { captureHandler.removeCallbacks(runnable) }
        }
    }
    private val captureLiveness = CaptureLivenessCoordinator(
        nowElapsedMs = { SystemClock.elapsedRealtime() },
        scheduler = captureScheduler,
        onStalled = {
            permitAuthority.revokeActive()
            composer?.releaseAll()
            requestMainStop("屏幕采集超时")
        },
    )
    private val captureHoldGate = object : CaptureHoldGate {
        override fun isLive(): Boolean = captureLiveness.isLive()

        override fun onHoldChanged(active: Boolean) {
            captureLiveness.onHoldChanged(active)
        }

        override fun onHoldRejected() {
            requestMainStop("屏幕采集无新帧")
        }
    }

    override fun onServiceConnected() {
        captureLiveness.reset()
        connectionId = permitAuthority.connect()
        composer = GestureComposer(
            this,
            Handler(Looper.getMainLooper()),
            touchSafety,
            permitAuthority,
            captureHoldGate,
            realtimeActionGuard = { envelope ->
                captureLiveness.allowsRealtimeAction(envelope, SystemClock.elapsedRealtime())
            },
        )
        touchSafety.onChange = { notifyStateChanged() }
        instance = this
        Log.i(TAG, "accessibility service connected")
        notifyStateChanged(reconnected = true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg in TRANSIENT_PACKAGES) return
        lastAppPackage = pkg
    }

    override fun onInterrupt() {
        permitAuthority.revokeActive()
        composer?.releaseAll()
        requestMainStop("无障碍输入被中断")
    }

    private fun clearInstance() {
        if (instance === this) {
            captureLiveness.reset()
            connectionId?.let(permitAuthority::disconnect)
            composer?.onConnectionLost()
            touchSafety.onChange = null
            composer = null
            instance = null
            connectionId = null
            lastAppPackage = null
            notifyStateChanged()
        }
    }

    private fun notifyStateChanged(reconnected: Boolean = false) {
        sendBroadcast(
            Intent(ACTION_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(EXTRA_A11Y_CONNECTED, instance != null)
                .putExtra(EXTRA_A11Y_RECONNECTED, reconnected),
        )
    }

    private fun requestMainStop(reason: String) {
        sendBroadcast(
            Intent(ACTION_INPUT_STOP_REQUESTED)
                .setPackage(packageName)
                .putExtra(EXTRA_REASON, reason),
        )
    }

    private fun onCaptureSessionStarted(info: CaptureSessionInfo) {
        if (!captureLiveness.onSessionStarted(info)) return
        permitAuthority.revokeActive()
        captureHandler.post {
            if (instance !== this) return@post
            composer?.releaseAll()
        }
    }

    private fun onCaptureFrame(metadata: CaptureFrameMetadata) {
        captureLiveness.onFrame(metadata)
    }

    private fun onCaptureSessionStopped(sessionId: Long) {
        if (!captureLiveness.onSessionStopped(sessionId)) return
        permitAuthority.revokeActive()
        captureHandler.post {
            if (instance !== this) return@post
            composer?.releaseAll()
        }
    }

    companion object {
        private const val TAG = "BetterGI.Input"
        const val DEFAULT_PROMPT = "请开启无障碍权限，才能模拟点击"
        const val CRASHED_PROMPT = "无障碍服务已异常，请先关闭再重新打开"
        const val ACTION_STATE_CHANGED = "com.bettergi.pocket.action.ACCESSIBILITY_CHANGED"
        const val ACTION_INPUT_STOP_REQUESTED = "com.bettergi.pocket.action.INPUT_STOP_REQUESTED"
        const val EXTRA_A11Y_CONNECTED = "connected"
        const val EXTRA_A11Y_RECONNECTED = "reconnected"
        const val EXTRA_REASON = "reason"
        private const val AUTHORITY_SUFFIX = ".a11y"
        private const val METHOD_STATUS = "status"
        private const val METHOD_CLICK = "click"
        private const val METHOD_PAD_HOLD = "pad.hold"
        private const val METHOD_PAD_RELEASE = "pad.release"
        private const val METHOD_BUTTON_DOWN = "button.down"
        private const val METHOD_BUTTON_UP = "button.up"
        private const val METHOD_TAP = "tap"
        private const val METHOD_SWIPE = "swipe"
        private const val METHOD_PINCH = "pinch"
        private const val KEY_START_SPAN = "start_span"
        private const val KEY_END_SPAN = "end_span"
        private const val METHOD_DRAG_BEGIN = "drag.begin"
        private const val METHOD_DRAG_STEP = "drag.step"
        private const val METHOD_DRAG_END = "drag.end"
        private const val METHOD_RELEASE_ALL = "releaseAll"
        private const val METHOD_RELEASE_ALL_AND_WAIT = "releaseAllAndWait"
        private const val METHOD_RECOVER_INPUT = "recoverInput"
        private const val METHOD_PERMIT_OPEN = "permit.open"
        private const val METHOD_PERMIT_REVOKE = "permit.revoke"
        private const val METHOD_PERMIT_UNKNOWN = "permit.unknown"
        private const val METHOD_RELEASE_UNCERTAIN = "release.uncertain"
        private const val METHOD_CAPTURE_SESSION = "capture.session"
        private const val METHOD_CAPTURE_FRAME = "capture.frame"
        private const val METHOD_CAPTURE_STOPPED = "capture.stopped"
        private const val KEY_CONNECTED = "connected"
        private const val KEY_CONNECTION_ID = "connection_id"
        private const val KEY_BATCH_ID = "batch_id"
        private const val KEY_TASK = "task"
        private const val KEY_RECEIPT = "receipt"
        private const val KEY_REASON = "reason"
        private const val KEY_LAST_PACKAGE = "last_package"
        private const val KEY_RECOVERY_REQUIRED = "recovery_required"
        private const val KEY_RECOVERY_REASON = "recovery_reason"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"
        private const val KEY_X2 = "x2"
        private const val KEY_Y2 = "y2"
        private const val KEY_ID = "id"
        private const val KEY_DURATION = "duration"
        private const val KEY_OK = "ok"
        private const val KEY_CAPTURE_SESSION_ID = "capture_session_id"
        private const val KEY_CAPTURE_SEQUENCE = "capture_sequence"
        private const val KEY_CAPTURE_STARTED_MS = "capture_started_ms"
        private const val KEY_CAPTURE_ARRIVAL_MS = "capture_arrival_ms"
        private const val KEY_CAPTURE_STOPPED_MS = "capture_stopped_ms"
        private const val KEY_CAPTURE_REASON = "capture_reason"
        private const val KEY_WIDTH = "width"
        private const val KEY_HEIGHT = "height"
        private const val KEY_ACTION_GRANT = "action_grant"
        private const val KEY_GRANT_EPOCH = "grant_epoch"
        private const val KEY_GRANT_FEATURE = "grant_feature"
        private const val KEY_ACTION_CAPTURE_SESSION_ID = "action_capture_session_id"
        private const val KEY_ACTION_CAPTURE_SEQUENCE = "action_capture_sequence"
        private const val KEY_ACTION_TASK_GATE_EPOCH = "action_task_gate_epoch"
        private const val KEY_ACTION_FEATURE_KEY = "action_feature_key"
        private const val KEY_ACTION_CAPTURED_AT_MS = "action_captured_at_ms"
        private const val KEY_ACTION_BATCH_CONNECTION_ID = "action_batch_connection_id"
        private const val KEY_ACTION_BATCH_ID = "action_batch_id"
        private const val BIND_GRACE_MS = 2000L
        private const val BIND_POLL_MS = 250L

        @Volatile
        private var instance: InputAccessibilityService? = null

        internal val touchSafety = TouchSafetyState()

        internal val permitAuthority = InputPermitAuthority(
            inputAllowed = {
                val snapshot = touchSafety.snapshot()
                !snapshot.manualRecoveryRequired && snapshot.releaseConfirmed
            },
            onUnknown = { reason ->
                touchSafety.forceRecovery(reason)
            },
        )

        @Volatile
        private var lastAppPackage: String? = null

        @Volatile
        private var usageCacheAt = 0L

        @Volatile
        private var usageCachePackage: String? = null

        private const val USAGE_CACHE_MS = 1000L
        private const val USAGE_LOOKBACK_MS = 6 * 60 * 60 * 1000L
        private const val SAFETY_STATE_FILE = "input_touch_safety.state"

        @Volatile
        private var appContext: Context? = null

        private val recoverHandler = Handler(Looper.getMainLooper())
        private var recoverCheck: Runnable? = null

        private val TRANSIENT_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
        )

        fun attach(context: Context) {
            val app = context.applicationContext
            appContext = app
            touchSafety.attachFile(File(app.filesDir, SAFETY_STATE_FILE))
        }

        fun inputRecoveryState(): InputRecoveryState {
            if (instance != null) {
                val snapshot = touchSafety.snapshot()
                return InputRecoveryState(snapshot.manualRecoveryRequired, snapshot.reason)
            }
            val status = remoteStatus()
            if (status != null) {
                return InputRecoveryState(
                    required = status.getBoolean(KEY_RECOVERY_REQUIRED, false),
                    reason = status.getString(KEY_RECOVERY_REASON),
                )
            }
            val snapshot = touchSafety.snapshot()
            return InputRecoveryState(snapshot.manualRecoveryRequired, snapshot.reason)
        }

        fun recoverInput(): Boolean {
            if (appContext == null) return false
            val local = instance
            if (local != null) {
                return local.composer?.recoverInput() == true
            }
            return remoteCall(METHOD_RECOVER_INPUT)?.getBoolean(KEY_OK, false) == true
        }

        fun isConnected(): Boolean {
            if (instance != null) return true
            return remoteStatus()?.getBoolean(KEY_CONNECTED, false) == true
        }

        /** `true`/`false` 表示原神是否在前台；无障碍未连接或尚未观察到窗口时为 `null`。 */
        fun isGenshinInForeground(): Boolean? {
            if (!isConnected()) return null
            usageForegroundPackage()?.let { pkg ->
                val playing = GenshinPackages.isGenshinPackage(pkg)
                if (!playing) Log.i("BetterGI.Pathing", "foreground package=$pkg")
                return playing
            }
            // 游戏窗口经常没有无障碍事件。没有使用情况记录时不要用过期包名把原神判成后台。
            return null
        }

        /**
         * 通过 UsageStats 取最近一个回到前台的普通应用。无障碍事件对游戏常常不触发，
         * 悬浮窗/系统弹窗又会把 lastAppPackage 冲掉，这里作为主判据。
         * 游戏窗口常常没有可读取的无障碍节点，不能直接从活跃窗口可靠取包名。
         * 未授予“使用情况访问”时返回 null，不回退到可能已过期的无障碍事件。
         */
        private fun usageForegroundPackage(): String? {
            val now = SystemClock.elapsedRealtime()
            if (now - usageCacheAt < USAGE_CACHE_MS) return usageCachePackage
            val context = instance ?: appContext ?: return null
            val manager = context.getSystemService(android.app.usage.UsageStatsManager::class.java)
                ?: return null
            val end = System.currentTimeMillis()
            val events = manager.queryEvents(end - USAGE_LOOKBACK_MS, end) ?: return null
            val event = android.app.usage.UsageEvents.Event()
            var last: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType != android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) continue
                val pkg = event.packageName ?: continue
                if (pkg == context.packageName || pkg in TRANSIENT_PACKAGES) continue
                last = pkg
            }
            usageCacheAt = now
            usageCachePackage = last
            return last
        }

        fun isEnabledInSettings(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
            val component = ComponentName(context, InputAccessibilityService::class.java)
            return AccessibilityServiceHealth.isListed(
                enabled,
                component.flattenToString(),
                component.flattenToShortString(),
            )
        }

        fun health(context: Context): AccessibilityServiceHealth.State {
            return AccessibilityServiceHealth.state(isConnected(), isEnabledInSettings(context))
        }

        fun isEnabled(context: Context): Boolean = isConnected()

        fun openSettings(context: Context) {
            val component = ComponentName(context, InputAccessibilityService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    context.startActivity(
                        Intent(ACTION_ACCESSIBILITY_DETAILS_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            putExtra(Intent.EXTRA_COMPONENT_NAME, component)
                        },
                    )
                    return
                } catch (_: Exception) {
                }
            }
            val highlight = component.flattenToString()
            val args = Bundle().apply { putString(EXTRA_FRAGMENT_ARG_KEY, highlight) }
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(EXTRA_FRAGMENT_ARG_KEY, highlight)
                    putExtra(EXTRA_SHOW_FRAGMENT_ARGS, args)
                },
            )
        }

        fun ensureEnabled(context: Context, message: String = DEFAULT_PROMPT): Boolean {
            if (isConnected()) return true
            val prompt = if (isEnabledInSettings(context)) CRASHED_PROMPT else message
            Toast.makeText(context, prompt, Toast.LENGTH_LONG).show()
            openSettings(context)
            return false
        }

        fun promptIfDisconnected(context: Context, graceMs: Long = BIND_GRACE_MS) {
            val app = context.applicationContext
            cancelRecoverCheck()
            val startedAt = SystemClock.uptimeMillis()
            val runnable = object : Runnable {
                override fun run() {
                    if (isConnected()) return
                    if (SystemClock.uptimeMillis() - startedAt < graceMs) {
                        recoverHandler.postDelayed(this, BIND_POLL_MS)
                        return
                    }
                    if (isEnabledInSettings(app)) {
                        ensureEnabled(app)
                    }
                }
            }
            recoverCheck = runnable
            recoverHandler.post(runnable)
        }

        fun cancelRecoverCheck() {
            recoverCheck?.let(recoverHandler::removeCallbacks)
            recoverCheck = null
        }

        fun openPermit(task: InputTask, batchId: Long): PermitGrant {
            if (composer() != null) return openPermitLocal(task, batchId)
            val extras = Bundle().apply {
                putString(KEY_TASK, task.name)
                putLong(KEY_BATCH_ID, batchId)
            }
            val bundle = remoteCall(METHOD_PERMIT_OPEN, extras)
                ?: return PermitGrant(reason = "无障碍桥接不可用")
            if (!bundle.getBoolean(KEY_OK, false)) {
                return PermitGrant(reason = bundle.getString(KEY_REASON))
            }
            val connection = bundle.getString(KEY_CONNECTION_ID)
                ?: return PermitGrant(reason = "无障碍连接标识缺失")
            val returnedTask = parseTask(bundle.getString(KEY_TASK)) ?: task
            return PermitGrant(InputPermit(connection, batchId, returnedTask))
        }

        fun revokePermit(permit: InputPermit): Boolean {
            if (composer() != null) return permitAuthority.revoke(permit)
            return remoteCall(METHOD_PERMIT_REVOKE, permitBundle(permit))
                ?.getBoolean(KEY_OK, false) == true
        }

        fun reportUnknown(permit: InputPermit, reason: String): Boolean {
            if (composer() != null) {
                permitAuthority.reportUnknown(permit, reason)
                return true
            }
            val bundle = remoteCall(
                METHOD_PERMIT_UNKNOWN,
                permitBundle(permit).apply { putString(KEY_REASON, reason) },
            )
            if (bundle?.getBoolean(KEY_OK, false) == true) return true
            // The service may be alive but unable to answer; persist a local
            // lock so a later connection cannot treat this outcome as success.
            forceLocalRecovery(reason)
            return false
        }

        fun sendCaptureLivenessEvent(event: CaptureLivenessEvent): Boolean {
            return deliverCaptureLivenessEvent(event) == CaptureLivenessDelivery.DELIVERED
        }

        internal fun deliverCaptureLivenessEvent(event: CaptureLivenessEvent): CaptureLivenessDelivery {
            val service = instance
            if (service != null) {
                when (event) {
                    is CaptureLivenessEvent.SessionStarted ->
                        service.onCaptureSessionStarted(event.session)
                    is CaptureLivenessEvent.Frame ->
                        service.onCaptureFrame(event.metadata)
                    is CaptureLivenessEvent.SessionStopped ->
                        service.onCaptureSessionStopped(event.sessionId)
                }
                return CaptureLivenessDelivery.DELIVERED
            }
            val method = when (event) {
                is CaptureLivenessEvent.SessionStarted -> METHOD_CAPTURE_SESSION
                is CaptureLivenessEvent.Frame -> METHOD_CAPTURE_FRAME
                is CaptureLivenessEvent.SessionStopped -> METHOD_CAPTURE_STOPPED
            }
            val extras = when (event) {
                is CaptureLivenessEvent.SessionStarted -> Bundle().apply {
                    putLong(KEY_CAPTURE_SESSION_ID, event.session.sessionId)
                    putInt(KEY_WIDTH, event.session.width)
                    putInt(KEY_HEIGHT, event.session.height)
                    putLong(KEY_CAPTURE_STARTED_MS, event.session.startedElapsedMs)
                }
                is CaptureLivenessEvent.Frame -> Bundle().apply {
                    putLong(KEY_CAPTURE_SESSION_ID, event.metadata.sessionId)
                    putLong(KEY_CAPTURE_SEQUENCE, event.metadata.sequence)
                    putInt(KEY_WIDTH, event.metadata.width)
                    putInt(KEY_HEIGHT, event.metadata.height)
                    putLong(KEY_CAPTURE_ARRIVAL_MS, event.metadata.arrivalElapsedMs)
                }
                is CaptureLivenessEvent.SessionStopped -> Bundle().apply {
                    putLong(KEY_CAPTURE_SESSION_ID, event.sessionId)
                    putString(KEY_CAPTURE_REASON, event.reason.name)
                    putLong(KEY_CAPTURE_STOPPED_MS, event.stoppedElapsedMs)
                }
            }
            val ctx = appContext ?: return CaptureLivenessDelivery.CONNECTION_LOST
            val result = try {
                ctx.contentResolver.call(bridgeUri(ctx), method, null, extras)
            } catch (_: DeadObjectException) {
                return CaptureLivenessDelivery.CONNECTION_LOST
            } catch (_: RemoteException) {
                return CaptureLivenessDelivery.CONNECTION_LOST
            } catch (_: SecurityException) {
                return CaptureLivenessDelivery.CONNECTION_LOST
            } catch (_: Exception) {
                return CaptureLivenessDelivery.RETRYABLE_FAILURE
            }
            return if (result?.getBoolean(KEY_OK, false) == true) {
                CaptureLivenessDelivery.DELIVERED
            } else {
                CaptureLivenessDelivery.CONNECTION_LOST
            }
        }

        fun click(permit: InputPermit, x: Int, y: Int, durationMs: Long = 50L): DispatchReceipt {
            val extras = pointBundle(x, y).apply { putLong(KEY_DURATION, durationMs) }
            return dispatchCall(permit, METHOD_CLICK, extras) { composer, granted ->
                composer.tap(granted, x, y, durationMs)
            }
        }

        fun handleBridgeCall(method: String, extras: Bundle?): Bundle {
            return when (method) {
                METHOD_STATUS -> Bundle().apply {
                    val safety = touchSafety.snapshot()
                    putBoolean(KEY_CONNECTED, instance != null)
                    putString(KEY_CONNECTION_ID, permitAuthority.currentConnectionId())
                    putString(KEY_LAST_PACKAGE, lastAppPackage)
                    putBoolean(KEY_RECOVERY_REQUIRED, safety.manualRecoveryRequired)
                    putString(KEY_RECOVERY_REASON, safety.reason)
                }
                METHOD_CLICK -> handleDispatch(extras) { composer, permit ->
                    composer.tap(
                        permit,
                        extras.int(KEY_X),
                        extras.int(KEY_Y),
                        extras.long(KEY_DURATION, 50L),
                    )
                }
                METHOD_PAD_HOLD -> handleDispatch(extras) { composer, permit ->
                    composer.padHold(permit, extras.int(KEY_X), extras.int(KEY_Y))
                }
                METHOD_PAD_RELEASE -> handleDispatch(extras) { composer, permit ->
                    composer.padRelease(permit)
                }
                METHOD_BUTTON_DOWN -> handleDispatch(extras) { composer, permit ->
                    composer.buttonDown(
                        permit,
                        extras.string(KEY_ID),
                        extras.int(KEY_X),
                        extras.int(KEY_Y),
                    )
                }
                METHOD_BUTTON_UP -> handleDispatch(extras) { composer, permit ->
                    composer.buttonUp(permit, extras.string(KEY_ID))
                }
                METHOD_TAP -> handleDispatchWithEnvelope(extras) { composer, permit, envelope ->
                    composer.tap(
                        permit,
                        extras.int(KEY_X),
                        extras.int(KEY_Y),
                        extras.long(KEY_DURATION, 50L),
                        envelope,
                    )
                }
                METHOD_SWIPE -> handleDispatch(extras) { composer, permit ->
                    composer.swipe(
                        permit,
                        extras.int(KEY_X),
                        extras.int(KEY_Y),
                        extras.int(KEY_X2),
                        extras.int(KEY_Y2),
                        extras.long(KEY_DURATION, 80L),
                    )
                }
                METHOD_PINCH -> handleDispatch(extras) { composer, permit ->
                    composer.pinch(
                        permit,
                        extras.int(KEY_X),
                        extras.int(KEY_Y),
                        extras.int(KEY_START_SPAN),
                        extras.int(KEY_END_SPAN),
                        extras.long(KEY_DURATION, 400L),
                    )
                }
                METHOD_DRAG_BEGIN -> handleDispatch(extras) { composer, permit ->
                    composer.dragBegin(permit, extras.int(KEY_X), extras.int(KEY_Y))
                }
                METHOD_DRAG_STEP -> handleDispatch(extras) { composer, permit ->
                    composer.dragStep(
                        permit,
                        extras.int(KEY_X),
                        extras.int(KEY_Y),
                        extras.long(KEY_DURATION, 20L),
                    )
                }
                METHOD_DRAG_END -> handleDispatch(extras) { composer, permit ->
                    composer.dragEnd(permit)
                }
                METHOD_RELEASE_ALL -> okBundle(handleRelease(extras, wait = false))
                METHOD_RELEASE_ALL_AND_WAIT -> okBundle(
                    handleRelease(extras, wait = true, timeoutMs = extras.long(KEY_DURATION, 3000L)),
                )
                METHOD_PERMIT_OPEN -> handleOpenPermit(extras)
                METHOD_PERMIT_REVOKE -> okBundle(
                    extras.permitOrNull()?.let(permitAuthority::revoke) == true,
                )
                METHOD_PERMIT_UNKNOWN -> {
                    val reason = extras.string(KEY_REASON).ifBlank { "手势派发结果未知" }
                    permitAuthority.reportUnknown(extras.permitOrNull(), reason)
                    okBundle(true)
                }
                METHOD_RELEASE_UNCERTAIN -> okBundle(
                    handleUncertainRelease(extras, extras.string(KEY_REASON).ifBlank { "无法确认触点释放" }),
                )
                METHOD_RECOVER_INPUT -> {
                    val service = instance
                    val ok = service?.composer?.recoverInput() == true
                    okBundle(ok)
                }
                METHOD_CAPTURE_SESSION -> {
                    val service = instance
                    val session = extras?.captureSessionOrNull()
                    if (service == null || session == null) {
                        okBundle(false)
                    } else {
                        service.onCaptureSessionStarted(session)
                        okBundle(true)
                    }
                }
                METHOD_CAPTURE_FRAME -> {
                    val service = instance
                    val metadata = extras?.captureFrameOrNull()
                    if (service == null || metadata == null) {
                        okBundle(false)
                    } else {
                        service.onCaptureFrame(metadata)
                        okBundle(true)
                    }
                }
                METHOD_CAPTURE_STOPPED -> {
                    val service = instance
                    val sessionId = extras?.takeIf { it.containsKey(KEY_CAPTURE_SESSION_ID) }
                        ?.getLong(KEY_CAPTURE_SESSION_ID)
                    if (service == null || sessionId == null) {
                        okBundle(false)
                    } else {
                        service.onCaptureSessionStopped(sessionId)
                        okBundle(true)
                    }
                }
                else -> Bundle()
            }
        }

        fun padHold(permit: InputPermit, x: Int, y: Int): DispatchReceipt {
            return dispatchCall(permit, METHOD_PAD_HOLD, pointBundle(x, y)) { composer, granted ->
                composer.padHold(granted, x, y)
            }
        }

        fun padRelease(permit: InputPermit): DispatchReceipt {
            return dispatchCall(permit, METHOD_PAD_RELEASE, Bundle()) { composer, granted ->
                composer.padRelease(granted)
            }
        }

        fun buttonDown(permit: InputPermit, id: String, x: Int, y: Int): DispatchReceipt {
            val extras = pointBundle(x, y).apply { putString(KEY_ID, id) }
            return dispatchCall(permit, METHOD_BUTTON_DOWN, extras) { composer, granted ->
                composer.buttonDown(granted, id, x, y)
            }
        }

        fun buttonUp(permit: InputPermit, id: String): DispatchReceipt {
            val extras = Bundle().apply { putString(KEY_ID, id) }
            return dispatchCall(permit, METHOD_BUTTON_UP, extras) { composer, granted ->
                composer.buttonUp(granted, id)
            }
        }

        fun tap(
            permit: InputPermit,
            x: Int,
            y: Int,
            durationMs: Long,
            envelope: RealtimeActionEnvelope? = null,
        ): DispatchReceipt {
            val extras = pointBundle(x, y).apply {
                putLong(KEY_DURATION, durationMs)
                if (envelope != null) putRealtimeActionEnvelope(envelope)
            }
            return dispatchCall(permit, METHOD_TAP, extras, envelope) { composer, granted, requested ->
                composer.tap(granted, x, y, durationMs, requested)
            }
        }

        fun swipe(
            permit: InputPermit,
            x1: Int,
            y1: Int,
            x2: Int,
            y2: Int,
            durationMs: Long,
        ): DispatchReceipt {
            val extras = pointBundle(x1, y1).apply {
                putInt(KEY_X2, x2)
                putInt(KEY_Y2, y2)
                putLong(KEY_DURATION, durationMs)
            }
            return dispatchCall(permit, METHOD_SWIPE, extras) { composer, granted ->
                composer.swipe(granted, x1, y1, x2, y2, durationMs)
            }
        }

        fun dragBegin(permit: InputPermit, x: Int, y: Int): DispatchReceipt {
            return dispatchCall(permit, METHOD_DRAG_BEGIN, pointBundle(x, y)) { composer, granted ->
                composer.dragBegin(granted, x, y)
            }
        }

        fun pinch(
            permit: InputPermit,
            centerX: Int,
            centerY: Int,
            startSpan: Int,
            endSpan: Int,
            durationMs: Long,
        ): DispatchReceipt {
            val extras = pointBundle(centerX, centerY).apply {
                putInt(KEY_START_SPAN, startSpan)
                putInt(KEY_END_SPAN, endSpan)
                putLong(KEY_DURATION, durationMs)
            }
            return dispatchCall(permit, METHOD_PINCH, extras) { composer, granted ->
                composer.pinch(granted, centerX, centerY, startSpan, endSpan, durationMs)
            }
        }

        fun dragStep(permit: InputPermit, x: Int, y: Int, durationMs: Long): DispatchReceipt {
            val extras = pointBundle(x, y).apply { putLong(KEY_DURATION, durationMs) }
            return dispatchCall(permit, METHOD_DRAG_STEP, extras) { composer, granted ->
                composer.dragStep(granted, x, y, durationMs)
            }
        }

        fun dragEnd(permit: InputPermit): DispatchReceipt {
            return dispatchCall(permit, METHOD_DRAG_END, Bundle()) { composer, granted ->
                composer.dragEnd(granted)
            }
        }

        fun releaseBatch(scope: InputBatch): Boolean {
            val localComposer = composer()
            if (localComposer != null) {
                return localComposer.releaseBatch(scope.connectionId, scope.batchId)
            }
            val bundle = remoteCall(METHOD_RELEASE_ALL, scopeBundle(scope))
            if (bundle == null) {
                markUncertainRelease(scope, "无法确认触点释放")
                return false
            }
            return bundle.getBoolean(KEY_OK, false)
        }

        /** ContentProvider 的 Binder 线程等待，不能把等待转发到无障碍主线程。 */
        fun releaseBatchAndWait(
            scope: InputBatch,
            timeoutMs: Long = InputSession.DEFAULT_CLEANUP_TIMEOUT_MS,
        ): Boolean {
            val localComposer = composer()
            if (localComposer != null) {
                return localComposer.releaseBatchAndWait(scope.connectionId, scope.batchId, timeoutMs)
            }
            val extras = scopeBundle(scope).apply { putLong(KEY_DURATION, timeoutMs) }
            val bundle = remoteCall(METHOD_RELEASE_ALL_AND_WAIT, extras)
            if (bundle == null) {
                markUncertainRelease(scope, "无法确认触点释放")
                return false
            }
            val ok = bundle.getBoolean(KEY_OK, false)
            if (!ok) markUncertainRelease(scope, "触点释放未确认")
            return ok
        }

        private fun composer(): GestureComposer? = instance?.composer

        private fun openPermitLocal(task: InputTask, batchId: Long): PermitGrant {
            val existing = permitAuthority.activePermit()
            if (existing != null && existing.task == task && existing.batchId == batchId) {
                return if (permitAuthority.validate(existing)) {
                    PermitGrant(existing)
                } else {
                    PermitGrant(reason = "输入尚未恢复")
                }
            }
            val activeComposer = composer() ?: return PermitGrant(reason = "无障碍未连接")
            if (!activeComposer.canStartNewBatch()) {
                return PermitGrant(reason = "触点尚未释放")
            }
            return permitAuthority.open(task, batchId)
        }

        private fun handleOpenPermit(extras: Bundle?): Bundle {
            val task = parseTask(extras.string(KEY_TASK))
                ?: return openPermitBundle(PermitGrant(reason = "未知输入任务"))
            if (extras?.containsKey(KEY_BATCH_ID) != true) {
                return openPermitBundle(PermitGrant(reason = "缺少操作批次"))
            }
            val batchId = extras.getLong(KEY_BATCH_ID)
            val grant = openPermitLocal(task, batchId)
            return openPermitBundle(grant)
        }

        private fun openPermitBundle(grant: PermitGrant): Bundle = Bundle().apply {
            val permit = grant.permit
            putBoolean(KEY_OK, permit != null)
            if (permit != null) {
                putString(KEY_CONNECTION_ID, permit.connectionId)
                putLong(KEY_BATCH_ID, permit.batchId)
                putString(KEY_TASK, permit.task.name)
            } else {
                putString(KEY_REASON, grant.reason)
            }
        }

        private fun dispatchCall(
            permit: InputPermit,
            method: String,
            extras: Bundle,
            local: (GestureComposer, InputPermit) -> DispatchReceipt,
        ): DispatchReceipt = dispatchCall(permit, method, extras, null) { composer, granted, _ ->
            local(composer, granted)
        }

        private fun dispatchCall(
            permit: InputPermit,
            method: String,
            extras: Bundle,
            envelope: RealtimeActionEnvelope?,
            local: (GestureComposer, InputPermit, RealtimeActionEnvelope?) -> DispatchReceipt,
        ): DispatchReceipt {
            extras.putString(KEY_CONNECTION_ID, permit.connectionId)
            extras.putLong(KEY_BATCH_ID, permit.batchId)
            extras.putString(KEY_TASK, permit.task.name)
            val localComposer = composer()
            if (localComposer != null) return local(localComposer, permit, envelope)
            val bundle = if (envelope == null) {
                remoteCall(method, extras)
            } else {
                val grant = envelope.grant ?: return DispatchReceipt.NOT_ACCEPTED
                val pipe = try {
                    ParcelFileDescriptor.createPipe()
                } catch (_: java.io.IOException) {
                    return DispatchReceipt.NOT_ACCEPTED
                }
                pipe[0].use { reader ->
                    pipe[1].use { writer ->
                        // 只传读端。撤销直接触发 HUP，无障碍主线程不反向等待主进程。
                        grant.revoked.thenRun { writer.close() }
                        if (!grant.allows(envelope)) return DispatchReceipt.NOT_ACCEPTED
                        extras.putLong(KEY_GRANT_EPOCH, grant.epoch)
                        extras.putString(KEY_GRANT_FEATURE, grant.featureKey)
                        extras.putParcelable(KEY_ACTION_GRANT, reader)
                        remoteCall(method, extras)
                    }
                }
            }
            val receipt = parseReceipt(bundle?.getString(KEY_RECEIPT))
            if (bundle == null || receipt == null) {
                reportUnknown(permit, "手势派发结果未知")
                return DispatchReceipt.UNKNOWN
            }
            return receipt
        }

        private fun handleDispatch(
            extras: Bundle?,
            block: (GestureComposer, InputPermit) -> DispatchReceipt,
        ): Bundle = handleDispatchWithEnvelope(extras) { composer, permit, _ ->
            block(composer, permit)
        }

        private fun handleDispatchWithEnvelope(
            extras: Bundle?,
            block: (GestureComposer, InputPermit, RealtimeActionEnvelope?) -> DispatchReceipt,
        ): Bundle {
            @Suppress("DEPRECATION")
            val reader = extras?.getParcelable<ParcelFileDescriptor>(KEY_ACTION_GRANT)
            return reader.use {
                dispatchReceived(extras, reader, block)
            }
        }

        private fun dispatchReceived(
            extras: Bundle?,
            reader: ParcelFileDescriptor?,
            block: (GestureComposer, InputPermit, RealtimeActionEnvelope?) -> DispatchReceipt,
        ): Bundle {
            val activeComposer = composer() ?: return receiptBundle(DispatchReceipt.NOT_ACCEPTED)
            val permit = extras.permitOrNull() ?: return receiptBundle(DispatchReceipt.NOT_ACCEPTED)
            val hasEnvelope = extras?.containsKey(KEY_ACTION_CAPTURE_SESSION_ID) == true
            val envelope = extras.realtimeActionEnvelopeOrNull(reader)
            if ((hasEnvelope || reader != null) && envelope == null) return receiptBundle(DispatchReceipt.NOT_ACCEPTED)
            val receipt = try {
                block(activeComposer, permit, envelope)
            } catch (error: RuntimeException) {
                Log.w(TAG, "接收手势请求失败", error)
                permitAuthority.reportUnknown(permit, "手势派发结果未知")
                DispatchReceipt.UNKNOWN
            }
            return receiptBundle(receipt)
        }

        private fun handleRelease(
            extras: Bundle?,
            wait: Boolean,
            timeoutMs: Long = InputSession.DEFAULT_CLEANUP_TIMEOUT_MS,
        ): Boolean {
            val connection = extras?.getString(KEY_CONNECTION_ID) ?: return false
            if (extras?.containsKey(KEY_BATCH_ID) != true) return false
            if (!permitAuthority.allowsCleanup(connection)) return false
            val activeComposer = composer() ?: return false
            val batchId = extras.getLong(KEY_BATCH_ID)
            return if (wait) {
                activeComposer.releaseBatchAndWait(connection, batchId, timeoutMs)
            } else {
                activeComposer.releaseBatch(connection, batchId)
            }
        }

        private fun handleUncertainRelease(extras: Bundle?, reason: String): Boolean {
            val connection = extras?.getString(KEY_CONNECTION_ID) ?: return false
            if (!permitAuthority.allowsCleanup(connection)) return false
            permitAuthority.revokeActive()
            touchSafety.forceRecovery(reason)
            return true
        }

        private fun markUncertainRelease(scope: InputBatch, reason: String): Boolean {
            val extras = scopeBundle(scope).apply { putString(KEY_REASON, reason) }
            val bundle = remoteCall(METHOD_RELEASE_UNCERTAIN, extras)
            if (bundle != null) return bundle.getBoolean(KEY_OK, false)
            forceLocalRecovery(reason)
            return false
        }

        private fun forceLocalRecovery(reason: String) {
            touchSafety.forceRecovery(reason)
            val context = appContext ?: return
            context.sendBroadcast(
                Intent(ACTION_STATE_CHANGED)
                    .setPackage(context.packageName)
                    .putExtra(EXTRA_A11Y_CONNECTED, instance != null)
                    .putExtra(EXTRA_A11Y_RECONNECTED, false),
            )
        }

        private fun receiptBundle(receipt: DispatchReceipt): Bundle = Bundle().apply {
            putBoolean(KEY_OK, receipt == DispatchReceipt.ACCEPTED)
            putString(KEY_RECEIPT, receipt.name)
        }

        private fun permitBundle(permit: InputPermit): Bundle = Bundle().apply {
            putString(KEY_CONNECTION_ID, permit.connectionId)
            putLong(KEY_BATCH_ID, permit.batchId)
            putString(KEY_TASK, permit.task.name)
        }

        private fun scopeBundle(scope: InputBatch): Bundle = Bundle().apply {
            putString(KEY_CONNECTION_ID, scope.connectionId)
            putLong(KEY_BATCH_ID, scope.batchId)
        }

        private fun Bundle.putRealtimeActionEnvelope(envelope: RealtimeActionEnvelope) {
            putLong(KEY_ACTION_CAPTURE_SESSION_ID, envelope.captureSessionId)
            putLong(KEY_ACTION_CAPTURE_SEQUENCE, envelope.captureSequence)
            putLong(KEY_ACTION_TASK_GATE_EPOCH, envelope.taskGateEpoch)
            putString(KEY_ACTION_FEATURE_KEY, envelope.featureKey)
            putLong(KEY_ACTION_CAPTURED_AT_MS, envelope.capturedAtElapsedMs)
            putString(KEY_ACTION_BATCH_CONNECTION_ID, envelope.batch.connectionId)
            putLong(KEY_ACTION_BATCH_ID, envelope.batch.batchId)
        }

        private fun Bundle?.realtimeActionEnvelopeOrNull(reader: ParcelFileDescriptor?): RealtimeActionEnvelope? {
            if (this == null || reader == null ||
                !containsKey(KEY_ACTION_CAPTURE_SESSION_ID) ||
                !containsKey(KEY_ACTION_CAPTURE_SEQUENCE) ||
                !containsKey(KEY_ACTION_TASK_GATE_EPOCH) ||
                !containsKey(KEY_ACTION_FEATURE_KEY) ||
                !containsKey(KEY_ACTION_CAPTURED_AT_MS) ||
                !containsKey(KEY_ACTION_BATCH_CONNECTION_ID) ||
                !containsKey(KEY_ACTION_BATCH_ID)
            ) {
                return null
            }
            val batchConnection = getString(KEY_ACTION_BATCH_CONNECTION_ID)?.takeIf { it.isNotBlank() }
                ?: return null
            val featureKey = getString(KEY_ACTION_FEATURE_KEY)?.takeIf { it.isNotBlank() } ?: return null
            if (!containsKey(KEY_GRANT_EPOCH)) return null
            val grantFeature = getString(KEY_GRANT_FEATURE) ?: return null
            val grant = RealtimeGrant(getLong(KEY_GRANT_EPOCH), grantFeature) {
                val poll = StructPollfd().apply {
                    fd = reader.fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                }
                try {
                    poll.fd.valid() && Os.poll(arrayOf(poll), 0) == 0
                } catch (_: android.system.ErrnoException) {
                    false
                }
            }
            return RealtimeActionEnvelope(
                grant = grant,
                captureSessionId = getLong(KEY_ACTION_CAPTURE_SESSION_ID),
                captureSequence = getLong(KEY_ACTION_CAPTURE_SEQUENCE),
                taskGateEpoch = getLong(KEY_ACTION_TASK_GATE_EPOCH),
                featureKey = featureKey,
                capturedAtElapsedMs = getLong(KEY_ACTION_CAPTURED_AT_MS),
                batch = InputBatch(batchConnection, getLong(KEY_ACTION_BATCH_ID)),
            )
        }

        private fun Bundle?.permitOrNull(): InputPermit? {
            if (this == null) return null
            val connection = getString(KEY_CONNECTION_ID)?.takeIf { it.isNotBlank() } ?: return null
            if (!containsKey(KEY_BATCH_ID)) return null
            val task = parseTask(getString(KEY_TASK)) ?: return null
            return InputPermit(connection, getLong(KEY_BATCH_ID), task)
        }

        private fun Bundle?.captureSessionOrNull(): CaptureSessionInfo? {
            if (this == null || !containsKey(KEY_CAPTURE_SESSION_ID)) return null
            val width = getInt(KEY_WIDTH)
            val height = getInt(KEY_HEIGHT)
            if (width <= 0 || height <= 0) return null
            return CaptureSessionInfo(
                sessionId = getLong(KEY_CAPTURE_SESSION_ID),
                width = width,
                height = height,
                startedElapsedMs = getLong(KEY_CAPTURE_STARTED_MS),
            )
        }

        private fun Bundle?.captureFrameOrNull(): CaptureFrameMetadata? {
            if (this == null ||
                !containsKey(KEY_CAPTURE_SESSION_ID) ||
                !containsKey(KEY_CAPTURE_SEQUENCE)
            ) {
                return null
            }
            val width = getInt(KEY_WIDTH)
            val height = getInt(KEY_HEIGHT)
            if (width <= 0 || height <= 0) return null
            return CaptureFrameMetadata(
                sessionId = getLong(KEY_CAPTURE_SESSION_ID),
                sequence = getLong(KEY_CAPTURE_SEQUENCE),
                arrivalElapsedMs = getLong(KEY_CAPTURE_ARRIVAL_MS),
                width = width,
                height = height,
            )
        }

        private fun parseTask(value: String?): InputTask? {
            if (value.isNullOrBlank()) return null
            return try {
                InputTask.valueOf(value)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun parseReceipt(value: String?): DispatchReceipt? {
            if (value.isNullOrBlank()) return null
            return try {
                DispatchReceipt.valueOf(value)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun okBundle(ok: Boolean): Bundle = Bundle().apply { putBoolean(KEY_OK, ok) }

        private fun pointBundle(x: Int, y: Int): Bundle = Bundle().apply {
            putInt(KEY_X, x)
            putInt(KEY_Y, y)
        }

        private fun Bundle?.int(key: String): Int = this?.getInt(key) ?: 0

        private fun Bundle?.long(key: String, default: Long): Long = this?.getLong(key, default) ?: default

        private fun Bundle?.string(key: String): String = this?.getString(key).orEmpty()

        private fun remoteStatus(): Bundle? = remoteCall(METHOD_STATUS)

        private fun remoteCall(method: String, extras: Bundle? = null): Bundle? {
            val ctx = appContext ?: return null
            return try {
                ctx.contentResolver.call(bridgeUri(ctx), method, null, extras)
            } catch (_: Exception) {
                null
            }
        }

        private fun bridgeUri(context: Context): Uri {
            return Uri.parse("content://${context.packageName}$AUTHORITY_SUFFIX")
        }

        private const val ACTION_ACCESSIBILITY_DETAILS_SETTINGS =
            "android.settings.ACCESSIBILITY_DETAILS_SETTINGS"
        private const val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
        private const val EXTRA_SHOW_FRAGMENT_ARGS = ":settings:show_fragment_args"
    }
}
