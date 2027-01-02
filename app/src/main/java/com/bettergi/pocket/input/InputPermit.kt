package com.bettergi.pocket.input

import java.util.UUID

enum class InputTask {
    REALTIME,
    PATHING,
    DEBUG,
}

data class InputBatch(
    val connectionId: String,
    val batchId: Long,
)

data class InputPermit(
    val connectionId: String,
    val batchId: Long,
    val task: InputTask,
    val packageName: String = "",
) {
    val batch: InputBatch get() = InputBatch(connectionId, batchId)
}

data class PermitGrant(
    val permit: InputPermit? = null,
    val reason: String? = null,
)

enum class DispatchReceipt {
    ACCEPTED,
    NOT_ACCEPTED,
    UNKNOWN,
}

/** 单次小道具请求，截止（含）与派发时间均使用 elapsedRealtime 毫秒。 */
class GadgetTap(val validThroughMs: Long) {
    @Volatile
    var dispatchedAtMs: Long? = null
        internal set
}

data class DispatchAttempt(
    val receipt: DispatchReceipt,
    val reachedSystem: Boolean,
)

internal class InputPermitAuthority(
    private val newConnectionId: () -> String = { UUID.randomUUID().toString() },
    private val inputAllowed: () -> Boolean = { true },
    private val onUnknown: (String) -> Unit = {},
    private val permitAllowed: (InputPermit) -> Boolean = { true },
) {
    private var connectionId: String? = null
    private var active: InputPermit? = null
    private val revokedBatches = HashSet<Long>()

    @Synchronized
    fun connect(): String {
        active?.let { revokedBatches += it.batchId }
        active = null
        return newConnectionId().also { connectionId = it }
    }

    @Synchronized
    fun disconnect(disconnectedConnection: String) {
        if (connectionId != disconnectedConnection) return
        active?.let { revokedBatches += it.batchId }
        active = null
        connectionId = null
    }

    @Synchronized
    fun open(task: InputTask, batchId: Long): PermitGrant = open(task, batchId, "")

    @Synchronized
    fun open(
        task: InputTask,
        batchId: Long,
        packageName: String,
        canGrant: () -> Boolean = { true },
    ): PermitGrant {
        val connection = connectionId ?: return PermitGrant(reason = "无障碍未连接")
        active?.let { current ->
            if (current.batchId == batchId) {
                if (current.task != task) return PermitGrant(reason = "操作批次已绑定其他任务")
                if (current.packageName != packageName) return PermitGrant(reason = "操作批次已绑定其他客户端")
                return if (validate(current) && canGrant()) PermitGrant(current) else PermitGrant(reason = "输入许可条件不满足")
            }
        }
        if (batchId in revokedBatches) return PermitGrant(reason = "操作批次已撤销")
        if (!inputAllowed()) return PermitGrant(reason = "输入尚未恢复")
        val permit = InputPermit(connection, batchId, task, packageName)
        if (!permitAllowed(permit) || !canGrant()) return PermitGrant(reason = "输入许可条件不满足")
        active?.let { revokedBatches += it.batchId }
        active = permit
        return PermitGrant(permit)
    }

    @Synchronized
    fun revoke(permit: InputPermit): Boolean {
        if (active != permit) return false
        active = null
        revokedBatches += permit.batchId
        return true
    }

    @Synchronized
    fun revokeActive(): InputPermit? {
        val permit = active ?: return null
        active = null
        revokedBatches += permit.batchId
        return permit
    }

    @Synchronized
    fun activePermit(): InputPermit? = active

    @Synchronized
    fun currentConnectionId(): String? = connectionId

    @Synchronized
    fun validate(permit: InputPermit): Boolean {
        return connectionId == permit.connectionId &&
            active == permit &&
            inputAllowed() &&
            permitAllowed(permit) &&
            permit.batchId !in revokedBatches
    }

    @Synchronized
    fun allowsCleanup(connection: String): Boolean = connectionId == connection

    fun dispatch(
        permit: InputPermit,
        gadget: GadgetTap?,
        nowMs: () -> Long,
        precondition: () -> Boolean,
        budgetLift: Boolean = false,
        action: () -> Boolean,
    ): DispatchAttempt {
        if (gadget == null) return dispatch(permit, precondition, action)
        var at = 0L
        return dispatch(permit, precondition = {
            if (!precondition() || permit.task != InputTask.PATHING) return@dispatch false
            at = nowMs()
            at <= gadget.validThroughMs
        }) {
            action().also { accepted ->
                if (accepted && !budgetLift) gadget.dispatchedAtMs = at
            }
        }
    }

    @Synchronized
    fun dispatch(
        permit: InputPermit,
        precondition: () -> Boolean = { true },
        action: () -> Boolean,
    ): DispatchAttempt {
        if (!validate(permit) || !precondition()) {
            return DispatchAttempt(DispatchReceipt.NOT_ACCEPTED, reachedSystem = false)
        }
        return try {
            DispatchAttempt(
                receipt = if (action()) DispatchReceipt.ACCEPTED else DispatchReceipt.NOT_ACCEPTED,
                reachedSystem = true,
            )
        } catch (_: RuntimeException) {
            active?.let { revokedBatches += it.batchId }
            active = null
            onUnknown("派发结果未知")
            DispatchAttempt(DispatchReceipt.UNKNOWN, reachedSystem = true)
        }
    }

    @Synchronized
    fun reportUnknown(permit: InputPermit?, reason: String) {
        active?.let {
            revokedBatches += it.batchId
            active = null
        }
        onUnknown(reason)
    }
}
