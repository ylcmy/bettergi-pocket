package com.bettergi.pocket.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 仅 Debug 包使用：在独立进程中持有共享状态文件锁，供跨进程并发测试同步。 */
class InputLockTestProvider : ContentProvider() {
    private var lockAccess: RandomAccessFile? = null
    private var heldLock: FileLock? = null

    override fun onCreate(): Boolean = true

    @Synchronized
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        awaitMainLooperIdle()
        when (method) {
            "ping" -> Unit
            "lock" -> {
                releaseLocked()
                val path = requireNotNull(arg) { "缺少锁文件路径" }
                val access = RandomAccessFile(path, "rw")
                val lock = try {
                    access.channel.lock()
                } catch (error: Throwable) {
                    access.close()
                    throw error
                }
                lockAccess = access
                heldLock = lock
            }
            "unlock" -> releaseLocked()
            else -> throw IllegalArgumentException("未知测试方法: $method")
        }
        return Bundle().apply { putBoolean("ok", true) }
    }

    private fun awaitMainLooperIdle() {
        val ready = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { ready.countDown() }
        check(ready.await(3, TimeUnit.SECONDS)) { "应用初始化未完成" }
    }

    private fun releaseLocked() {
        try {
            heldLock?.release()
        } finally {
            heldLock = null
            lockAccess?.close()
            lockAccess = null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
