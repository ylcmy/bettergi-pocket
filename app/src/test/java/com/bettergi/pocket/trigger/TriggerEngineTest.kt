package com.bettergi.pocket.trigger

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.input.ActionEmitter
import com.bettergi.pocket.input.AutomationAction
import com.bettergi.pocket.input.AutomationController
import com.bettergi.pocket.input.ClickAction
import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.InputBatch
import com.bettergi.pocket.input.InputBridge
import com.bettergi.pocket.input.InputGesture
import com.bettergi.pocket.input.InputPermit
import com.bettergi.pocket.input.InputSession
import com.bettergi.pocket.input.InputTask
import com.bettergi.pocket.input.MainInputChannel
import com.bettergi.pocket.input.PermitGrant
import com.bettergi.pocket.pathing.TaskGate
import com.bettergi.pocket.settings.TriggerSettings
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TriggerEngineTest {
    private class FakeSettings(initial: TriggerSettings) : TriggerSettingsSource {
        @Volatile
        var current = initial
        private val listeners = ArrayList<(TriggerSettings) -> Unit>()

        override fun get(): TriggerSettings = current

        override fun addListener(listener: (TriggerSettings) -> Unit) {
            listeners += listener
        }

        override fun removeListener(listener: (TriggerSettings) -> Unit) {
            listeners -= listener
        }

        fun update(next: TriggerSettings) {
            current = next
            listeners.toList().forEach { it(next) }
        }
    }

    private class FakeCapture : TriggerCaptureSource {
        override fun isRunning(): Boolean = true
        override fun discardLatestImages() = Unit
        override fun acquireLatestBgr(): CapturedBgrFrame? = null
        override fun capturedSize(): Pair<Int, Int> = 100 to 100
    }

    private class FakeScheduler : TriggerScheduler {
        private val queue = LinkedBlockingQueue<Pair<Long, () -> Unit>>()
        override fun post(delayMs: Long, task: () -> Unit): Boolean {
            queue += delayMs to task
            return true
        }

        override fun cancel() {
            queue.clear()
        }

        override fun release() {
            queue.clear()
        }

        fun takeNext(): () -> Unit = queue.poll(2, TimeUnit.SECONDS)?.second
            ?: error("no scheduled task")

        fun runNext() = takeNext().invoke()
    }

    private class DemoFeature(
        private val gate: CountDownLatch? = null,
        private val entered: CountDownLatch? = null,
    ) : TriggerFeature {
        override val key: String = "AutoSkip"
        override fun isEnabled(settings: TriggerSettings): Boolean =
            settings.screenShareEnabled && settings.autoSkipEnabled
        override fun needsFrame(settings: TriggerSettings): Boolean = false
        override fun onTick(tick: FeatureTick, settings: TriggerSettings, actions: ActionEmitter) {
            entered?.countDown()
            gate?.await(3, TimeUnit.SECONDS)
            actions.emit(ClickAction(10, 20))
        }
    }

    private class RecordingBridge : InputBridge {
        val events = CopyOnWriteArrayList<String>()
        var enforceActivePermit = false
        var activePermit: InputPermit? = null
        var serviceConnection = "conn-1"
        var openRejection: String? = null
        private var connectionGeneration = 1

        fun reconnectService() {
            connectionGeneration += 1
            serviceConnection = "conn-$connectionGeneration"
            activePermit = null
        }

        override fun openPermit(task: InputTask, batchId: Long): PermitGrant {
            events += "open:$task:$batchId"
            if (openRejection != null) return PermitGrant(reason = openRejection)
            return PermitGrant(InputPermit(serviceConnection, batchId, task).also { activePermit = it })
        }
        override fun revokePermit(permit: InputPermit): Boolean {
            events += "revoke:${permit.task}:${permit.batchId}"
            if (activePermit == permit) activePermit = null
            return true
        }
        override fun releaseBatch(scope: InputBatch, timeoutMs: Long): Boolean {
            events += "cleanup:${scope.batchId}"
            return true
        }
        override fun reportUnknown(permit: InputPermit, reason: String): Boolean {
            if (activePermit == permit) activePermit = null
            return true
        }
        override fun dispatch(permit: InputPermit, gesture: InputGesture): DispatchReceipt {
            events += "dispatch:${permit.batchId}:${gesture.kind}"
            if (enforceActivePermit && activePermit != permit) return DispatchReceipt.NOT_ACCEPTED
            return DispatchReceipt.ACCEPTED
        }
    }

    private class RecordingActions : AutomationController {
        val actions = CopyOnWriteArrayList<AutomationAction>()
        val sessions = CopyOnWriteArrayList<InputSession>()
        override fun execute(
            session: InputSession?,
            action: AutomationAction,
        ): CompletableFuture<DispatchReceipt> {
            if (session != null) {
                sessions += session
                actions += action
            }
            return CompletableFuture.completedFuture(DispatchReceipt.ACCEPTED)
        }
    }

    private class DispatchingActions : AutomationController {
        val receipts = CopyOnWriteArrayList<DispatchReceipt>()
        val sessions = CopyOnWriteArrayList<InputSession>()

        override fun execute(
            session: InputSession?,
            action: AutomationAction,
        ): CompletableFuture<DispatchReceipt> {
            if (session == null) return CompletableFuture.completedFuture(DispatchReceipt.NOT_ACCEPTED)
            sessions += session
            val result = session.dispatch(InputGesture.Tap(10, 20))
            result.whenComplete { receipt, _ ->
                receipts += if (receipt == null) DispatchReceipt.UNKNOWN else receipt
            }
            return result
        }
    }

    @Test
    fun `controlled flow dispatches one action and stop revokes then cleans`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 1L })
        val settings = FakeSettings(enabledSettings())
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = FakeCapture(),
            features = listOf(DemoFeature()),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
        )
        try {
            engine.start()
            scheduler.runNext()
            assertEquals(1, actions.actions.size)
            assertEquals(ClickAction(10, 20), actions.actions.single())
            assertEquals(listOf("open:REALTIME:1"), bridge.events.toList())
            engine.stop()
            waitUntil { bridge.events.contains("cleanup:1") }
            assertEquals(
                listOf("open:REALTIME:1", "revoke:REALTIME:1", "cleanup:1"),
                bridge.events.toList(),
            )
        } finally {
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `stop during recognition drops returned action and revokes permit`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 2L })
        val settings = FakeSettings(enabledSettings())
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = FakeCapture(),
            features = listOf(DemoFeature(gate, entered)),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
        )
        try {
            engine.start()
            val tick = scheduler.takeNext()
            val worker = Thread(tick, "TriggerTickTest").apply { start() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            engine.stop()
            gate.countDown()
            worker.join(2000)
            assertTrue("late recognition must not dispatch", actions.actions.isEmpty())
            waitUntil { bridge.events.contains("cleanup:2") }
            assertEquals(
                listOf("open:REALTIME:2", "revoke:REALTIME:2", "cleanup:2"),
                bridge.events.toList(),
            )
        } finally {
            gate.countDown()
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `disabling realtime feature during recognition cancels batch`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 3L })
        val settings = FakeSettings(enabledSettings())
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = FakeCapture(),
            features = listOf(DemoFeature(gate, entered)),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
        )
        try {
            engine.start()
            val tick = scheduler.takeNext()
            val worker = Thread(tick, "TriggerTickTest").apply { start() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            settings.update(enabledSettings().copy(autoSkipEnabled = false))
            gate.countDown()
            worker.join(2000)
            assertTrue(actions.actions.isEmpty())
            waitUntil { bridge.events.contains("cleanup:3") }
            assertTrue(bridge.events.contains("revoke:REALTIME:3"))
        } finally {
            gate.countDown()
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `task switch during recognition prevents realtime action`() {
        val bridge = RecordingBridge()
        val channel = MainInputChannel(bridge = bridge, batchIds = { 4L })
        val settings = FakeSettings(enabledSettings())
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = FakeCapture(),
            features = listOf(DemoFeature(gate, entered)),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
        )
        try {
            engine.start()
            val tick = scheduler.takeNext()
            val worker = Thread(tick, "TriggerTickTest").apply { start() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            TaskGate.exclusiveRunning = true
            gate.countDown()
            worker.join(2000)
            assertTrue(actions.actions.isEmpty())
            waitUntil { bridge.events.contains("cleanup:4") }
        } finally {
            TaskGate.exclusiveRunning = false
            gate.countDown()
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `service restart invalidates stale realtime session and next tick reacquires`() {
        val bridge = RecordingBridge().apply { enforceActivePermit = true }
        var nextBatch = 30L
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        val settings = FakeSettings(enabledSettings())
        val actions = DispatchingActions()
        val scheduler = FakeScheduler()
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = FakeCapture(),
            features = listOf(DemoFeature()),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
        )
        try {
            engine.start()
            scheduler.runNext()
            waitUntil { actions.receipts.size == 1 }
            assertEquals(DispatchReceipt.ACCEPTED, actions.receipts[0])

            bridge.reconnectService()
            scheduler.runNext()
            waitUntil { actions.receipts.size == 2 }
            assertEquals(DispatchReceipt.NOT_ACCEPTED, actions.receipts[1])
            assertFalse("stale session must be inactive before rejection returns", actions.sessions[0].isActive())

            scheduler.runNext()
            waitUntil { actions.receipts.size == 3 }
            assertEquals(DispatchReceipt.ACCEPTED, actions.receipts[2])
            assertNotEquals(
                actions.sessions[0].permit.connectionId,
                actions.sessions[2].permit.connectionId,
            )
            assertEquals(2, bridge.events.count { it.startsWith("open:") })
        } finally {
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `input unavailable cancels current batch while engine stays ready for fresh frame`() {
        val bridge = RecordingBridge()
        var nextBatch = 40L
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        val settings = FakeSettings(enabledSettings())
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = FakeCapture(),
            features = listOf(DemoFeature()),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
        )
        try {
            engine.start()
            scheduler.runNext()
            assertEquals(1, actions.actions.size)

            engine.onInputUnavailable()
            waitUntil { bridge.events.contains("cleanup:40") }
            assertEquals(
                listOf("open:REALTIME:40", "revoke:REALTIME:40", "cleanup:40"),
                bridge.events.toList(),
            )

            scheduler.runNext()
            assertEquals(2, actions.actions.size)
            assertTrue(bridge.events.contains("open:REALTIME:41"))
        } finally {
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `realtime submits no click when foreground permit is unavailable`() {
        val bridge = RecordingBridge().apply { openRejection = "原神不在前台" }
        val channel = MainInputChannel(bridge = bridge, batchIds = { 45L })
        val settings = FakeSettings(enabledSettings())
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = FakeCapture(),
            features = listOf(DemoFeature()),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
        )
        try {
            engine.start()
            scheduler.runNext()
            assertTrue("recognition result must not be submitted without a permit", actions.actions.isEmpty())
            assertTrue(bridge.events.none { it.startsWith("dispatch:") })
            assertTrue(bridge.events.single() == "open:REALTIME:45")
        } finally {
            engine.release()
            channel.close()
        }
    }

    private fun enabledSettings() = TriggerSettings(
        screenShareEnabled = true,
        autoPickEnabled = false,
        autoSkipEnabled = true,
        quickSkipDialogueEnabled = true,
    )

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not met in time" }
            Thread.sleep(5)
        }
    }
}
