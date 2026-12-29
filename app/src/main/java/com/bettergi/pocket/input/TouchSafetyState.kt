package com.bettergi.pocket.input

import android.content.SharedPreferences
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile

internal class TouchSafetyState {
    data class Snapshot(
        val manualRecoveryRequired: Boolean,
        val reason: String?,
        val releaseConfirmed: Boolean,
        val epoch: Long,
    )

    private data class Record(
        val manualRecoveryRequired: Boolean,
        val reason: String?,
        val releaseConfirmed: Boolean,
        val epoch: Long,
    )

    private interface Store {
        fun load(): Record
        fun save(record: Record)
    }

    private var store: Store? = null
    private var manualRecoveryRequired = false
    private var reason: String? = null
    private var releaseConfirmed = true
    private var epoch = 0L

    @Volatile
    var onChange: (() -> Unit)? = null

    @Synchronized
    fun attachStorage(preferences: SharedPreferences) {
        if (store != null) return
        store = SharedPreferencesStore(preferences)
        refreshLocked()
    }

    @Synchronized
    fun attachFile(file: File) {
        if (store != null) return
        store = FileSafetyStore(file)
        refreshLocked()
    }

    @Synchronized
    fun snapshot(): Snapshot {
        refreshLocked()
        return Snapshot(manualRecoveryRequired, reason, releaseConfirmed, epoch)
    }

    @Synchronized
    fun currentEpoch(): Long {
        refreshLocked()
        return epoch
    }

    fun requireRecovery(epoch: Long, reason: String): Boolean {
        var changed = false
        synchronized(this) {
            refreshLocked()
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

    fun forceRecovery(reason: String): Boolean {
        var changed = false
        synchronized(this) {
            refreshLocked()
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
        refreshLocked()
        if (epoch != this.epoch) return
        if (releaseConfirmed != confirmed) {
            releaseConfirmed = confirmed
            persistLocked()
        }
    }

    fun recover(epoch: Long): Long? {
        val nextEpoch: Long
        synchronized(this) {
            refreshLocked()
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

    private fun refreshLocked() {
        store?.let { applyRecord(it.load()) }
    }

    private fun applyRecord(record: Record) {
        manualRecoveryRequired = record.manualRecoveryRequired
        reason = record.reason
        releaseConfirmed = record.releaseConfirmed
        epoch = record.epoch
    }

    private fun persistLocked() {
        store?.save(Record(manualRecoveryRequired, reason, releaseConfirmed, epoch))
    }

    private class SharedPreferencesStore(
        private val preferences: SharedPreferences,
    ) : Store {
        override fun load(): Record = Record(
            manualRecoveryRequired = preferences.getBoolean(KEY_REQUIRED, false),
            reason = preferences.getString(KEY_REASON, null),
            releaseConfirmed = preferences.getBoolean(KEY_RELEASE_CONFIRMED, true),
            epoch = preferences.getLong(KEY_EPOCH, 0L),
        )

        override fun save(record: Record) {
            preferences.edit()
                .putBoolean(KEY_REQUIRED, record.manualRecoveryRequired)
                .also { editor ->
                    if (record.reason == null) editor.remove(KEY_REASON) else editor.putString(KEY_REASON, record.reason)
                }
                .putBoolean(KEY_RELEASE_CONFIRMED, record.releaseConfirmed)
                .putLong(KEY_EPOCH, record.epoch)
                .commit()
        }
    }

    private class FileSafetyStore(file: File) : Store {
        private val stateFile = file.absoluteFile
        private val lockFile = File(stateFile.parentFile, "${stateFile.name}.lock")

        override fun load(): Record = withFileLock {
            if (!stateFile.isFile) return@withFileLock DEFAULT_RECORD
            try {
                DataInputStream(FileInputStream(stateFile).buffered()).use { input ->
                    if (input.readInt() != FORMAT_VERSION) return@use corruptRecord()
                    val required = input.readBoolean()
                    val releaseConfirmed = input.readBoolean()
                    val epoch = input.readLong()
                    val hasReason = input.readBoolean()
                    val reason = if (hasReason) input.readUTF() else null
                    Record(required, reason, releaseConfirmed, epoch)
                }
            } catch (_: Exception) {
                corruptRecord()
            }
        }

        override fun save(record: Record) {
            withFileLock {
                stateFile.parentFile?.mkdirs()
                val temp = File(stateFile.parentFile, "${stateFile.name}.${System.nanoTime()}.tmp")
                try {
                    FileOutputStream(temp).use { output ->
                        DataOutputStream(output).use { data ->
                            writeRecord(data, record)
                            data.flush()
                            output.fd.sync()
                        }
                    }
                    if (!temp.renameTo(stateFile)) {
                        FileOutputStream(stateFile).use { output ->
                            DataOutputStream(output).use { data ->
                                writeRecord(data, record)
                                data.flush()
                                output.fd.sync()
                            }
                        }
                    }
                } finally {
                    if (temp.exists()) temp.delete()
                }
            }
        }

        private fun <T> withFileLock(block: () -> T): T {
            synchronized(PROCESS_LOCK) {
                stateFile.parentFile?.mkdirs()
                RandomAccessFile(lockFile, "rw").use { lockAccess ->
                    val lock = lockAccess.channel.lock()
                    try {
                        return block()
                    } finally {
                        lock.release()
                    }
                }
            }
        }

        private fun writeRecord(output: DataOutputStream, record: Record) {
            output.writeInt(FORMAT_VERSION)
            output.writeBoolean(record.manualRecoveryRequired)
            output.writeBoolean(record.releaseConfirmed)
            output.writeLong(record.epoch)
            output.writeBoolean(record.reason != null)
            record.reason?.let(output::writeUTF)
        }

        private fun corruptRecord(): Record = Record(
            manualRecoveryRequired = true,
            reason = "输入安全状态损坏，请确认触控正常后恢复",
            releaseConfirmed = false,
            epoch = 0L,
        )

        private companion object {
            const val FORMAT_VERSION = 0x54475331
        }
    }

    private companion object {
        const val KEY_REQUIRED = "manual_recovery_required"
        const val KEY_REASON = "manual_recovery_reason"
        const val KEY_RELEASE_CONFIRMED = "release_confirmed"
        const val KEY_EPOCH = "recovery_epoch"
        val PROCESS_LOCK = Any()
        val DEFAULT_RECORD = Record(
            manualRecoveryRequired = false,
            reason = null,
            releaseConfirmed = true,
            epoch = 0L,
        )
    }
}
