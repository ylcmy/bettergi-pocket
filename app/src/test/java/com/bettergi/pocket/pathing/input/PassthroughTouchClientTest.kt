package com.bettergi.pocket.pathing.input

import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.InputBatch
import com.bettergi.pocket.input.InputBridge
import com.bettergi.pocket.input.InputGesture
import com.bettergi.pocket.input.InputPermit
import com.bettergi.pocket.input.InputTask
import com.bettergi.pocket.input.MainInputChannel
import com.bettergi.pocket.input.PermitGrant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PassthroughTouchClientTest {
    private class RecordingBridge : InputBridge {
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

    private class FakeOverlay : PassthroughOverlay {
        val events = CopyOnWriteArrayList<String>()
        override fun prepareArea(x1: Int, y1: Int, x2: Int, y2: Int): Boolean {
            events += "prepare"
            return true
        }
        override fun restore() {
            events += "restore"
        }
    }

    private class QueuedMain : MainThreadExecutor {
        val tasks = LinkedBlockingQueue<Pair<Long, () -> Unit>>()
        override fun isMain(): Boolean = false
        override fun postDelayed(delayMs: Long, task: () -> Unit): Boolean {
            tasks += delayMs to task
            return true
        }
        fun next(): Pair<Long, () -> Unit> = tasks.poll(2, TimeUnit.SECONDS)
            ?: error("no main task")
    }

    private fun <T> async(name: String, block: () -> T): FutureTask<T> {
        val task = FutureTask(block)
        Thread(task, name).start()
        return task
    }

    @Test
    fun `review cannot wait a second timeout for queued overlay cleanup`() {
        val channel = MainInputChannel(RecordingBridge())
        val main = QueuedMain()
        try {
            val session = channel.open(InputTask.PATHING)!!
            val client = PassthroughTouchClient(FakeOverlay(), AccessibilityTouchClient(session), main) { true }
            val result = async("Review") { client.revokePermitAndRelease(40) }
            val restore = main.next()
            assertFalse(result.get(500, TimeUnit.MILLISECONDS))
            restore.second()
            assertTrue(session.cancelAndWait())
        } finally {
            channel.close()
        }
    }

    @Test
    fun `stop while waiting for passthrough update prevents tap and restores once`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 20L })
        val overlay = FakeOverlay()
        val main = QueuedMain()
        val waiting = CountDownLatch(1)
        val releaseWait = CountDownLatch(1)
        try {
            val session = channel.open(InputTask.PATHING)!!
            val client = PassthroughTouchClient(
                overlay = overlay,
                delegate = AccessibilityTouchClient(session),
                main = main,
                awaitWindowUpdate = {
                    waiting.countDown()
                    releaseWait.await(2, TimeUnit.SECONDS)
                },
            )
            val result = async("PassthroughTap") { client.tap(300, 400, 50L) }
            main.next().second.invoke()
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            session.cancel()
            releaseWait.countDown()
            main.next().second.invoke()
            assertFalse(result.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("prepare", "restore"), overlay.events.toList())
            assertTrue(bridge.events.none { it.startsWith("dispatch:") })
            waitUntil { bridge.events.contains("cleanup:20") }
        } finally {
            releaseWait.countDown()
            channel.close()
        }
    }

    @Test
    fun `held passthrough is restored only after original batch cleanup confirms`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 21L })
        val overlay = FakeOverlay()
        val main = QueuedMain()
        try {
            val session = channel.open(InputTask.PATHING)!!
            val client = PassthroughTouchClient(
                overlay = overlay,
                delegate = AccessibilityTouchClient(session),
                main = main,
                awaitWindowUpdate = { true },
            )
            val hold = async("PassthroughHold") { client.padHold(100, 200) }
            main.next().second.invoke()
            main.next().second.invoke()
            assertTrue(hold.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("prepare"), overlay.events.toList())

            session.cancel()
            val release = async("PassthroughRelease") { client.releaseAllAndWait(2000L) }
            main.next().second.invoke()
            assertTrue(release.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("prepare", "restore"), overlay.events.toList())
            assertEquals(
                listOf("open:21", "dispatch:pad_hold", "revoke:21", "cleanup:21"),
                bridge.events.toList(),
            )
        } finally {
            channel.close()
        }
    }

    @Test
    fun `pathing touch client requires active permit for gestures but not cleanup`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 22L })
        try {
            val session = channel.open(InputTask.PATHING)!!
            val client = AccessibilityTouchClient(session)
            assertTrue(client.padHold(100, 200))
            assertTrue(client.releaseAllAndWait(2000L))
            assertTrue(client.tap(300, 400, 50L))
            session.cancel()
            waitUntil { bridge.events.contains("revoke:22") }
            assertFalse("revoked session cannot dispatch", client.tap(10, 10, 20L))
            assertTrue("cleanup remains available after revoke", client.releaseAllAndWait(2000L))
            assertEquals(
                listOf(
                    "open:22",
                    "dispatch:pad_hold",
                    "cleanup:22",
                    "dispatch:tap",
                    "revoke:22",
                    "cleanup:22",
                ),
                bridge.events.toList(),
            )
        } finally {
            channel.close()
        }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not met in time" }
            Thread.sleep(5)
        }
    }
}
