package com.bettergi.pocket.input

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainInputChannelTest {
    @Test
    fun `timed out route open cannot reach the bridge when its queued rpc runs late`() {
        val bridge = RecordingBridge()
        val queued = ArrayDeque<Runnable>()
        val channel = MainInputChannel(bridge, controlExecutor = { it.run() }, rpcExecutor = { queued.add(it) })
        assertNull(channel.open(InputTask.PATHING, "com.miHoYo.Yuanshen", 10))
        queued.removeFirst().run()
        assertTrue(bridge.events.isEmpty())
    }

    @Test
    fun `review expiry during rpc scheduling prevents any bridge application`() {
        val bridge = RecordingBridge()
        var now = 1990L
        val channel = MainInputChannel(
            bridge, controlExecutor = { it.run() }, rpcExecutor = { now = 2000L; it.run() },
            nowElapsedMs = { now },
        )
        val previous = InputPermit("conn-1", 1, InputTask.PATHING, "com.miHoYo.Yuanshen")
        assertNull(channel.reopen(PermitReview(previous, 2000)))
        assertTrue(bridge.events.isEmpty())
    }

    @Test
    fun `caller cannot receive a session when delivery crosses the review deadline`() {
        val bridge = RecordingBridge()
        var now = 1990L
        val channel = MainInputChannel(
            bridge, batchIds = { 2L }, controlExecutor = { it.run(); now = 2000L },
            rpcExecutor = { it.run() }, nowElapsedMs = { now },
        )
        val previous = InputPermit("conn-1", 1, InputTask.PATHING, "com.miHoYo.Yuanshen")
        assertNull(channel.reopen(PermitReview(previous, 2000)))
        assertEquals(listOf("review:2000", "revoke:PATHING:2", "cleanup:2"), bridge.events)
    }

    private class RecordingBridge : InputBridge {
        val events = CopyOnWriteArrayList<String>()
        var dispatchGate: CountDownLatch? = null
        var dispatchEntered = CountDownLatch(0)
        var nextDispatchReceipt = DispatchReceipt.ACCEPTED
        var throwOnDispatch = false
        var openGate: CountDownLatch? = null
        var openEntered = CountDownLatch(0)
        var locked = false
        var serviceConnection = "conn-1"
        var activePermit: InputPermit? = null
        var enforceActivePermit = false
        val envelopes = CopyOnWriteArrayList<RealtimeActionEnvelope?>()
        private var connectionGeneration = 1

        fun reconnectService() {
            connectionGeneration += 1
            serviceConnection = "conn-$connectionGeneration"
            activePermit = null
        }

        override fun openPermit(task: InputTask, batchId: Long): PermitGrant {
            events += "open:$task:$batchId"
            openEntered.countDown()
            openGate?.await(5, TimeUnit.SECONDS)
            if (locked) return PermitGrant(reason = "输入尚未恢复")
            return PermitGrant(InputPermit(serviceConnection, batchId, task).also { activePermit = it })
        }

        override fun reopenPermit(review: PermitReview, batchId: Long): PermitGrant {
            events += "review:${review.deadlineElapsedMs}"
            return PermitGrant(review.previous.copy(batchId = batchId))
        }

        override fun revokePermit(permit: InputPermit): Boolean {
            events += "revoke:${permit.task}:${permit.batchId}"
            if (activePermit == permit) activePermit = null
            return true
        }

        override fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean {
            events += "cleanup:${scope.batchId}"
            return scope.connectionId == serviceConnection
        }

        override fun reportUnknown(permit: InputPermit, reason: String): Boolean {
            events += "unknown:${permit.batchId}"
            if (activePermit == permit) activePermit = null
            locked = true
            return true
        }

        override fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt {
            events += "dispatch:${permit.batchId}:${gesture.kind}"
            dispatchEntered.countDown()
            dispatchGate?.await(5, TimeUnit.SECONDS)
            if (throwOnDispatch) error("bridge timeout")
            if (enforceActivePermit && activePermit != permit) return DispatchReceipt.NOT_ACCEPTED
            return nextDispatchReceipt
        }

        override fun dispatch(
            permit: InputPermit,
            gesture: InputGesture,
            envelope: RealtimeActionEnvelope?,
        ): DispatchReceipt {
            envelopes += envelope
            return dispatch(permit, gesture)
        }
    }

    @Test
    fun `stop revokes first discards queued actions then cleans original batch`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 41L })
        try {
            val session = channel.open(InputTask.REALTIME)
            assertNotNull(session)
            assertTrue(session!!.isActive())

            val gate = CountDownLatch(1)
            bridge.dispatchGate = gate
            bridge.dispatchEntered = CountDownLatch(1)
            val first = session.dispatch(InputGesture.Tap(10, 20))
            assertTrue(bridge.dispatchEntered.await(2, TimeUnit.SECONDS))
            val queued = session.dispatch(InputGesture.Tap(30, 40))

            val closing = session.cancel()
            waitUntil { "revoke:REALTIME:41" in bridge.events }
            assertFalse("queued action is discarded immediately", queued.get(1, TimeUnit.SECONDS) == DispatchReceipt.ACCEPTED)
            assertEquals(DispatchReceipt.NOT_ACCEPTED, queued.get(1, TimeUnit.SECONDS))

            gate.countDown()
            assertEquals(DispatchReceipt.ACCEPTED, first.get(2, TimeUnit.SECONDS))
            assertTrue(closing.get(2, TimeUnit.SECONDS))

            assertEquals(
                listOf("open:REALTIME:41", "dispatch:41:tap", "revoke:REALTIME:41", "cleanup:41"),
                bridge.events.toList(),
            )
            assertFalse(session.isActive())
            assertEquals(DispatchReceipt.NOT_ACCEPTED, session.dispatch(InputGesture.Tap(50, 60)).get(1, TimeUnit.SECONDS))
            assertEquals("late action never reaches bridge", 4, bridge.events.size)
        } finally {
            channel.close()
        }
    }

    @Test
    fun `pathing caller timeout locks before a late accepted reply`() {
        val gate = CountDownLatch(1)
        val bridge = RecordingBridge().apply { dispatchGate = gate }
        val channel = MainInputChannel(bridge, batchIds = { 27L })
        try {
            val session = channel.open(InputTask.PATHING)!!
            val client = com.bettergi.pocket.pathing.input.AccessibilityTouchClient(session)
            assertFalse(client.padHold(1, 2))
            assertFalse(session.isActive())
            waitUntil { "cleanup:27" in bridge.events }
            assertTrue(bridge.locked)
            gate.countDown()
            assertNull(channel.open(InputTask.PATHING))
            assertEquals(1, bridge.events.count { it == "unknown:27" })
            assertEquals(1, bridge.events.count { it.startsWith("dispatch:") })
        } finally {
            gate.countDown()
            channel.close()
        }
    }

    @Test
    fun `unknown dispatch revokes and locks without retrying`() {
        val bridge = RecordingBridge().apply { nextDispatchReceipt = DispatchReceipt.UNKNOWN }
        val channel = MainInputChannel(bridge = bridge, batchIds = { 7L })
        try {
            val session = channel.open(InputTask.PATHING)!!
            val first = session.dispatch(InputGesture.Tap(1, 2)).get(2, TimeUnit.SECONDS)
            assertEquals(DispatchReceipt.UNKNOWN, first)
            waitUntil { "cleanup:7" in bridge.events }
            assertEquals(
                listOf("open:PATHING:7", "dispatch:7:tap", "unknown:7", "cleanup:7"),
                bridge.events.toList(),
            )
            assertEquals("unknown outcome is never replayed", 1, bridge.events.count { it.startsWith("dispatch:") })
            assertNull("locked authority rejects a fresh batch", channel.open(InputTask.PATHING))
        } finally {
            channel.close()
        }
    }

    @Test
    fun `task switch revokes cleans old batch before opening replacement`() {
        val bridge = RecordingBridge()
        var nextBatch = 50L
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        try {
            val realtime = channel.open(InputTask.REALTIME)!!
            val pathing = channel.open(InputTask.PATHING)!!
            assertFalse(realtime.isActive())
            assertTrue(pathing.isActive())
            assertEquals(
                listOf("open:REALTIME:50", "revoke:REALTIME:50", "cleanup:50", "open:PATHING:51"),
                bridge.events.toList(),
            )
            assertEquals(DispatchReceipt.NOT_ACCEPTED, realtime.dispatch(InputGesture.Tap(1, 1)).get(1, TimeUnit.SECONDS))
            assertEquals(DispatchReceipt.ACCEPTED, pathing.dispatch(InputGesture.Tap(2, 2)).get(2, TimeUnit.SECONDS))
        } finally {
            channel.close()
        }
    }

    @Test
    fun `bridge exception during dispatch becomes unknown without retry`() {
        val bridge = RecordingBridge().apply { throwOnDispatch = true }
        val channel = MainInputChannel(bridge = bridge, batchIds = { 8L })
        try {
            val session = channel.open(InputTask.REALTIME)!!
            assertEquals(
                DispatchReceipt.UNKNOWN,
                session.dispatch(InputGesture.Tap(1, 2)).get(2, TimeUnit.SECONDS),
            )
            waitUntil { bridge.events.contains("cleanup:8") }
            assertEquals(
                listOf("open:REALTIME:8", "dispatch:8:tap", "unknown:8", "cleanup:8"),
                bridge.events.toList(),
            )
            assertEquals(1, bridge.events.count { it.startsWith("dispatch:") })
        } finally {
            channel.close()
        }
    }

    @Test
    fun `timed out permit grant is revoked and cannot become active later`() {
        val bridge = RecordingBridge()
        val gate = CountDownLatch(1)
        bridge.openGate = gate
        bridge.openEntered = CountDownLatch(1)
        var nextBatch = 99L
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        try {
            assertNull(channel.open(InputTask.REALTIME, timeoutMs = 50L))
            assertTrue(bridge.openEntered.await(1, TimeUnit.SECONDS))
            bridge.openGate = null
            gate.countDown()
            waitUntil { bridge.events.contains("revoke:REALTIME:99") }
            val fresh = channel.open(InputTask.REALTIME)
            assertNotNull(fresh)
            assertEquals(100L, fresh!!.permit.batchId)
        } finally {
            gate.countDown()
            channel.close()
        }
    }

    @Test
    fun `cleanup stays idempotent after revoke and never revives the batch`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 61L })
        try {
            val session = channel.open(InputTask.PATHING)!!
            assertTrue(session.cancelAndWait())
            val afterClose = bridge.events.toList()
            assertTrue(session.cleanupAndWait())
            assertEquals(afterClose, bridge.events.toList())
            assertEquals(DispatchReceipt.NOT_ACCEPTED, session.dispatch(InputGesture.Tap(1, 1)).get())
        } finally {
            channel.close()
        }
    }

    @Test
    fun `task switch waits for old unknown dispatch and does not open replacement`() {
        val bridge = RecordingBridge()
        val gate = CountDownLatch(1)
        bridge.dispatchGate = gate
        bridge.dispatchEntered = CountDownLatch(1)
        bridge.nextDispatchReceipt = DispatchReceipt.UNKNOWN
        var nextBatch = 70L
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        try {
            val old = channel.open(InputTask.REALTIME)!!
            val first = old.dispatch(InputGesture.Tap(1, 1))
            assertTrue(bridge.dispatchEntered.await(1, TimeUnit.SECONDS))
            val replacement = CompletableFuture<InputSession?>()
            Thread({ replacement.complete(channel.open(InputTask.PATHING)) }, "TaskSwitchTest").start()
            waitUntil { bridge.events.contains("revoke:REALTIME:70") }
            gate.countDown()
            assertEquals(DispatchReceipt.UNKNOWN, first.get(2, TimeUnit.SECONDS))
            assertNull(replacement.get(2, TimeUnit.SECONDS))
            assertTrue(bridge.events.contains("unknown:70"))
            assertEquals("replacement never receives a dispatch", 1, bridge.events.count { it.startsWith("dispatch:") })
        } finally {
            gate.countDown()
            channel.close()
        }
    }

    @Test
    fun `service reconnect invalidates stale session and fresh permit recovers`() {
        val bridge = RecordingBridge().apply { enforceActivePermit = true }
        var nextBatch = 80L
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        try {
            val stale = channel.open(InputTask.REALTIME)!!
            assertEquals(
                DispatchReceipt.ACCEPTED,
                stale.dispatch(InputGesture.Tap(1, 1)).get(2, TimeUnit.SECONDS),
            )
            bridge.reconnectService()

            assertEquals(
                DispatchReceipt.NOT_ACCEPTED,
                stale.dispatch(InputGesture.Tap(2, 2)).get(2, TimeUnit.SECONDS),
            )
            assertFalse("rejection must deactivate the stale session before completion", stale.isActive())

            val fresh = channel.open(InputTask.REALTIME)
            assertNotNull("realtime must recover after the accessibility service restarts", fresh)
            assertEquals("conn-2", fresh!!.permit.connectionId)
            assertEquals(81L, fresh.permit.batchId)
            assertEquals(
                DispatchReceipt.ACCEPTED,
                fresh.dispatch(InputGesture.Tap(3, 3)).get(2, TimeUnit.SECONDS),
            )
        } finally {
            channel.close()
        }
    }

    @Test
    fun `reconnect rejection discards queued actions from stale batch`() {
        val bridge = RecordingBridge().apply { enforceActivePermit = true }
        val channel = MainInputChannel(bridge = bridge, batchIds = { 90L })
        try {
            val stale = channel.open(InputTask.REALTIME)!!
            val gate = CountDownLatch(1)
            bridge.dispatchGate = gate
            bridge.dispatchEntered = CountDownLatch(1)
            val first = stale.dispatch(InputGesture.Tap(1, 1))
            assertTrue(bridge.dispatchEntered.await(1, TimeUnit.SECONDS))
            val queued = stale.dispatch(InputGesture.Tap(2, 2))
            bridge.reconnectService()
            gate.countDown()

            assertEquals(DispatchReceipt.NOT_ACCEPTED, first.get(2, TimeUnit.SECONDS))
            assertEquals(DispatchReceipt.NOT_ACCEPTED, queued.get(2, TimeUnit.SECONDS))
            assertFalse(stale.isActive())
            assertEquals("queued action must not be sent after rejection", 1, bridge.events.count { it.startsWith("dispatch:") })
        } finally {
            channel.close()
        }
    }

    @Test
    fun `route batch package is sent to bridge preserved and mismatch rejected`() {
        val bridge = object : InputBridge {
            val opens = ArrayList<String?>()
            var returnedPackage = "com.miHoYo.Yuanshen"
            var revokes = 0

            override fun openPermit(task: InputTask, batchId: Long): PermitGrant =
                error("bound open must use package-aware bridge method")

            override fun openPermit(task: InputTask, batchId: Long, boundPackage: String?): PermitGrant {
                opens += boundPackage
                return PermitGrant(
                    InputPermit("conn", batchId, task, returnedPackage),
                )
            }

            override fun revokePermit(permit: InputPermit): Boolean {
                revokes += 1
                return true
            }

            override fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean = true

            override fun reportUnknown(permit: InputPermit, reason: String): Boolean = true

            override fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt =
                DispatchReceipt.ACCEPTED
        }
        val channel = MainInputChannel(bridge = bridge, batchIds = { 301L })
        try {
            val session = channel.open(InputTask.PATHING, "com.miHoYo.Yuanshen")
            assertNotNull(session)
            assertEquals("com.miHoYo.Yuanshen", session!!.permit.packageName)
            assertEquals(listOf("com.miHoYo.Yuanshen"), bridge.opens)
        } finally {
            channel.close()
        }

        val mismatchBridge = object : InputBridge {
            var revokes = 0
            override fun openPermit(task: InputTask, batchId: Long): PermitGrant =
                error("package-aware open expected")
            override fun openPermit(task: InputTask, batchId: Long, boundPackage: String?): PermitGrant =
                PermitGrant(InputPermit("conn", batchId, task, "com.miHoYo.GenshinImpact"))
            override fun revokePermit(permit: InputPermit): Boolean {
                revokes += 1
                return true
            }
            override fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean = true
            override fun reportUnknown(permit: InputPermit, reason: String): Boolean = true
            override fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt =
                DispatchReceipt.ACCEPTED
        }
        val rejectedChannel = MainInputChannel(bridge = mismatchBridge, batchIds = { 302L })
        try {
            assertNull(
                "server grant for a different client must be rejected",
                rejectedChannel.open(InputTask.PATHING, "com.miHoYo.Yuanshen"),
            )
            waitUntil { mismatchBridge.revokes == 1 }
        } finally {
            rejectedChannel.close()
        }
    }

    @Test
    fun `realtime action envelope stays attached to its dispatch request`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 95L })
        try {
            val session = channel.open(InputTask.REALTIME)!!
            val envelope = RealtimeActionEnvelope(
                captureSessionId = 7L,
                captureSequence = 3L,
                taskGateEpoch = 11L,
                featureKey = "AutoSkip",
                capturedAtElapsedMs = 1_234L,
                batch = session.permit.batch,
            )
            assertEquals(
                DispatchReceipt.ACCEPTED,
                session.dispatch(InputGesture.Tap(10, 20), envelope).get(2, TimeUnit.SECONDS),
            )
            assertEquals(envelope, bridge.envelopes.single())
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
