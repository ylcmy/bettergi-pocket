package com.bettergi.pocket.input

internal object AccessibilityInputBridge : InputBridge {
    override fun openPermit(task: InputTask, batchId: Long): PermitGrant {
        return InputAccessibilityService.openPermit(task, batchId)
    }

    override fun openPermit(task: InputTask, batchId: Long, boundPackage: String?): PermitGrant {
        return InputAccessibilityService.openPermit(task, batchId, boundPackage)
    }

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
        return when (gesture) {
            is InputGesture.Tap ->
                InputAccessibilityService.tap(permit, gesture.x, gesture.y, gesture.durationMs)
            is InputGesture.PadHold ->
                InputAccessibilityService.padHold(permit, gesture.x, gesture.y)
            InputGesture.PadRelease ->
                InputAccessibilityService.padRelease(permit)
            is InputGesture.ButtonDown ->
                InputAccessibilityService.buttonDown(permit, gesture.id, gesture.x, gesture.y)
            is InputGesture.ButtonUp ->
                InputAccessibilityService.buttonUp(permit, gesture.id)
            is InputGesture.Swipe -> InputAccessibilityService.swipe(
                permit,
                gesture.x1,
                gesture.y1,
                gesture.x2,
                gesture.y2,
                gesture.durationMs,
            )
            is InputGesture.Pinch -> InputAccessibilityService.pinch(
                permit,
                gesture.centerX,
                gesture.centerY,
                gesture.startSpan,
                gesture.endSpan,
                gesture.durationMs,
            )
            is InputGesture.DragBegin ->
                InputAccessibilityService.dragBegin(permit, gesture.x, gesture.y)
            is InputGesture.DragStep ->
                InputAccessibilityService.dragStep(permit, gesture.x, gesture.y, gesture.durationMs)
            InputGesture.DragEnd -> InputAccessibilityService.dragEnd(permit)
        }
    }
}

internal val sharedInputChannel: MainInputChannel by lazy {
    MainInputChannel(AccessibilityInputBridge)
}
