package com.bettergi.pocket.pathing.executor

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.pathing.PathingTestData
import com.bettergi.pocket.pathing.model.RouteAbortException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.util.concurrent.CancellationException

class PathingRuntimeTest {
    @Test
    fun `next frame skips anything that is not newer`() {
        val first = frame(1)
        val same = frame(1)
        val second = frame(2)
        val source = object : PathingFrameSource {
            private val queued = ArrayDeque(listOf(first, same, second))
            override fun isCapturing() = true
            override fun acquireNewer(afterSequence: Long, timeoutMs: Long): CapturedBgrFrame? {
                val next = queued.removeFirstOrNull() ?: return null
                return if (next.sequence > afterSequence) next else {
                    next.bgr.release()
                    null
                }
            }
        }
        val runtime = PathingRuntime(source, sleep = {}, nanoTime = { 0L })
        val got = runtime.nextFrame(0)
        assertEquals(1L, got!!.sequence)
        got.bgr.release()
        assertNull(runtime.nextFrame(0))
        val later = runtime.nextFrame(0)
        assertEquals(2L, later!!.sequence)
        later.bgr.release()
    }

    @Test
    fun `delay waits the requested time and cancel aborts it`() {
        var now = 0L
        val slept = ArrayList<Long>()
        val runtime = PathingRuntime(
            frames = idleFrames(),
            sleep = { ms ->
                slept += ms
                now += ms * 1_000_000L
            },
            nanoTime = { now },
        )
        runtime.delay(120)
        assertEquals(120L, slept.sum())

        runtime.cancel()
        assertThrows(CancellationException::class.java) {
            runtime.delay(50)
        }
    }

    @Test
    fun `new capture session resets the frame sequence baseline`() {
        val calls = ArrayList<Triple<Long?, Long, Long>>()
        val first = frame(5, sessionId = 10L)
        val second = frame(1, sessionId = 11L)
        val source = object : PathingFrameSource {
            private val queued = ArrayDeque(listOf(first, second))
            override fun isCapturing() = true
            override fun acquireNewer(afterSequence: Long, timeoutMs: Long): CapturedBgrFrame? =
                error("runtime must pass capture session identity")
            override fun acquireNewer(
                afterSessionId: Long?,
                afterSequence: Long,
                timeoutMs: Long,
            ): CapturedBgrFrame? {
                calls += Triple(afterSessionId, afterSequence, timeoutMs)
                return queued.removeFirstOrNull()
            }
        }
        val runtime = PathingRuntime(source, sleep = {}, nanoTime = { 0L })

        val old = runtime.nextFrame(100)!!
        assertEquals(10L, old.sessionId)
        assertEquals(5L, old.sequence)
        old.bgr.release()

        val fresh = runtime.nextFrame(100)!!
        assertEquals(11L, fresh.sessionId)
        assertEquals(1L, fresh.sequence)
        fresh.bgr.release()
        assertEquals(Triple(10L, 5L, 100L), calls[1])
        assertFalse(calls[1].first == null)
    }

    @Test
    fun `same session frames abort on capture session change`() {
        val queued = ArrayDeque(listOf(frame(1, sessionId = 7L), frame(2, sessionId = 8L)))
        val runtime = PathingRuntime(queuedFrames(queued), sleep = {}, nanoTime = { 0L })
        val first = runtime.nextFrameInSession(100)!!
        assertEquals(7L, first.sessionId)
        first.bgr.release()
        assertThrows(RouteAbortException::class.java) { runtime.nextFrameInSession(100) }
    }

    @Test
    fun `same session frames ignore non-advancing or missing frames`() {
        val queued = ArrayDeque(listOf(frame(5, sessionId = 7L), frame(5, sessionId = 7L)))
        val runtime = PathingRuntime(queuedFrames(queued), sleep = {}, nanoTime = { 0L })
        val first = runtime.nextFrameInSession(100)!!
        first.bgr.release()
        assertNull(runtime.nextFrameInSession(100))
        assertNull(runtime.nextFrameInSession(100))
    }

    private fun queuedFrames(queued: ArrayDeque<CapturedBgrFrame>) = object : PathingFrameSource {
        override fun isCapturing() = true
        override fun acquireNewer(afterSequence: Long, timeoutMs: Long): CapturedBgrFrame? =
            queued.removeFirstOrNull()
    }

    private fun idleFrames() = object : PathingFrameSource {
        override fun isCapturing() = false
        override fun acquireNewer(afterSequence: Long, timeoutMs: Long) = null
    }

    private fun frame(sequence: Long, sessionId: Long = 0L): CapturedBgrFrame {
        return CapturedBgrFrame(1, 1, Mat(1, 1, CvType.CV_8UC3), sequence, sessionId = sessionId)
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            PathingTestData.ensureOpenCv()
        }
    }
}
