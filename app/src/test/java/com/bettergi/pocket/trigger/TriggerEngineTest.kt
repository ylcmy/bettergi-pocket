package com.bettergi.pocket.trigger

import com.bettergi.pocket.capture.CaptureFrameMetadata
import com.bettergi.pocket.capture.CaptureSessionInfo
import com.bettergi.pocket.capture.CaptureSessionSnapshot
import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.feature.autopick.AutoPickFeature
import com.bettergi.pocket.feature.autoskip.AutoSkipFeature
import com.bettergi.pocket.feature.autoskip.AutoSkipObservation
import com.bettergi.pocket.feature.autoskip.AutoSkipVision
import com.bettergi.pocket.input.AutomationAction
import com.bettergi.pocket.input.AutomationController
import com.bettergi.pocket.input.CaptureDeadlineScheduler
import com.bettergi.pocket.input.CaptureLivenessCoordinator
import com.bettergi.pocket.input.CaptureScheduledTask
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
import com.bettergi.pocket.input.RealtimeActionEnvelope
import com.bettergi.pocket.input.RealtimeGrant
import com.bettergi.pocket.pathing.TaskGate
import com.bettergi.pocket.pathing.TaskGateSnapshot
import com.bettergi.pocket.recognition.CaptureContent
import com.bettergi.pocket.recognition.area.Region
import com.bettergi.pocket.recognition.area.TranslationConverter
import com.bettergi.pocket.recognition.opencv.OpenCvRuntime
import com.bettergi.pocket.settings.TriggerSettings
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat

class TriggerEngineTest {
    private class FakeSettings(initial: TriggerSettings) : TriggerSettingsSource {
        @Volatile
        var current = initial
        private val listeners = ArrayList<(TriggerSettings) -> Unit>()

        var onRead: (() -> Unit)? = null
        override fun get(): TriggerSettings {
            onRead?.invoke()
            return current
        }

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

    private class FakeClock(var now: Long = 1_000L)

    private class FakeCapture : TriggerCaptureSource {
        @Volatile
        var running = true
        @Volatile
        var size: Pair<Int, Int>? = 100 to 100
        @Volatile
        var session: CaptureSessionInfo? = null
        @Volatile
        var lastFrame: CaptureFrameMetadata? = null
        var frameFactory: ((CaptureFrameMetadata) -> Mat)? = null
        val acquiredSequences = CopyOnWriteArrayList<Long>()
        val acquireCalls = AtomicInteger()
        val discardCalls = AtomicInteger()

        fun setFrame(
            sessionId: Long,
            sequence: Long,
            arrivalElapsedMs: Long,
            width: Int = 100,
            height: Int = 100,
        ): CaptureFrameMetadata {
            val current = session
            if (current == null || current.sessionId != sessionId) {
                session = CaptureSessionInfo(sessionId, width, height, arrivalElapsedMs)
            }
            size = width to height
            return CaptureFrameMetadata(sessionId, sequence, arrivalElapsedMs, width, height).also {
                lastFrame = it
            }
        }

        override fun isRunning(): Boolean = running

        override fun discardLatestImages() {
            discardCalls.incrementAndGet()
        }

        override fun acquireLatestBgr(): CapturedBgrFrame? {
            acquireCalls.incrementAndGet()
            val metadata = lastFrame ?: return null
            val factory = frameFactory ?: return null
            acquiredSequences += metadata.sequence
            return CapturedBgrFrame(
                width = metadata.width,
                height = metadata.height,
                bgr = factory(metadata),
                sequence = metadata.sequence,
                sessionId = metadata.sessionId,
                arrivalElapsedMs = metadata.arrivalElapsedMs,
            )
        }

        override fun capturedSize(): Pair<Int, Int>? = size

        override fun snapshot(): CaptureSessionSnapshot? =
            CaptureSessionSnapshot(session, lastFrame)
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

        fun runNext() {
            val task = queue.poll(2, TimeUnit.SECONDS)?.second ?: error("no scheduled task")
            task.invoke()
        }

        fun takeNext(): () -> Unit = queue.poll(2, TimeUnit.SECONDS)?.second
            ?: error("no scheduled task")
    }

    private class ScriptedFeature(
        override val key: String,
        override val priority: Int = 100,
        private val needsFrameFlag: Boolean = false,
        private val enabled: (TriggerSettings) -> Boolean = { it.screenShareEnabled },
        private val decide: (FeatureTick, TriggerSettings) -> FeatureDecision,
    ) : TriggerFeature {
        val ticks = AtomicInteger()

        override fun isEnabled(settings: TriggerSettings): Boolean = enabled(settings)

        override fun needsFrame(settings: TriggerSettings): Boolean = needsFrameFlag

        override fun onTick(tick: FeatureTick, settings: TriggerSettings): FeatureDecision {
            ticks.incrementAndGet()
            return decide(tick, settings)
        }
    }

    private data class Submission(
        val session: InputSession,
        val action: AutomationAction,
        val envelope: RealtimeActionEnvelope,
        val guard: (RealtimeActionEnvelope) -> Boolean,
    )

    private class RecordingActions : AutomationController {
        val submissions = CopyOnWriteArrayList<Submission>()
        private val futures = ArrayDeque<CompletableFuture<DispatchReceipt>>()

        @Synchronized
        fun enqueueFuture(future: CompletableFuture<DispatchReceipt>) {
            futures.addLast(future)
        }

        @Synchronized
        private fun nextFuture(): CompletableFuture<DispatchReceipt> =
            futures.removeFirstOrNull() ?: CompletableFuture.completedFuture(DispatchReceipt.ACCEPTED)

        override fun execute(
            session: InputSession?,
            action: AutomationAction,
        ): CompletableFuture<DispatchReceipt> {
            if (session == null) return CompletableFuture.completedFuture(DispatchReceipt.NOT_ACCEPTED)
            return nextFuture()
        }

        override fun execute(
            session: InputSession?,
            action: AutomationAction,
            envelope: RealtimeActionEnvelope,
            guard: (RealtimeActionEnvelope) -> Boolean,
        ): CompletableFuture<DispatchReceipt> {
            if (session == null) return CompletableFuture.completedFuture(DispatchReceipt.NOT_ACCEPTED)
            submissions += Submission(session, action, envelope, guard)
            return nextFuture()
        }
    }

    private class SessionDispatchingActions : AutomationController {
        val sessions = CopyOnWriteArrayList<InputSession>()
        val receipts = CopyOnWriteArrayList<DispatchReceipt>()

        override fun execute(
            session: InputSession?,
            action: AutomationAction,
        ): CompletableFuture<DispatchReceipt> {
            if (session == null) return CompletableFuture.completedFuture(DispatchReceipt.NOT_ACCEPTED)
            sessions += session
            val result = session.dispatch(InputGesture.Tap(10, 20))
            result.whenComplete { receipt, _ ->
                receipts += receipt ?: DispatchReceipt.UNKNOWN
            }
            return result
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

    private class Harness(
        features: List<TriggerFeature>,
        settings: TriggerSettings = enabledSettings(),
        val clock: FakeClock = FakeClock(),
        val capture: FakeCapture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) },
        val actions: RecordingActions = RecordingActions(),
        val scheduler: FakeScheduler = FakeScheduler(),
        val bridge: RecordingBridge = RecordingBridge(),
        nextBatch: () -> Long = { nextBatchValue.getAndIncrement().toLong() },
    ) : AutoCloseable {
        val settingsSource = FakeSettings(settings)
        val channel = MainInputChannel(bridge = bridge, batchIds = nextBatch)
        val engine = TriggerEngine(
            settingsSource = settingsSource,
            captureSource = capture,
            features = features,
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
            elapsedRealtimeMs = { clock.now },
        )

        fun tickAt(timeMs: Long) {
            clock.now = timeMs
            scheduler.runNext()
        }

        override fun close() {
            engine.release()
            channel.close()
        }
    }

    @Before
    fun resetTaskGate() {
        TaskGate.enterExclusive(nowElapsedMs = 0L)
        TaskGate.exitExclusive(nowElapsedMs = 0L)
        nextBatchValue.set(100)
    }

    @After
    fun clearTaskGate() {
        TaskGate.exitExclusive(nowElapsedMs = 0L)
    }

    @Test
    fun `service order does not override fixed priority and only one envelope is submitted`() {
        val autoSkip = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20)) },
        )
        val quickTeleport = ScriptedFeature(
            key = "QuickTeleport",
            priority = TriggerPriority.QUICK_TELEPORT,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(30, 40)) },
        )
        val autoPick = ScriptedFeature(
            key = "AutoPick",
            priority = TriggerPriority.AUTO_PICK,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(50, 60)) },
        )
        Harness(listOf(autoPick, quickTeleport, autoSkip)).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)

            val submission = harness.actions.submissions.single()
            assertEquals(ClickAction(10, 20), submission.action)
            assertEquals("AutoSkip", submission.envelope.featureKey)
            assertEquals(1L, submission.envelope.captureSessionId)
            assertEquals(1L, submission.envelope.captureSequence)
            assertEquals(1_000L, submission.envelope.capturedAtElapsedMs)
            assertEquals(TaskGate.snapshot().epoch, submission.envelope.taskGateEpoch)
            assertEquals(submission.session.permit.batch, submission.envelope.batch)
            assertEquals(1, autoSkip.ticks.get())
            assertEquals(0, quickTeleport.ticks.get())
            assertEquals(0, autoPick.ticks.get())
        }
    }

    @Test
    fun `first hit without action still blocks all lower priority features`() {
        val high = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.HitNoAction("waiting") },
        )
        val low = ScriptedFeature(
            key = "AutoPick",
            priority = TriggerPriority.AUTO_PICK,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(50, 60)) },
        )
        Harness(listOf(low, high)).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)

            assertTrue(harness.actions.submissions.isEmpty())
            assertEquals(1, high.ticks.get())
            assertEquals(0, low.ticks.get())
        }
    }

    @Test
    fun `option cooldown blocks lower priority and never falls back to quick skip`() {
        var hasOption = true
        val autoSkip = AutoSkipFeature(
            vision = AutoSkipVision { content ->
                AutoSkipObservation(
                    hitCount = if (hasOption) 1 else 0,
                    topOption = if (hasOption) {
                        Region(
                            width = 10,
                            height = 10,
                            prev = content.captureRectArea,
                            prevConverter = TranslationConverter(30, 40),
                        )
                    } else {
                        null
                    },
                )
            },
        )
        val low = ScriptedFeature(
            key = "AutoPick",
            priority = TriggerPriority.AUTO_PICK,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(50, 60)) },
        )
        val capture = FakeCapture().apply {
            frameFactory = { Mat(it.height, it.width, CvType.CV_8UC3) }
            setFrame(1L, 1L, 1_000L)
        }
        Harness(listOf(low, autoSkip), capture = capture).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)
            assertEquals(ClickAction(35, 45), harness.actions.submissions.single().action)

            capture.setFrame(1L, 2L, 1_050L)
            harness.tickAt(1_060L)
            assertEquals("cooldown must not request a second action", 1, harness.actions.submissions.size)
            assertEquals("cooldown hit still blocks AutoPick", 0, low.ticks.get())

            capture.setFrame(1L, 3L, 1_410L)
            harness.tickAt(1_410L)
            assertEquals(2, harness.actions.submissions.size)
            assertEquals(ClickAction(35, 45), harness.actions.submissions[1].action)

            hasOption = false
            capture.setFrame(1L, 4L, 1_500L)
            harness.tickAt(1_510L)
            assertEquals(ClickAction(50, 80), harness.actions.submissions[2].action)
        }
    }

    @Test
    fun `auto pick cooldown is accepted only and blocks lower priority while active`() {
        val autoPick = AutoPickFeature(available = true)
        val low = ScriptedFeature(
            key = "Lower",
            priority = 40,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(1, 2)) },
        )
        val settings = TriggerSettings(
            screenShareEnabled = true,
            autoPickEnabled = true,
            autoSkipEnabled = false,
            quickSkipDialogueEnabled = true,
        )
        Harness(listOf(low, autoPick), settings = settings).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)
            assertEquals(1, harness.actions.submissions.size)
            assertEquals(ClickAction(50, 80), harness.actions.submissions.single().action)

            harness.capture.setFrame(1L, 2L, 1_799L)
            harness.tickAt(1_799L)
            assertEquals(1, harness.actions.submissions.size)
            assertEquals(0, low.ticks.get())

            harness.capture.setFrame(1L, 3L, 1_810L)
            harness.tickAt(1_810L)
            assertEquals(2, harness.actions.submissions.size)
            assertEquals(ClickAction(50, 80), harness.actions.submissions[1].action)
        }
    }

    @Test
    fun `rejected action consumes frame without cooldown and is not retried until a newer frame`() {
        val future = CompletableFuture<DispatchReceipt>()
        val actions = RecordingActions().apply { enqueueFuture(future) }
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20), 400L, "option") },
        )
        Harness(listOf(feature), actions = actions).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)
            assertEquals(1, actions.submissions.size)

            harness.capture.setFrame(1L, 2L, 1_050L)
            harness.tickAt(1_060L)
            assertEquals("pending feature cannot request twice", 1, actions.submissions.size)

            future.complete(DispatchReceipt.NOT_ACCEPTED)
            harness.tickAt(1_070L)
            assertEquals("already consumed frame is not retried", 1, actions.submissions.size)

            harness.capture.setFrame(1L, 3L, 1_080L)
            harness.tickAt(1_090L)
            assertEquals("rejection did not consume cooldown", 2, actions.submissions.size)
        }
    }

    @Test
    fun `duplicate sequence is consumed once and new session resets baseline`() {
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20)) },
        )
        val capture = FakeCapture().apply { setFrame(8L, 5L, 1_000L) }
        Harness(listOf(feature), capture = capture).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)
            harness.tickAt(1_020L)
            assertEquals(1, harness.actions.submissions.size)
            assertEquals(1, feature.ticks.get())

            capture.setFrame(8L, 6L, 1_030L)
            harness.tickAt(1_040L)
            assertEquals(2, harness.actions.submissions.size)
            assertEquals(6L, harness.actions.submissions[1].envelope.captureSequence)

            capture.setFrame(9L, 1L, 1_050L)
            harness.tickAt(1_060L)
            assertEquals(3, harness.actions.submissions.size)
            assertEquals(9L, harness.actions.submissions[2].envelope.captureSessionId)
            assertEquals(1L, harness.actions.submissions[2].envelope.captureSequence)
        }
    }

    @Test
    fun `frame expiry permits exact boundary and drops delayed recognition`() {
        var delayRecognitionMs = 0L
        val clock = FakeClock(1_500L)
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            needsFrameFlag = true,
            decide = { _, _ ->
                clock.now += delayRecognitionMs
                FeatureDecision.RequestAction(ClickAction(10, 20))
            },
        )
        val capture = FakeCapture().apply {
            frameFactory = { Mat(it.height, it.width, CvType.CV_8UC3) }
            setFrame(1L, 1L, 1_000L)
        }
        Harness(listOf(feature), clock = clock, capture = capture).use { harness ->
            harness.engine.start()
            harness.tickAt(1_500L)
            assertEquals("exactly 500ms is still valid", 1, harness.actions.submissions.size)

            delayRecognitionMs = 501L
            capture.setFrame(1L, 2L, 2_000L)
            harness.tickAt(2_000L)
            assertEquals("OCR delay must drop the action", 1, harness.actions.submissions.size)
            assertEquals("delayed frame is consumed", 2, feature.ticks.get())

            delayRecognitionMs = 0L
            harness.tickAt(2_510L)
            assertEquals("stale frame is not retried", 2, feature.ticks.get())
        }
    }

    @Test
    fun `newer frame during recognition invalidates the pending action`() {
        val capture = FakeCapture().apply {
            frameFactory = { Mat(it.height, it.width, CvType.CV_8UC3) }
            setFrame(1L, 1L, 1_000L)
        }
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            needsFrameFlag = true,
            decide = { _, _ ->
                capture.setFrame(1L, 2L, 1_020L)
                FeatureDecision.RequestAction(ClickAction(10, 20))
            },
        )
        Harness(listOf(feature), capture = capture).use { harness ->
            harness.engine.start()
            harness.tickAt(1_030L)
            assertTrue(harness.actions.submissions.isEmpty())
            assertEquals(1, feature.ticks.get())
        }
    }

    @Test
    fun `capture stop during recognition drops the returned action`() {
        val capture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) }
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ ->
                capture.running = false
                FeatureDecision.RequestAction(ClickAction(10, 20))
            },
        )
        Harness(listOf(feature), capture = capture).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)
            assertTrue(harness.actions.submissions.isEmpty())
            assertEquals(1, feature.ticks.get())
        }
    }

    @Test
    fun `same tick content is shared while active and released before next tick`() {
        val observed = ArrayList<CaptureContent>()
        val miss = ScriptedFeature(
            key = "First",
            priority = 10,
            needsFrameFlag = true,
            decide = { tick, _ ->
                observed += tick.content!!
                FeatureDecision.Miss
            },
        )
        val hit = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            needsFrameFlag = true,
            decide = { tick, _ ->
                observed += tick.content!!
                FeatureDecision.RequestAction(ClickAction(10, 20))
            },
        )
        val capture = FakeCapture().apply {
            frameFactory = { Mat(it.height, it.width, CvType.CV_8UC3) }
            setFrame(1L, 1L, 1_000L)
        }
        Harness(listOf(miss, hit), capture = capture).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)
            assertEquals(2, observed.size)
            assertTrue(observed[0] === observed[1])
            assertTrue(observed[0].nativeRegion.srcMat.empty())

            capture.setFrame(1L, 2L, 1_020L)
            harness.tickAt(1_030L)
            assertEquals(4, observed.size)
            assertFalse(observed[2] === observed[0])
            assertTrue(observed[2].nativeRegion.srcMat.empty())
        }
    }

    @Test
    fun `exclusive gate does not acquire or discard frames and exit requires a post exit frame`() {
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20)) },
        )
        val capture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) }
        Harness(listOf(feature), capture = capture).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)
            assertEquals(1, harness.actions.submissions.size)
            val acquiresBefore = capture.acquireCalls.get()
            val discardsBefore = capture.discardCalls.get()

            TaskGate.enterExclusive(nowElapsedMs = 1_100L)
            harness.tickAt(1_150L)
            assertEquals(acquiresBefore, capture.acquireCalls.get())
            assertEquals(discardsBefore, capture.discardCalls.get())
            assertEquals(1, harness.actions.submissions.size)

            capture.setFrame(1L, 2L, 1_200L)
            TaskGate.exitExclusive(nowElapsedMs = 1_300L)
            val exited = TaskGate.snapshot()
            harness.tickAt(1_310L)
            assertEquals("pre-exit frame cannot replay", 1, harness.actions.submissions.size)
            assertEquals(1, feature.ticks.get())

            capture.setFrame(1L, 3L, 1_320L)
            harness.tickAt(1_330L)
            assertEquals(2, harness.actions.submissions.size)
            assertEquals(exited.epoch, harness.actions.submissions[1].envelope.taskGateEpoch)
            assertEquals(3L, harness.actions.submissions[1].envelope.captureSequence)
        }
    }

    @Test
    fun `stop during recognition drops returned action and revokes permit`() {
        val bridge = RecordingBridge()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ ->
                entered.countDown()
                gate.await(3, TimeUnit.SECONDS)
                FeatureDecision.RequestAction(ClickAction(10, 20))
            },
        )
        val channel = MainInputChannel(bridge = bridge, batchIds = { 2L })
        val scheduler = FakeScheduler()
        val actions = RecordingActions()
        val engine = TriggerEngine(
            settingsSource = FakeSettings(enabledSettings()),
            captureSource = FakeCapture().apply { setFrame(1L, 1L, 1_000L) },
            features = listOf(feature),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
            elapsedRealtimeMs = { 1_010L },
        )
        try {
            engine.start()
            val tick = scheduler.takeNext()
            val worker = Thread(tick, "TriggerTickTest").apply { start() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            engine.stop()
            gate.countDown()
            worker.join(2_000)
            assertTrue("late recognition must not dispatch", actions.submissions.isEmpty())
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
    fun `settings change during recognition drops action and does not consume cooldown`() {
        val settings = FakeSettings(enabledSettings())
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        var allow = true
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            enabled = { it.screenShareEnabled },
            decide = { _, _ ->
                if (allow) {
                    entered.countDown()
                    gate.await(3, TimeUnit.SECONDS)
                    FeatureDecision.RequestAction(ClickAction(10, 20), 400L, "option")
                } else {
                    FeatureDecision.RequestAction(ClickAction(10, 20), 400L, "option")
                }
            },
        )
        val capture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) }
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val clock = FakeClock(1_010L)
        val channel = MainInputChannel(RecordingBridge(), batchIds = { 3L })
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = capture,
            features = listOf(feature),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
            elapsedRealtimeMs = { clock.now },
        )
        try {
            engine.start()
            val tick = scheduler.takeNext()
            val worker = Thread(tick, "TriggerTickTest").apply { start() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            settings.update(enabledSettings().copy(quickSkipDialogueEnabled = false))
            gate.countDown()
            worker.join(2_000)
            assertTrue(actions.submissions.isEmpty())

            allow = false
            capture.setFrame(1L, 2L, 1_020L)
            clock.now = 1_030L
            scheduler.runNext()
            assertEquals(1, actions.submissions.size)
        } finally {
            gate.countDown()
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `task switch during recognition prevents realtime action and marks epoch transition`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ ->
                entered.countDown()
                gate.await(3, TimeUnit.SECONDS)
                FeatureDecision.RequestAction(ClickAction(10, 20))
            },
        )
        val capture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) }
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val channel = MainInputChannel(RecordingBridge(), batchIds = { 4L })
        val engine = TriggerEngine(
            settingsSource = FakeSettings(enabledSettings()),
            captureSource = capture,
            features = listOf(feature),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
            elapsedRealtimeMs = { 1_010L },
        )
        try {
            engine.start()
            val tick = scheduler.takeNext()
            val worker = Thread(tick, "TriggerTickTest").apply { start() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            TaskGate.enterExclusive(nowElapsedMs = 1_020L)
            gate.countDown()
            worker.join(2_000)
            assertTrue(actions.submissions.isEmpty())
        } finally {
            TaskGate.exitExclusive(nowElapsedMs = 1_020L)
            gate.countDown()
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `next frame cannot slip between acceptance validation and cooldown`() {
        val future = CompletableFuture<DispatchReceipt>()
        val actions = RecordingActions().apply { enqueueFuture(future) }
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20), 400L, "option") },
        )
        Harness(listOf(feature), actions = actions).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)
            harness.settingsSource.onRead = {
                harness.settingsSource.onRead = null
                harness.capture.setFrame(1L, 2L, 1_020L)
                harness.tickAt(1_030L)
            }
            future.complete(DispatchReceipt.ACCEPTED)
            assertEquals(2, feature.ticks.get())
            assertEquals(1, actions.submissions.size)
        }
    }

    @Test
    fun `late accepted result after stop does not consume cooldown`() {
        val future = CompletableFuture<DispatchReceipt>()
        val actions = RecordingActions().apply { enqueueFuture(future) }
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20), 400L, "option") },
        )
        val capture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) }
        Harness(listOf(feature), capture = capture, actions = actions).use { harness ->
            harness.engine.start()
            harness.tickAt(1_010L)
            assertEquals(1, actions.submissions.size)
            harness.engine.stop()
            future.complete(DispatchReceipt.ACCEPTED)

            harness.engine.start()
            capture.setFrame(1L, 2L, 1_050L)
            harness.tickAt(1_060L)
            assertEquals(2, actions.submissions.size)
        }
    }

    @Test
    fun `service restart invalidates stale realtime session and next tick reacquires`() {
        val bridge = RecordingBridge().apply { enforceActivePermit = true }
        var nextBatch = 30L
        val settings = FakeSettings(enabledSettings())
        val actions = SessionDispatchingActions()
        val scheduler = FakeScheduler()
        val capture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) }
        val clock = FakeClock(1_010L)
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20)) },
        )
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = capture,
            features = listOf(feature),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
            elapsedRealtimeMs = { clock.now },
        )
        try {
            engine.start()
            scheduler.runNext()
            waitUntil { actions.receipts.size == 1 }
            assertEquals(DispatchReceipt.ACCEPTED, actions.receipts[0])

            bridge.reconnectService()
            capture.setFrame(1L, 2L, 1_020L)
            clock.now = 1_030L
            scheduler.runNext()
            waitUntil { actions.receipts.size == 2 }
            assertEquals(DispatchReceipt.NOT_ACCEPTED, actions.receipts[1])
            assertFalse("stale session must be inactive before rejection returns", actions.sessions[0].isActive())

            capture.setFrame(1L, 3L, 1_030L)
            clock.now = 1_040L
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
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val capture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) }
        val clock = FakeClock(1_010L)
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20)) },
        )
        val channel = MainInputChannel(bridge = bridge, batchIds = { nextBatch++ })
        val engine = TriggerEngine(
            settingsSource = FakeSettings(enabledSettings()),
            captureSource = capture,
            features = listOf(feature),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
            elapsedRealtimeMs = { clock.now },
        )
        try {
            engine.start()
            scheduler.runNext()
            assertEquals(1, actions.submissions.size)

            engine.onInputUnavailable()
            waitUntil { bridge.events.contains("cleanup:40") }
            assertEquals(
                listOf("open:REALTIME:40", "revoke:REALTIME:40", "cleanup:40"),
                bridge.events.toList(),
            )

            capture.setFrame(1L, 2L, 1_020L)
            clock.now = 1_030L
            scheduler.runNext()
            assertEquals(2, actions.submissions.size)
            assertTrue(bridge.events.contains("open:REALTIME:41"))
        } finally {
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `realtime submits no click when foreground permit is unavailable`() {
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20)) },
        )
        Harness(listOf(feature), nextBatch = { 45L }).use { harness ->
            harness.bridge.openRejection = "原神不在前台"
            harness.engine.start()
            harness.tickAt(1_010L)
            assertTrue(harness.actions.submissions.isEmpty())
            assertEquals(listOf("open:REALTIME:45"), harness.bridge.events.toList())
        }
    }

    @Test
    fun `in flight action loses dispatch permission immediately on settings or epoch change`() {
        val feature = ScriptedFeature("AutoSkip") { _, _ ->
            FeatureDecision.RequestAction(ClickAction(10, 20))
        }
        for (changeSettings in listOf(true, false)) {
            Harness(listOf(feature)).use { harness ->
                harness.actions.enqueueFuture(CompletableFuture())
                harness.engine.start()
                harness.tickAt(1_010L)
                val submitted = harness.actions.submissions.single().envelope
                // 模拟另一进程只能看到撤销信号，不能读取引擎或设置。
                val closed = CompletableFuture<Unit>()
                val source = requireNotNull(submitted.grant)
                source.revoked.thenRun { closed.complete(Unit) }
                val envelope = submitted.copy(
                    grant = RealtimeGrant(source.epoch, source.featureKey) { !closed.isDone },
                )
                val authority = CaptureLivenessCoordinator(
                    nowElapsedMs = { 1_010L },
                    scheduler = CaptureDeadlineScheduler { _, _ -> CaptureScheduledTask {} },
                    onStalled = {},
                )
                authority.onSessionStarted(harness.capture.session!!)
                assertTrue(authority.onFrame(harness.capture.lastFrame!!))
                assertTrue(authority.allowsRealtimeAction(envelope, 1_010L))
                if (changeSettings) {
                    harness.settingsSource.update(enabledSettings().copy(autoSkipEnabled = false))
                    harness.settingsSource.update(enabledSettings())
                } else {
                    TaskGate.enterExclusive(1_011L)
                    TaskGate.exitExclusive(1_012L)
                }
                assertFalse(authority.allowsRealtimeAction(envelope, 1_013L))
            }
        }
    }

    @Test
    fun `action guard rejects after settings or gate change even before controller dispatch`() {
        val actions = RecordingActions()
        val settings = FakeSettings(enabledSettings())
        val scheduler = FakeScheduler()
        val capture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) }
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20)) },
        )
        val channel = MainInputChannel(RecordingBridge(), batchIds = { 5L })
        val engine = TriggerEngine(
            settingsSource = settings,
            captureSource = capture,
            features = listOf(feature),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
            elapsedRealtimeMs = { 1_010L },
        )
        try {
            engine.start()
            scheduler.runNext()
            val first = actions.submissions.single()
            assertTrue(first.guard(first.envelope))

            settings.update(enabledSettings().copy(quickSkipDialogueEnabled = false))
            assertFalse(first.guard(first.envelope))
        } finally {
            engine.release()
            channel.close()
        }
    }

    @Test
    fun `action guard rejects when task gate epoch changes before dispatch`() {
        val actions = RecordingActions()
        val scheduler = FakeScheduler()
        val capture = FakeCapture().apply { setFrame(1L, 1L, 1_000L) }
        val feature = ScriptedFeature(
            key = "AutoSkip",
            priority = TriggerPriority.AUTO_SKIP,
            decide = { _, _ -> FeatureDecision.RequestAction(ClickAction(10, 20)) },
        )
        val channel = MainInputChannel(RecordingBridge(), batchIds = { 6L })
        val engine = TriggerEngine(
            settingsSource = FakeSettings(enabledSettings()),
            captureSource = capture,
            features = listOf(feature),
            actionController = actions,
            inputChannel = channel,
            scheduler = scheduler,
            elapsedRealtimeMs = { 1_010L },
        )
        try {
            engine.start()
            scheduler.runNext()
            val submission = actions.submissions.single()
            assertTrue(submission.guard(submission.envelope))

            TaskGate.enterExclusive(nowElapsedMs = 1_020L)
            assertFalse(submission.guard(submission.envelope))
        } finally {
            engine.release()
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

    companion object {
        private val nextBatchValue = AtomicInteger(100)

        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            assertTrue(OpenCvRuntime.ensureLoaded())
        }

        private fun enabledSettings() = TriggerSettings(
            screenShareEnabled = true,
            autoPickEnabled = false,
            autoSkipEnabled = true,
            quickSkipDialogueEnabled = true,
        )
    }
}
