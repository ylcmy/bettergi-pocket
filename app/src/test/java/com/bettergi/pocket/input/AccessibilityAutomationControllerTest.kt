package com.bettergi.pocket.input

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityAutomationControllerTest {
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
            events += "dispatch:${permit.batchId}:${gesture.kind}"
            return DispatchReceipt.ACCEPTED
        }
    }

    private class QueuedMain {
        val tasks = LinkedBlockingQueue<Pair<Long, () -> Unit>>()
        fun schedule(delayMs: Long, task: () -> Unit): Boolean {
            tasks += delayMs to task
            return true
        }
        fun next(): Pair<Long, () -> Unit> = tasks.poll(2, TimeUnit.SECONDS)
            ?: error("no scheduled main task")
    }

    @Test
    fun `stop while main thread task is backlogged prevents late click`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 10L })
        val main = QueuedMain()
        var prepared = 0
        var restored = 0
        val controller = AccessibilityAutomationController(
            schedule = main::schedule,
            preparePassthrough = { _, _ -> prepared++; true },
            restorePassthrough = { restored++ },
        )
        try {
            val session = channel.open(InputTask.REALTIME)!!
            val result = controller.execute(session, ClickAction(10, 20, 40))
            session.cancel()
            main.next().second.invoke()
            assertEquals(DispatchReceipt.NOT_ACCEPTED, result.get(1, TimeUnit.SECONDS))
            assertEquals(0, prepared)
            assertEquals(0, restored)
            waitUntil { bridge.events.contains("cleanup:10") }
            assertTrue(bridge.events.none { it.startsWith("dispatch:") })
        } finally {
            channel.close()
        }
    }

    @Test
    fun `stop during passthrough preparation restores armed window and never dispatches`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 11L })
        val main = QueuedMain()
        var restored = 0
        lateinit var session: InputSession
        val controller = AccessibilityAutomationController(
            schedule = main::schedule,
            preparePassthrough = { _, _ ->
                session.cancel()
                true
            },
            restorePassthrough = { restored++ },
        )
        try {
            session = channel.open(InputTask.REALTIME)!!
            val result = controller.execute(session, ClickAction(10, 20, 40))
            main.next().second.invoke()
            assertEquals(DispatchReceipt.NOT_ACCEPTED, result.get(1, TimeUnit.SECONDS))
            assertEquals("armed passthrough must be restored for the same request", 1, restored)
            waitUntil { bridge.events.contains("cleanup:11") }
            assertTrue(bridge.events.none { it.startsWith("dispatch:") })
        } finally {
            channel.close()
        }
    }

    @Test
    fun `accepted click keeps passthrough until duration and restores exactly once`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 12L })
        val main = QueuedMain()
        var restored = 0
        val controller = AccessibilityAutomationController(
            schedule = main::schedule,
            preparePassthrough = { _, _ -> true },
            restorePassthrough = { restored++ },
        )
        try {
            val session = channel.open(InputTask.REALTIME)!!
            val result = controller.execute(session, ClickAction(10, 20, 40))
            main.next().second.invoke()
            assertEquals(DispatchReceipt.ACCEPTED, result.get(2, TimeUnit.SECONDS))
            val delayed = main.next()
            assertEquals(80L, delayed.first)
            assertEquals(0, restored)
            delayed.second.invoke()
            assertEquals(1, restored)
            session.cancel()
            waitUntil { bridge.events.contains("cleanup:12") }
            assertEquals("stop must not duplicate paired restore", 1, restored)
        } finally {
            channel.close()
        }
    }

    @Test
    fun `guard is rechecked after passthrough preparation and rejects late scene changes`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 13L })
        val main = QueuedMain()
        var allowed = true
        var guardChecks = 0
        var restored = 0
        val controller = AccessibilityAutomationController(
            schedule = main::schedule,
            preparePassthrough = { _, _ ->
                allowed = false
                true
            },
            restorePassthrough = { restored++ },
        )
        try {
            val session = channel.open(InputTask.REALTIME)!!
            val envelope = RealtimeActionEnvelope(
                captureSessionId = 1L,
                captureSequence = 2L,
                taskGateEpoch = 3L,
                featureKey = "AutoSkip",
                capturedAtElapsedMs = 100L,
                batch = session.permit.batch,
            )
            val result = controller.execute(
                session,
                ClickAction(10, 20, 40),
                envelope,
                guard = {
                    guardChecks += 1
                    allowed
                },
            )
            main.next().second.invoke()
            assertEquals(DispatchReceipt.NOT_ACCEPTED, result.get(1, TimeUnit.SECONDS))
            assertEquals("guard must run before and after passthrough preparation", 2, guardChecks)
            assertEquals(1, restored)
            assertTrue(bridge.events.none { it.startsWith("dispatch:") })
            session.cancel()
            waitUntil { bridge.events.contains("cleanup:13") }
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
