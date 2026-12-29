package com.bettergi.pocket.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TouchSafetyStateTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `fallback lock from main process is visible to already attached accessibility state`() {
        val file = temp.newFile("input_touch_safety.state")
        file.delete()
        val accessibility = TouchSafetyState().apply { attachFile(file) }
        val main = TouchSafetyState().apply { attachFile(file) }
        assertFalse(accessibility.snapshot().manualRecoveryRequired)

        assertTrue(main.forceRecovery("桥接超时，无法确认触点释放"))

        val seen = accessibility.snapshot()
        assertTrue(seen.manualRecoveryRequired)
        assertFalse(seen.releaseConfirmed)
        assertEquals("桥接超时，无法确认触点释放", seen.reason)
    }

    @Test
    fun `lock survives service recreation and explicit recovery advances shared epoch`() {
        val file = temp.newFile("input_touch_safety.state")
        file.delete()
        val longLived = TouchSafetyState().apply { attachFile(file) }
        val mainFallback = TouchSafetyState().apply { attachFile(file) }
        assertTrue(mainFallback.forceRecovery("抬手结果未知"))

        val recreated = TouchSafetyState().apply { attachFile(file) }
        assertTrue(recreated.snapshot().manualRecoveryRequired)
        assertEquals("抬手结果未知", recreated.snapshot().reason)
        assertEquals(0L, recreated.currentEpoch())
        assertEquals(1L, recreated.recover(0L))

        assertFalse("already attached peer must observe recovery", longLived.snapshot().manualRecoveryRequired)
        assertEquals(1L, longLived.currentEpoch())
        assertNull("stale epoch cannot clear the recovered state", longLived.recover(0L))
        assertNotNull(recreated.snapshot())
        assertFalse(recreated.snapshot().manualRecoveryRequired)
        assertTrue(recreated.snapshot().releaseConfirmed)
    }

    @Test
    fun `late release confirmation updates shared state without clearing manual lock`() {
        val file = temp.newFile("input_touch_safety.state")
        file.delete()
        val accessibility = TouchSafetyState().apply { attachFile(file) }
        val mainFallback = TouchSafetyState().apply { attachFile(file) }
        assertTrue(mainFallback.forceRecovery("等待抬手超时"))

        accessibility.recordRelease(0L, true)

        val seen = TouchSafetyState().apply { attachFile(file) }.snapshot()
        assertTrue(seen.manualRecoveryRequired)
        assertTrue(seen.releaseConfirmed)
        assertEquals("等待抬手超时", seen.reason)
    }
}
