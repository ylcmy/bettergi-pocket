package com.bettergi.pocket.pathing.input

import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.GadgetTap
import com.bettergi.pocket.input.InputBatch
import com.bettergi.pocket.input.InputBridge
import com.bettergi.pocket.input.InputGesture
import com.bettergi.pocket.input.InputPermit
import com.bettergi.pocket.input.InputPermitAuthority
import com.bettergi.pocket.input.InputTask
import com.bettergi.pocket.input.MainInputChannel
import com.bettergi.pocket.input.PermitGrant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteTouchPermitTest {
    @Test
    fun `route yield revokes old batch releases it then opens a fresh permit`() {
        val bridge = RecordingBridge()
        var nextBatch = 11L
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        try {
            val first = channel.open(InputTask.PATHING)!!
            val firstTouch = AccessibilityTouchClient(first)
            lateinit var rotating: RotatingTouchClient
            rotating = RotatingTouchClient(reopen = {
                channel.open(InputTask.PATHING)?.let(::AccessibilityTouchClient)
            })
            rotating.replace(firstTouch)

            assertTrue(rotating.tap(1, 2, 50))
            assertTrue(rotating.revokePermitAndRelease())
            assertTrue(rotating.releaseAllAndWait())
            assertFalse(first.isActive())
            assertTrue(rotating.reopenPermit())
            assertTrue(rotating.tap(3, 4, 50))

            assertEquals(
                listOf(
                    "open:11",
                    "dispatch:11:tap",
                    "revoke:11",
                    "cleanup:11",
                    "open:12",
                    "dispatch:12:tap",
                ),
                bridge.events.toList(),
            )
        } finally {
            channel.close()
        }
    }

    @Test
    fun `route yield reopen preserves the bound client package`() {
        val bridge = RecordingBridge()
        var nextBatch = 21L
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        try {
            val first = channel.open(InputTask.PATHING, "com.miHoYo.Yuanshen")!!
            val firstTouch = AccessibilityTouchClient(first)
            lateinit var rotating: RotatingTouchClient
            rotating = RotatingTouchClient(reopen = {
                channel.open(InputTask.PATHING, "com.miHoYo.Yuanshen")
                    ?.let(::AccessibilityTouchClient)
            })
            rotating.replace(firstTouch)
            assertTrue(rotating.revokePermitAndRelease())
            assertTrue(rotating.reopenPermit())
            assertTrue(rotating.tap(3, 4, 50))

            assertEquals(
                listOf("com.miHoYo.Yuanshen", "com.miHoYo.Yuanshen"),
                bridge.openedPackages,
            )
        } finally {
            channel.close()
        }
    }

    @Test
    fun `review stops waiting while old batch still has its full safety cleanup`() {
        val finish = CountDownLatch(1)
        val started = CountDownLatch(1)
        val bridge = object : RecordingBridge() {
            override fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean {
                assertEquals(3000L, timeoutMs)
                started.countDown()
                return finish.await(3, TimeUnit.SECONDS)
            }
        }
        val channel = MainInputChannel(bridge)
        try {
            val session = channel.open(InputTask.PATHING)!!
            val start = System.nanoTime()
            assertFalse(AccessibilityTouchClient(session).revokePermitAndRelease(40))
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500)
            assertTrue(started.await(1, TimeUnit.SECONDS))
            finish.countDown()
            assertTrue(session.cancelAndWait())
        } finally {
            finish.countDown()
            channel.close()
        }
    }

    @Test
    fun `gadget receipts survive overlay and permit rotation`() {
        for (receipt in DispatchReceipt.entries) {
            val channel = MainInputChannel(object : RecordingBridge() {
                override fun dispatch(permit: InputPermit, gesture: InputGesture) = receipt
            })
            try {
                val rotating = overlayTouch(channel) { true }
                assertEquals(receipt, rotating.tapReceipt(1, 2, 50))
                assertEquals(receipt == DispatchReceipt.ACCEPTED, rotating.permitActive)
                assertTrue(rotating.revokePermitAndRelease())
                assertFalse(rotating.permitActive)
                assertEquals(DispatchReceipt.NOT_ACCEPTED, rotating.tapReceipt(1, 2, 50))
            } finally {
                channel.close()
            }
        }
    }

    @Test
    fun `gadget expiry after passthrough and queue is rejected before system dispatch`() {
        for (queued in listOf(200L, 201L)) {
            var now = 1000L
            val permits = InputPermitAuthority(newConnectionId = { "conn" })
            permits.connect()
            var calls = 0
            var reached: Boolean? = null
            val channel = MainInputChannel(object : RecordingBridge() {
                override fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt {
                    permits.open(permit.task, permit.batchId)
                    now += queued
                    val tap = gesture as InputGesture.Tap
                    val attempt = permits.dispatch(permit, tap.gadget, { now }, { true }) {
                        calls++
                        now += 600
                        true
                    }
                    reached = attempt.reachedSystem
                    return attempt.receipt
                }
            })
            try {
                val touch = overlayTouch(channel) { now += 300; true }
                val gadget = GadgetTap(1500)
                val receipt = touch.tapReceipt(1, 2, 50, gadget)
                val accepted = queued == 200L
                assertEquals(if (accepted) DispatchReceipt.ACCEPTED else DispatchReceipt.NOT_ACCEPTED, receipt)
                assertEquals(accepted, reached)
                assertEquals(if (accepted) 1 else 0, calls)
                assertEquals(if (accepted) 1500L else null, gadget.dispatchedAtMs)
            } finally {
                channel.close()
            }
        }
    }

    @Test
    fun `gadget accepted without timestamp is unknown on the ordered channel`() {
        val channel = MainInputChannel(RecordingBridge())
        try {
            val touch = overlayTouch(channel) { true }
            assertEquals(DispatchReceipt.UNKNOWN, touch.tapReceipt(1, 2, 50, GadgetTap(1500)))
            assertFalse(touch.permitActive)
        } finally {
            channel.close()
        }
    }

    private fun overlayTouch(channel: MainInputChannel, awaitWindowUpdate: () -> Boolean): RotatingTouchClient {
        val session = channel.open(InputTask.PATHING)!!
        val rotating = RotatingTouchClient { null }
        rotating.replace(PassthroughTouchClient(object : PassthroughOverlay {
            override fun prepareArea(x1: Int, y1: Int, x2: Int, y2: Int) = true
            override fun restore() = Unit
        }, AccessibilityTouchClient(session), object : MainThreadExecutor {
            override fun isMain() = false
            override fun postDelayed(delayMs: Long, task: () -> Unit): Boolean {
                task()
                return true
            }
        }, awaitWindowUpdate))
        return rotating
    }

    private open class RecordingBridge : InputBridge {
        val events = CopyOnWriteArrayList<String>()
        val openedPackages = CopyOnWriteArrayList<String?>()
        private var active: InputPermit? = null

        override fun openPermit(task: InputTask, batchId: Long): PermitGrant {
            openedPackages += null
            events += "open:$batchId"
            return PermitGrant(InputPermit("conn", batchId, task).also { active = it })
        }

        override fun openPermit(
            task: InputTask,
            batchId: Long,
            boundPackage: String?,
        ): PermitGrant {
            openedPackages += boundPackage
            events += "open:$batchId"
            return PermitGrant(
                InputPermit("conn", batchId, task, boundPackage.orEmpty()).also { active = it },
            )
        }

        override fun revokePermit(permit: InputPermit): Boolean {
            events += "revoke:${permit.batchId}"
            if (active == permit) active = null
            return true
        }

        override fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean {
            events += "cleanup:${scope.batchId}"
            return scope.connectionId == "conn"
        }

        override fun reportUnknown(permit: InputPermit, reason: String): Boolean {
            events += "unknown:${permit.batchId}"
            if (active == permit) active = null
            return true
        }

        override fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt {
            events += "dispatch:${permit.batchId}:${gesture.kind}"
            return if (active == permit) DispatchReceipt.ACCEPTED else DispatchReceipt.NOT_ACCEPTED
        }
    }
}
