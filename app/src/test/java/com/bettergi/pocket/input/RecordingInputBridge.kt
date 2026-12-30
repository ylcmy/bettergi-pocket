package com.bettergi.pocket.input

import java.util.concurrent.CopyOnWriteArrayList

internal class RecordingInputBridge : InputBridge {
    val events = CopyOnWriteArrayList<String>()
    override fun openPermit(task: InputTask, batchId: Long): PermitGrant {
        events += "open:$batchId"
        return PermitGrant(InputPermit("conn", batchId, task))
    }
    override fun revokePermit(permit: InputPermit): Boolean {
        events += "revoke:${permit.batchId}"
        return true
    }
    override fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean {
        events += "cleanup:${scope.batchId}"
        return true
    }
    override fun reportUnknown(permit: InputPermit, reason: String): Boolean = true
    override fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt {
        events += "dispatch:${gesture.kind}"
        return DispatchReceipt.ACCEPTED
    }
}
