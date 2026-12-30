package com.bettergi.pocket.input

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureSessionInfo
import com.bettergi.pocket.genshin.GenshinPackages
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.IntSize

enum class ForegroundStatus {
    FOREGROUND,
    BACKGROUND,
    UNKNOWN,
}

enum class ForegroundReason {
    NOT_CONNECTED,
    WAITING_WINDOW_EVIDENCE,
    TRUSTED_GAME,
    OTHER_APP,
    SYSTEM_OBSTRUCTION,
    LOCK_SCREEN,
    SPLIT_OR_SMALL_WINDOW,
    VISIBILITY_UNAVAILABLE,
    PACKAGE_EVIDENCE_MISSING,
    OWN_WINDOW_ACTIVE,
    SIGNAL_CONFLICT,
    EVIDENCE_EXPIRED,
}

data class ForegroundState(
    val status: ForegroundStatus,
    val reasonCode: ForegroundReason,
    val reason: String,
    val observedAtElapsedMs: Long,
    val connectionId: String? = null,
    val packageName: String? = null,
)

enum class WindowKind {
    APPLICATION,
    OVERLAY,
    SYSTEM_UI,
    SYSTEM_DIALOG,
    PERMISSION_DIALOG,
    LOCK_SCREEN,
    INPUT_METHOD,
    SPLIT_SCREEN,
}

data class WindowEvidence(
    val packageName: String?,
    val kind: WindowKind = WindowKind.APPLICATION,
    val bounds: IntRect? = null,
    val visible: Boolean? = null,
    val active: Boolean? = null,
    val focused: Boolean? = null,
)

data class UsageQueryTicket(
    val requestId: Long,
    val connectionId: String,
    val issuedAtElapsedMs: Long,
    val windowRevision: Long,
)

data class UsageObservation(
    val packageName: String,
    val foreground: Boolean,
    val eventElapsedMs: Long? = null,
)

data class CaptureEvidenceSnapshot(
    val sessionId: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val lastSequence: Long? = null,
    val lastArrivalElapsedMs: Long? = null,
)

internal const val REVIEW_WINDOW_MS = 1_000L

data class PermitReview(val previous: InputPermit, val deadlineElapsedMs: Long)

internal class ForegroundPermitGuard(
    private val evidence: ForegroundEvidenceAuthority,
    private val permits: InputPermitAuthority,
    private val onRevoked: (InputBatch, String, Long) -> Unit,
) {
    // 主进程可能在两次读取之间错过切出，保留原批次的复核资格直到失效或被消费。
    private var pending: PermitReview? = null
    private var foregroundRestored = false

    inline fun <T> refresh(update: () -> T): T {
        // A late refresh must not hide an expired frame or window before revocation.
        enforce()
        return update().also { enforce() }
    }

    @Synchronized
    fun reopen(review: PermitReview, batchId: Long): PermitGrant {
        val saved = pending
        if (saved == null || saved.previous != review.previous) return PermitGrant(reason = "前台复核已失效")
        pending = null
        val deadline = minOf(saved.deadlineElapsedMs, review.deadlineElapsedMs)
        return permits.open(InputTask.PATHING, batchId, saved.previous.packageName) {
            permits.currentConnectionId() == saved.previous.connectionId &&
                permits.activePermit() == null && evidence.nowElapsedMs() < deadline
        }
    }

    @Synchronized
    fun enforce() {
        val active = permits.activePermit()
        if (active == null) {
            val review = pending ?: return
            val state = evidence.snapshot()
            if (state.connectionId != review.previous.connectionId ||
                evidence.nowElapsedMs() >= review.deadlineElapsedMs) {
                pending = null
                return
            }
            if (state.status == ForegroundStatus.BACKGROUND ||
                (state.status == ForegroundStatus.UNKNOWN && foregroundRestored) ||
                state.reasonCode == ForegroundReason.LOCK_SCREEN ||
                (state.status == ForegroundStatus.FOREGROUND && state.packageName != review.previous.packageName)) {
                pending = null
                onRevoked(review.previous.batch, state.reason, -1L)
            } else if (state.status == ForegroundStatus.FOREGROUND) {
                foregroundRestored = true
            }
            return
        }
        pending = null
        val reason = evidence.businessInputBlockReason(active.packageName) ?: return
        val state = evidence.snapshot()
        if (!permits.revoke(active)) return
        val unknown = state.status == ForegroundStatus.UNKNOWN &&
            state.reasonCode != ForegroundReason.LOCK_SCREEN && state.reasonCode != ForegroundReason.NOT_CONNECTED
        if (unknown && active.task == InputTask.PATHING) {
            foregroundRestored = false
            pending = PermitReview(active, state.observedAtElapsedMs + REVIEW_WINDOW_MS)
        }
        onRevoked(active.batch, reason, if (unknown) state.observedAtElapsedMs else -1L)
    }
}

class ForegroundEvidenceAuthority(
    private val selfPackage: String,
    internal val nowElapsedMs: () -> Long,
    private val windowEvidenceTtlMs: Long = 1_500L,
    private val usageSignalTtlMs: Long = 3_000L,
    private val usageQueryMaxAgeMs: Long = 3_000L,
    private val captureFrameTtlMs: Long = 500L,
) {
    private var transition: WindowEvidence? = null
    private var lastProjectionCheck = 0L
    private var connectionId: String? = null
    private var windowAssessment: WindowAssessment? = null
    private var lastWindowObservedAt = 0L
    private var lastAssessmentSignature: Any? = null
    private var windowChangedAt = 0L
    private var windowRevision = 0L
    private var latestUsageRequestId = 0L
    private var latestAcceptedUsageRequestId = 0L
    private var usageRecord: UsageRecord? = null
    private var lastDisplaySize: IntSize? = null
    private var capture: CaptureRecord? = null
    private var lastCaptureStartedAt = Long.MIN_VALUE

    @Synchronized
    fun connect(connectionId: String): ForegroundState {
        transition = null
        windowChangedAt = nowElapsedMs()
        this.connectionId = connectionId
        windowAssessment = null
        lastWindowObservedAt = 0L
        lastAssessmentSignature = null
        windowRevision = 0L
        latestUsageRequestId = 0L
        latestAcceptedUsageRequestId = 0L
        usageRecord = null
        lastDisplaySize = null
        capture = null
        lastCaptureStartedAt = Long.MIN_VALUE
        return ForegroundState(
            status = ForegroundStatus.UNKNOWN,
            reasonCode = ForegroundReason.WAITING_WINDOW_EVIDENCE,
            reason = "等待原神窗口证据",
            observedAtElapsedMs = nowElapsedMs(),
            connectionId = connectionId,
        )
    }

    @Synchronized
    fun disconnect(connectionId: String): ForegroundState {
        if (this.connectionId == connectionId) {
            this.connectionId = null
            windowAssessment = null
            lastWindowObservedAt = 0L
            lastAssessmentSignature = null
            windowRevision = 0L
            latestUsageRequestId = 0L
            latestAcceptedUsageRequestId = 0L
            usageRecord = null
            lastDisplaySize = null
            capture = null
            lastCaptureStartedAt = Long.MIN_VALUE
        }
        return ForegroundState(
            status = ForegroundStatus.UNKNOWN,
            reasonCode = ForegroundReason.NOT_CONNECTED,
            reason = "无障碍未连接",
            observedAtElapsedMs = nowElapsedMs(),
        )
    }

    @Synchronized
    fun windowChanged(pkg: String?, fullScreen: Boolean) {
        if (connectionId == null) return
        val kind = when {
            isSystemBlockingPackage(pkg) -> WindowKind.SYSTEM_DIALOG
            !fullScreen && pkg != null -> WindowKind.SPLIT_SCREEN
            else -> WindowKind.APPLICATION
        }
        transition = WindowEvidence(pkg, kind, active = true, focused = true)
        lastProjectionCheck = nowElapsedMs()
    }

    @Synchronized
    fun captureVisibility(sessionId: Long, visible: Boolean) {
        val current = capture?.takeIf { it.sessionId == sessionId } ?: return
        current.visible = visible
        if (!visible) {
            transition = null
            observeWindows(lastDisplaySize, emptyList())
        }
    }

    @Synchronized
    fun observeProjection(display: IntSize?, locked: Boolean): ForegroundState {
        val now = nowElapsedMs()
        val current = capture
        if (locked || display == null || now - lastProjectionCheck > windowEvidenceTtlMs) {
            transition = null
        }
        val window = when {
            locked -> WindowEvidence("android", WindowKind.LOCK_SCREEN)
            else -> transition
        }
        val frameAt = current?.lastArrivalElapsedMs
        val fresh = frameAt != null && now - frameAt in 0..captureFrameTtlMs
        val evidence = window?.copy(
            bounds = current?.let { IntRect(0, 0, it.width, it.height) },
            visible = current?.visible == true && fresh,
        )
        if (fresh && current?.visible == true && current.width == display?.width && current.height == display.height) {
            lastProjectionCheck = now
        } else if (windowAssessment?.kind == AssessmentKind.GAME) {
            transition = null
        }
        return observeWindows(display, listOfNotNull(evidence), now)
    }

    @Synchronized
    fun observeWindows(
        displaySize: IntSize?,
        windows: List<WindowEvidence>,
        observedAtElapsedMs: Long = nowElapsedMs(),
    ): ForegroundState {
        val connection = connectionId ?: return snapshot(observedAtElapsedMs)
        val candidates = windows
            .filterNot(::isIgnoredOwnOverlay)
            .filterNot { isNonBlockingSystemChrome(it, displaySize) }
        if (candidates.isEmpty() && windows.any(::isIgnoredOwnOverlay)) {
            return snapshot(observedAtElapsedMs)
        }
        if (observedAtElapsedMs < lastWindowObservedAt) return snapshot()
        lastDisplaySize = displaySize

        val assessment = assess(displaySize, candidates)
        if (assessment.signature != lastAssessmentSignature) {
            lastAssessmentSignature = assessment.signature
            windowChangedAt = observedAtElapsedMs
            windowRevision += 1L
            usageRecord = null
        }
        windowAssessment = assessment
        lastWindowObservedAt = observedAtElapsedMs
        return stateLocked(connection, assessment, observedAtElapsedMs, observedAtElapsedMs)
    }

    @Synchronized
    fun snapshot(observedAtElapsedMs: Long = nowElapsedMs()): ForegroundState {
        val connection = connectionId ?: return ForegroundState(
            status = ForegroundStatus.UNKNOWN,
            reasonCode = ForegroundReason.NOT_CONNECTED,
            reason = "无障碍未连接",
            observedAtElapsedMs = observedAtElapsedMs,
        )
        val assessment = windowAssessment ?: return ForegroundState(
            status = ForegroundStatus.UNKNOWN,
            reasonCode = ForegroundReason.WAITING_WINDOW_EVIDENCE,
            reason = "等待原神窗口证据",
            observedAtElapsedMs = lastWindowObservedAt.takeIf { it > 0L } ?: observedAtElapsedMs,
            connectionId = connection,
        )
        if (observedAtElapsedMs - lastWindowObservedAt > windowEvidenceTtlMs) {
            return ForegroundState(
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.EVIDENCE_EXPIRED,
                reason = "前台证据已过期",
                observedAtElapsedMs = lastWindowObservedAt,
                connectionId = connection,
            )
        }
        return stateLocked(connection, assessment, lastWindowObservedAt, observedAtElapsedMs)
    }

    @Synchronized
    fun beginUsageQuery(observedAtElapsedMs: Long = nowElapsedMs()): UsageQueryTicket? {
        val connection = connectionId ?: return null
        latestUsageRequestId += 1L
        return UsageQueryTicket(
            requestId = latestUsageRequestId,
            connectionId = connection,
            issuedAtElapsedMs = observedAtElapsedMs,
            windowRevision = windowRevision,
        )
    }

    @Synchronized
    fun completeUsageQuery(
        ticket: UsageQueryTicket,
        observation: UsageObservation?,
        observedAtElapsedMs: Long = nowElapsedMs(),
    ): Boolean {
        if (ticket.connectionId != connectionId) return false
        if (ticket.requestId != latestUsageRequestId) return false
        if (ticket.requestId <= latestAcceptedUsageRequestId) return false
        if (ticket.windowRevision != windowRevision) return false
        if (observedAtElapsedMs < ticket.issuedAtElapsedMs) return false
        if (observedAtElapsedMs - ticket.issuedAtElapsedMs > usageQueryMaxAgeMs) return false
        latestAcceptedUsageRequestId = ticket.requestId
        if (observation == null) return true
        val eventAt = observation.eventElapsedMs ?: ticket.issuedAtElapsedMs
        if (eventAt < windowChangedAt || observedAtElapsedMs - eventAt !in 0..usageSignalTtlMs) return false
        if (eventAt <= (usageRecord?.observedAtElapsedMs ?: Long.MIN_VALUE)) return false
        usageRecord = UsageRecord(observation, eventAt)
        if (snapshot(observedAtElapsedMs).status != ForegroundStatus.FOREGROUND) transition = null
        return true
    }

    @Synchronized
    fun onCaptureSessionStarted(
        info: CaptureSessionInfo,
        observedAtElapsedMs: Long = nowElapsedMs(),
    ): Boolean {
        if (connectionId == null || info.width <= 0 || info.height <= 0) return false
        if (info.startedElapsedMs < lastCaptureStartedAt) return false
        if (capture != null) {
            transition = null
            observeWindows(lastDisplaySize, emptyList(), observedAtElapsedMs)
        }
        lastCaptureStartedAt = info.startedElapsedMs
        capture = CaptureRecord(
            sessionId = info.sessionId,
            width = info.width,
            height = info.height,
            startedAtElapsedMs = info.startedElapsedMs,
        )
        return true
    }

    @Synchronized
    fun onCaptureFrame(
        metadata: CaptureFrameMetadata,
        observedAtElapsedMs: Long = nowElapsedMs(),
    ): Boolean {
        if (connectionId == null) return false
        val current = capture ?: return false
        if (current.sessionId != metadata.sessionId) return false
        if (metadata.sequence <= (current.lastSequence ?: 0L)) return false
        if (metadata.width <= 0 || metadata.height <= 0) return false
        if (metadata.arrivalElapsedMs !in (current.lastArrivalElapsedMs ?: current.startedAtElapsedMs)..observedAtElapsedMs) return false
        current.lastSequence = metadata.sequence
        current.lastArrivalElapsedMs = metadata.arrivalElapsedMs
        current.lastWidth = metadata.width
        current.lastHeight = metadata.height
        return true
    }

    @Synchronized
    fun onCaptureSessionStopped(
        sessionId: Long,
        observedAtElapsedMs: Long = nowElapsedMs(),
    ): Boolean {
        if (capture?.sessionId != sessionId) return false
        capture = null
        transition = null
        observeWindows(lastDisplaySize, emptyList(), observedAtElapsedMs)
        return true
    }

    @Synchronized
    fun captureSnapshot(observedAtElapsedMs: Long = nowElapsedMs()): CaptureEvidenceSnapshot {
        val current = capture
        return CaptureEvidenceSnapshot(
            sessionId = current?.sessionId,
            width = current?.width,
            height = current?.height,
            lastSequence = current?.lastSequence,
            lastArrivalElapsedMs = current?.lastArrivalElapsedMs,
        )
    }

    @Synchronized
    fun businessInputBlockReason(
        boundPackage: String?,
        observedAtElapsedMs: Long = nowElapsedMs(),
    ): String? {
        val foreground = snapshot(observedAtElapsedMs)
        if (foreground.status != ForegroundStatus.FOREGROUND || foreground.packageName == null) {
            return foreground.reason
        }
        if (boundPackage != null) {
            if (!GenshinPackages.isSupportedGamePackage(boundPackage)) {
                return "不支持的客户端：$boundPackage"
            }
            if (boundPackage != foreground.packageName) {
                return "绑定的客户端不在前台：$boundPackage"
            }
        }
        val display = lastDisplaySize ?: return "缺少屏幕尺寸"
        val current = capture ?: return "缺少屏幕采集会话"
        if (current.visible == false) return "采集内容不可见"
        if (current.width != display.width || current.height != display.height) {
            return "屏幕采集尺寸与屏幕不匹配"
        }
        val frameAt = current.lastArrivalElapsedMs ?: return "等待新采集画面"
        if (frameAt < windowChangedAt) return "等待切入后的新采集画面"
        if (current.lastWidth != display.width || current.lastHeight != display.height) {
            return "采集画面尺寸与屏幕不匹配"
        }
        if (observedAtElapsedMs - frameAt !in 0..captureFrameTtlMs) return "新采集画面已过期"
        return null
    }

    private fun stateLocked(
        connection: String,
        assessment: WindowAssessment,
        observedAt: Long,
        now: Long,
    ): ForegroundState {
        val usage = usageRecord?.takeIf { now - it.observedAtElapsedMs <= usageSignalTtlMs }
        val combined = combine(assessment, usage)
        return ForegroundState(
            status = combined.status,
            reasonCode = combined.reasonCode,
            reason = combined.reason,
            observedAtElapsedMs = maxOf(observedAt, usage?.observedAtElapsedMs ?: 0L),
            connectionId = connection,
            packageName = combined.packageName.takeIf { combined.status == ForegroundStatus.FOREGROUND },
        )
    }

    private fun assess(displaySize: IntSize?, windows: List<WindowEvidence>): WindowAssessment {
        if (displaySize == null || displaySize.width <= 0 || displaySize.height <= 0) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.VISIBILITY_UNAVAILABLE,
                reason = "缺少屏幕尺寸",
                signature = "missing-display:$displaySize",
            )
        }
        if (windows.isEmpty()) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.VISIBILITY_UNAVAILABLE,
                reason = "缺少窗口可见性证据",
                signature = "no-windows:$displaySize",
            )
        }
        val activeGames = windows
            .filter { it.visible == true && it.active == true }
            .mapNotNull { it.packageName?.takeIf(GenshinPackages::isSupportedGamePackage) }
            .toSet()
        if (activeGames.size > 1) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.SIGNAL_CONFLICT,
                reason = "前台信号冲突",
                signature = "conflict-games:$activeGames:$displaySize",
            )
        }
        val top = windows.first()
        val pkg = top.packageName
        val fullScreen = isFullScreen(top.bounds, displaySize)
        if (top.kind == WindowKind.LOCK_SCREEN) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.LOCK_SCREEN,
                reason = "锁屏遮挡",
                signature = "lock:$displaySize",
            )
        }
        if (top.kind in SYSTEM_OBSTRUCTION_KINDS || isSystemBlockingPackage(pkg)) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.SYSTEM_OBSTRUCTION,
                reason = if (top.kind == WindowKind.SYSTEM_UI) "通知栏或系统界面遮挡" else "权限或系统弹窗遮挡",
                signature = "system:$pkg:${top.kind}:$displaySize",
            )
        }
        if (top.kind == WindowKind.SPLIT_SCREEN) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.SPLIT_OR_SMALL_WINDOW,
                reason = "疑似分屏或小窗",
                signature = "split:$displaySize",
            )
        }
        if (pkg == selfPackage) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.OWN_WINDOW_ACTIVE,
                reason = "应用自身窗口在前台",
                signature = "self:$displaySize",
            )
        }
        if (top.bounds == null) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.VISIBILITY_UNAVAILABLE,
                reason = "缺少窗口尺寸证据",
                signature = "missing-bounds:$pkg:$displaySize",
            )
        }
        if (pkg == null) {
            if (!fullScreen) {
                return WindowAssessment(
                    kind = AssessmentKind.NEGATIVE,
                    status = ForegroundStatus.UNKNOWN,
                    reasonCode = ForegroundReason.SPLIT_OR_SMALL_WINDOW,
                    reason = "疑似分屏或小窗",
                    signature = "missing-package-not-full:$displaySize",
                )
            }
            if (top.visible != true || top.active != true || top.focused != true) {
                return WindowAssessment(
                    kind = AssessmentKind.NEGATIVE,
                    status = ForegroundStatus.UNKNOWN,
                    reasonCode = ForegroundReason.VISIBILITY_UNAVAILABLE,
                    reason = "缺少可用可见性证据",
                    signature = "missing-package-visible:$displaySize",
                )
            }
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.PACKAGE_EVIDENCE_MISSING,
                reason = "缺少应用包名证据",
                signature = "missing-package:$displaySize",
            )
        }
        if (GenshinPackages.isSupportedGamePackage(pkg)) {
            if (!fullScreen) {
                return WindowAssessment(
                    kind = AssessmentKind.NEGATIVE,
                    status = ForegroundStatus.UNKNOWN,
                    reasonCode = ForegroundReason.SPLIT_OR_SMALL_WINDOW,
                    reason = "疑似分屏或小窗",
                    signature = "not-fullscreen:$pkg:${top.bounds}:$displaySize",
                )
            }
            if (top.visible != true || top.active != true || top.focused != true) {
                return WindowAssessment(
                    kind = AssessmentKind.NEGATIVE,
                    status = ForegroundStatus.UNKNOWN,
                    reasonCode = ForegroundReason.VISIBILITY_UNAVAILABLE,
                    reason = "缺少可用可见性证据",
                    signature = "not-visible:$pkg:${top.visible}:${top.active}",
                )
            }
            return WindowAssessment(
                kind = AssessmentKind.GAME,
                status = ForegroundStatus.FOREGROUND,
                reasonCode = ForegroundReason.TRUSTED_GAME,
                reason = "原神在前台",
                packageName = pkg,
                signature = "game:$pkg:$displaySize",
            )
        }
        if (!fullScreen) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.SPLIT_OR_SMALL_WINDOW,
                reason = "疑似分屏或小窗",
                signature = "other-not-full:$pkg:${top.bounds}:$displaySize",
            )
        }
        if (top.visible != true || top.active != true || top.focused != true) {
            return WindowAssessment(
                kind = AssessmentKind.NEGATIVE,
                status = ForegroundStatus.UNKNOWN,
                reasonCode = ForegroundReason.VISIBILITY_UNAVAILABLE,
                reason = "缺少可用可见性证据",
                signature = "other-not-visible:$pkg:${top.visible}:${top.active}",
            )
        }
        return WindowAssessment(
            kind = AssessmentKind.OTHER,
            status = ForegroundStatus.BACKGROUND,
            reasonCode = ForegroundReason.OTHER_APP,
            reason = "其他应用在前台：$pkg",
            signature = "other:$pkg:$displaySize",
        )
    }

    private fun combine(
        assessment: WindowAssessment,
        usage: UsageRecord?,
    ): CombinedState {
        val observation = usage?.observation
        if (assessment.kind == AssessmentKind.GAME) {
            if (observation == null) return assessment.asState()
            if (!observation.foreground) {
                return if (GenshinPackages.isSupportedGamePackage(observation.packageName)) {
                    conflictState()
                } else {
                    assessment.asState()
                }
            }
            if (observation.packageName == assessment.packageName) return assessment.asState()
            if (isSystemBlockingPackage(observation.packageName)) return systemObstruction()
            return conflictState()
        }
        if (assessment.kind == AssessmentKind.OTHER) {
            if (observation == null) return assessment.asState()
            if (observation.foreground) {
                if (isSystemBlockingPackage(observation.packageName)) return systemObstruction()
                if (GenshinPackages.isSupportedGamePackage(observation.packageName) &&
                    observation.packageName != assessment.packageName
                ) {
                    return conflictState()
                }
            }
            return assessment.asState()
        }
        return assessment.asState()
    }

    private fun WindowAssessment.asState() = CombinedState(
        status = status,
        reasonCode = reasonCode,
        reason = reason,
        packageName = packageName,
    )

    private fun conflictState() = CombinedState(
        status = ForegroundStatus.UNKNOWN,
        reasonCode = ForegroundReason.SIGNAL_CONFLICT,
        reason = "前台信号冲突",
    )

    private fun systemObstruction() = CombinedState(
        status = ForegroundStatus.UNKNOWN,
        reasonCode = ForegroundReason.SYSTEM_OBSTRUCTION,
        reason = "通知栏或系统弹窗遮挡",
    )

    private fun isIgnoredOwnOverlay(window: WindowEvidence): Boolean {
        return window.packageName == selfPackage &&
            window.kind == WindowKind.OVERLAY && window.active == false &&
            window.focused == false
    }

    private fun isNonBlockingSystemChrome(window: WindowEvidence, displaySize: IntSize?): Boolean {
        if (window.kind != WindowKind.SYSTEM_UI || window.packageName != "com.android.systemui") return false
        if (window.active != false || window.focused != false) return false
        return displaySize == null || !isFullScreen(window.bounds, displaySize)
    }

    private fun isSystemBlockingPackage(packageName: String?): Boolean {
        return packageName == "com.android.systemui" ||
            packageName == "com.android.permissioncontroller" ||
            packageName == "com.google.android.permissioncontroller" ||
            packageName == "com.android.settings" ||
            packageName == "android"
    }

    private fun isFullScreen(bounds: IntRect?, displaySize: IntSize): Boolean {
        return bounds != null &&
            bounds.x == 0 &&
            bounds.y == 0 &&
            bounds.width == displaySize.width &&
            bounds.height == displaySize.height
    }

    private data class WindowAssessment(
        val kind: AssessmentKind,
        val status: ForegroundStatus,
        val reasonCode: ForegroundReason,
        val reason: String,
        val packageName: String? = null,
        val signature: Any,
    )

    private enum class AssessmentKind {
        GAME,
        OTHER,
        NEGATIVE,
    }

    private data class UsageRecord(
        val observation: UsageObservation,
        val observedAtElapsedMs: Long,
    )

    private data class CaptureRecord(
        val sessionId: Long,
        val width: Int,
        val height: Int,
        val startedAtElapsedMs: Long,
        var lastSequence: Long? = null,
        var lastArrivalElapsedMs: Long? = null,
        var visible: Boolean? = null,
        var lastWidth: Int = 0,
        var lastHeight: Int = 0,
    )

    private data class CombinedState(
        val status: ForegroundStatus,
        val reasonCode: ForegroundReason,
        val reason: String,
        val packageName: String? = null,
    )

    private companion object {
        val SYSTEM_OBSTRUCTION_KINDS = setOf(
            WindowKind.SYSTEM_UI,
            WindowKind.SYSTEM_DIALOG,
            WindowKind.PERMISSION_DIALOG,
            WindowKind.INPUT_METHOD,
        )
    }
}
