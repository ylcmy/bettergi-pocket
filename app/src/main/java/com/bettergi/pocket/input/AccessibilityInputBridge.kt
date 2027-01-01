package com.bettergi.pocket.input

internal object AccessibilityInputBridge : InputBridge {
    override fun openPermit(task: InputTask, batchId: Long): PermitGrant {
        return InputAccessibilityService.openPermit(task, batchId)
    }

    override fun openPermit(task: InputTask, batchId: Long, boundPackage: String?): PermitGrant {
        return InputAccessibilityService.openPermit(task, batchId, boundPackage)
    }

    override fun reopenPermit(review: PermitReview, batchId: Long): PermitGrant =
        InputAccessibilityService.openPermit(InputTask.PATHING, batchId, review.previous.packageName, review)

    override fun revokePermit(permit: InputPermit): Boolean {
        return InputAccessibilityService.revokePermit(permit)
    }

    override fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean {
        return InputAccessibilityService.releaseBatchAndWait(scope, timeoutMs)
    }

    override fun reportUnknown(permit: InputPermit, reason: String): Boolean {
        return InputAccessibilityService.reportUnknown(permit, reason)
    }

    override fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt {
        return dispatch(permit, gesture, envelope = null)
    }

    override fun dispatch(
        permit: InputPermit,
        gesture: InputGesture,
        envelope: RealtimeActionEnvelope?,
    ): DispatchReceipt {
        return when (gesture) {
            is InputGesture.Tap ->
                InputAccessibilityService.tap(permit, gesture.x, gesture.y, gesture.durationMs, envelope, gesture.gadget)
            is InputGesture.PadHold ->
                if (envelope == null) InputAccessibilityService.padHold(permit, gesture.x, gesture.y)
                else DispatchReceipt.NOT_ACCEPTED
            InputGesture.PadRelease ->
                if (envelope == null) InputAccessibilityService.padRelease(permit)
                else DispatchReceipt.NOT_ACCEPTED
            is InputGesture.ButtonDown ->
                if (envelope == null) {
                    InputAccessibilityService.buttonDown(permit, gesture.id, gesture.x, gesture.y)
                } else {
                    DispatchReceipt.NOT_ACCEPTED
                }
            is InputGesture.ButtonUp ->
                if (envelope == null) InputAccessibilityService.buttonUp(permit, gesture.id)
                else DispatchReceipt.NOT_ACCEPTED
            is InputGesture.Swipe -> if (envelope == null) {
                InputAccessibilityService.swipe(
                    permit = permit,
                    x1 = gesture.x1,
                    y1 = gesture.y1,
                    x2 = gesture.x2,
                    y2 = gesture.y2,
                    durationMs = gesture.durationMs,
                )
            } else {
                DispatchReceipt.NOT_ACCEPTED
            }
            is InputGesture.Pinch -> if (envelope == null) {
                InputAccessibilityService.pinch(
                    permit = permit,
                    centerX = gesture.centerX,
                    centerY = gesture.centerY,
                    startSpan = gesture.startSpan,
                    endSpan = gesture.endSpan,
                    durationMs = gesture.durationMs,
                )
            } else {
                DispatchReceipt.NOT_ACCEPTED
            }
            is InputGesture.DragBegin ->
                if (envelope == null) InputAccessibilityService.dragBegin(permit, gesture.x, gesture.y)
                else DispatchReceipt.NOT_ACCEPTED
            is InputGesture.DragStep ->
                if (envelope == null) {
                    InputAccessibilityService.dragStep(permit, gesture.x, gesture.y, gesture.durationMs)
                } else {
                    DispatchReceipt.NOT_ACCEPTED
                }
            InputGesture.DragEnd ->
                if (envelope == null) InputAccessibilityService.dragEnd(permit)
                else DispatchReceipt.NOT_ACCEPTED
        }
    }
}

internal val sharedInputChannel: MainInputChannel by lazy {
    MainInputChannel(AccessibilityInputBridge)
}
