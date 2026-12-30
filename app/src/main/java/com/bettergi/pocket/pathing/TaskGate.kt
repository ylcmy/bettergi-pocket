package com.bettergi.pocket.pathing

import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList

data class TaskGateSnapshot(
    val exclusiveRunning: Boolean,
    val epoch: Long,
    val exclusiveExitedAtElapsedMs: Long? = null,
)

/**
 * 地图追踪独占取帧时置位。实时任务的 tick 看到置位就跳过，不取图也不丢帧。
 *
 * 不改用户的实时任务开关。进入与退出独占都会递增代次，实时任务据此重建帧基线。
 */
object TaskGate {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(TaskGateSnapshot) -> Unit>()
    private var exclusive = false
    private var currentEpoch = 0L
    private var lastExitElapsedMs: Long? = null

    fun enterExclusive(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        val snapshot: TaskGateSnapshot
        val changed: Boolean
        synchronized(lock) {
            changed = !exclusive
            if (changed) {
                exclusive = true
                currentEpoch += 1L
                lastExitElapsedMs = null
            }
            snapshot = snapshotLocked()
        }
        if (changed) listeners.forEach { it(snapshot) }
        return snapshot.epoch
    }

    fun exitExclusive(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        val snapshot: TaskGateSnapshot
        val changed: Boolean
        synchronized(lock) {
            changed = exclusive
            if (changed) {
                exclusive = false
                currentEpoch += 1L
                lastExitElapsedMs = nowElapsedMs
            }
            snapshot = snapshotLocked()
        }
        if (changed) listeners.forEach { it(snapshot) }
        return snapshot.epoch
    }

    fun snapshot(): TaskGateSnapshot = synchronized(lock) { snapshotLocked() }

    fun addListener(listener: (TaskGateSnapshot) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (TaskGateSnapshot) -> Unit) {
        listeners -= listener
    }

    var exclusiveRunning: Boolean
        get() = snapshot().exclusiveRunning
        set(value) {
            if (value) enterExclusive() else exitExclusive()
        }

    private fun snapshotLocked(): TaskGateSnapshot = TaskGateSnapshot(
        exclusiveRunning = exclusive,
        epoch = currentEpoch,
        exclusiveExitedAtElapsedMs = lastExitElapsedMs,
    )
}
