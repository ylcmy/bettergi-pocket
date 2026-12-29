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

data class DispatchAttempt(
    val receipt: DispatchReceipt,
    val reachedSystem: Boolean,
)

internal class InputPermitAuthority(
    private val newConnectionId: () -> String = { UUID.randomUUID().toString() },
    private val inputAllowed: () -> Boolean = { true },
    private val onUnknown: (String) -> Unit = {},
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
    fun open(task: InputTask, batchId: Long): PermitGrant {
        val connection = connectionId ?: return PermitGrant(reason = "无障碍未连接")
        active?.let { current ->
            if (current.task == task && current.batchId == batchId) {
                return if (inputAllowed()) PermitGrant(current) else PermitGrant(reason = "输入尚未恢复")
            }
        }
        if (batchId in revokedBatches) return PermitGrant(reason = "操作批次已撤销")
        if (!inputAllowed()) return PermitGrant(reason = "输入尚未恢复")
        active?.let { revokedBatches += it.batchId }
        val permit = InputPermit(connection, batchId, task)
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
            permit.batchId !in revokedBatches
    }

    @Synchronized
    fun allowsCleanup(connection: String): Boolean = connectionId == connection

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
