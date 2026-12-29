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

    private data class Mutation(
        val record: Record,
        val applied: Boolean,
        val changed: Boolean,
    )

    private interface Store {
        fun load(): Record
        fun update(transform: (Record) -> Mutation): Mutation
    }

    private var store: Store? = null
    private var localRecord = DEFAULT_RECORD

    @Volatile
    var onChange: (() -> Unit)? = null

    @Synchronized
    fun attachStorage(preferences: SharedPreferences) {
        if (store != null) return
        store = SharedPreferencesStore(preferences)
        localRecord = store!!.load()
    }

    @Synchronized
    fun attachFile(file: File) {
        if (store != null) return
        store = FileSafetyStore(file)
        localRecord = store!!.load()
    }

    @Synchronized
    fun snapshot(): Snapshot {
        val record = store?.load() ?: localRecord
        localRecord = record
        return Snapshot(record.manualRecoveryRequired, record.reason, record.releaseConfirmed, record.epoch)
    }

    @Synchronized
    fun currentEpoch(): Long {
        val record = store?.load() ?: localRecord
        localRecord = record
        return record.epoch
    }

    fun requireRecovery(epoch: Long, reason: String): Boolean {
        val result = updateRecord { current ->
            if (epoch != current.epoch) {
                Mutation(current, applied = false, changed = false)
            } else {
                val nextReason = if (current.manualRecoveryRequired) current.reason else reason
                val next = current.copy(
                    manualRecoveryRequired = true,
                    reason = nextReason,
                    releaseConfirmed = false,
                )
                Mutation(next, applied = true, changed = next != current)
            }
        }
        if (result.changed) onChange?.invoke()
        return result.applied
    }

    fun forceRecovery(reason: String): Boolean {
        val result = updateRecord { current ->
            val nextReason = if (current.manualRecoveryRequired) current.reason else reason
            val next = current.copy(
                manualRecoveryRequired = true,
                reason = nextReason,
                releaseConfirmed = false,
            )
            Mutation(next, applied = true, changed = next != current)
        }
        if (result.changed) onChange?.invoke()
        return true
    }

    fun recordRelease(epoch: Long, confirmed: Boolean) {
        updateRecord { current ->
            if (epoch != current.epoch) {
                Mutation(current, applied = false, changed = false)
            } else {
                val next = current.copy(releaseConfirmed = confirmed)
                Mutation(next, applied = true, changed = next != current)
            }
        }
    }

    fun recover(epoch: Long): Long? {
        val result = updateRecord { current ->
            if (epoch != current.epoch) {
                Mutation(current, applied = false, changed = false)
            } else {
                val next = current.copy(
                    manualRecoveryRequired = false,
                    reason = null,
                    releaseConfirmed = true,
                    epoch = current.epoch + 1L,
                )
                Mutation(next, applied = true, changed = true)
            }
        }
        if (!result.applied) return null
        onChange?.invoke()
        return result.record.epoch
    }

    private fun updateRecord(transform: (Record) -> Mutation): Mutation = synchronized(this) {
        val activeStore = store
        val result = if (activeStore == null) {
            transform(localRecord).also { mutation ->
                if (mutation.changed) localRecord = mutation.record
            }
        } else {
            activeStore.update(transform)
        }
        localRecord = result.record
        result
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

        override fun update(transform: (Record) -> Mutation): Mutation = synchronized(PROCESS_LOCK) {
            val result = transform(load())
            if (result.changed) save(result.record)
            result
        }

        private fun save(record: Record) {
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

        override fun load(): Record = withFileLock { readUnlocked() }

        override fun update(transform: (Record) -> Mutation): Mutation = withFileLock {
            val result = transform(readUnlocked())
            if (result.changed) writeUnlocked(result.record)
            result
        }

        private fun readUnlocked(): Record {
            if (!stateFile.isFile) return DEFAULT_RECORD
            return try {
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

        private fun writeUnlocked(record: Record) {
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
