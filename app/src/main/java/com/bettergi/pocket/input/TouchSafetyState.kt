package com.bettergi.pocket.input

import android.content.SharedPreferences

internal class TouchSafetyState {
    data class Snapshot(
        val manualRecoveryRequired: Boolean,
        val reason: String?,
        val releaseConfirmed: Boolean,
        val epoch: Long,
    )

    @Volatile
    private var storage: SharedPreferences? = null

    @Volatile
    private var manualRecoveryRequired = false

    @Volatile
    private var reason: String? = null

    @Volatile
    private var releaseConfirmed = true

    @Volatile
    private var epoch = 0L

    @Volatile
    var onChange: (() -> Unit)? = null

    @Synchronized
    fun attachStorage(preferences: SharedPreferences) {
        if (storage != null) return
        storage = preferences
        manualRecoveryRequired = preferences.getBoolean(KEY_REQUIRED, false)
        reason = preferences.getString(KEY_REASON, null)
        releaseConfirmed = preferences.getBoolean(KEY_RELEASE_CONFIRMED, true)
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(manualRecoveryRequired, reason, releaseConfirmed, epoch)

    @Synchronized
    fun currentEpoch(): Long = epoch

    fun requireRecovery(epoch: Long, reason: String): Boolean {
        var changed = false
        synchronized(this) {
            if (epoch != this.epoch) return false
            val nextReason = if (manualRecoveryRequired) this.reason else reason
            changed = !manualRecoveryRequired || nextReason != this.reason
            manualRecoveryRequired = true
            this.reason = nextReason
            releaseConfirmed = false
            persistLocked()
        }
        if (changed) onChange?.invoke()
        return true
    }

    @Synchronized
    fun recordRelease(epoch: Long, confirmed: Boolean) {
        if (epoch != this.epoch) return
        if (releaseConfirmed != confirmed) {
            releaseConfirmed = confirmed
            persistLocked()
        }
    }

    fun recover(epoch: Long): Long? {
        val nextEpoch: Long
        synchronized(this) {
            if (epoch != this.epoch) return null
            manualRecoveryRequired = false
            reason = null
            releaseConfirmed = true
            this.epoch += 1L
            nextEpoch = this.epoch
            persistLocked()
        }
        onChange?.invoke()
        return nextEpoch
    }

    private fun persistLocked() {
        storage?.edit()?.apply {
            putBoolean(KEY_REQUIRED, manualRecoveryRequired)
            if (reason == null) remove(KEY_REASON) else putString(KEY_REASON, reason)
            putBoolean(KEY_RELEASE_CONFIRMED, releaseConfirmed)
        }?.apply()
    }

    private companion object {
        const val KEY_REQUIRED = "manual_recovery_required"
        const val KEY_REASON = "manual_recovery_reason"
        const val KEY_RELEASE_CONFIRMED = "release_confirmed"
    }
}
