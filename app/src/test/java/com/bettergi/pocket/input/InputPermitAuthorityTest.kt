package com.bettergi.pocket.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputPermitAuthorityTest {
    @Test
    fun `permit is bound to current connection batch and task`() {
        val authority = InputPermitAuthority(newConnectionId = { "conn-1" })
        assertEquals("conn-1", authority.connect())

        val permit = authority.open(InputTask.REALTIME, 10L).permit
        assertNotNull(permit)
        assertEquals("conn-1", permit!!.connectionId)
        assertEquals(10L, permit.batchId)
        assertEquals(InputTask.REALTIME, permit.task)
        assertTrue(authority.validate(permit))
        assertFalse(authority.validate(permit.copy(task = InputTask.PATHING)))

        assertNull("同一批次不能换任务后共用清理权限", authority.open(InputTask.DEBUG, 10L).permit)
        assertTrue(authority.validate(permit))

        val replacement = authority.open(InputTask.PATHING, 11L).permit
        assertNotNull(replacement)
        assertNotEquals(permit, replacement)
        assertFalse("old batch cannot dispatch after task switch", authority.validate(permit))
        assertTrue(authority.validate(replacement!!))

        assertTrue(authority.revoke(replacement))
        assertFalse(authority.validate(replacement))
        assertFalse("late revoke must not touch a newer batch", authority.revoke(replacement))
    }

    @Test
    fun `disconnect and reconnect invalidate old permits`() {
        val ids = ArrayDeque(listOf("conn-1", "conn-2"))
        val authority = InputPermitAuthority(newConnectionId = { ids.removeFirst() })
        val firstConnection = authority.connect()
        val permit = authority.open(InputTask.REALTIME, 1L).permit!!

        authority.disconnect(firstConnection)
        assertFalse(authority.validate(permit))
        assertTrue("cleanup for old connection is ignored", !authority.allowsCleanup(firstConnection))

        assertEquals("conn-2", authority.connect())
        assertFalse(authority.validate(permit))
        val reopened = authority.open(InputTask.REALTIME, 1L).permit
        assertFalse("revoked batch cannot be revived on reconnect", reopened != null)
    }

    @Test
    fun `dispatch receipt distinguishes accepted rejected and unknown`() {
        var recoveryReason: String? = null
        val authority = InputPermitAuthority(
            newConnectionId = { "conn-1" },
            onUnknown = { recoveryReason = it },
        )
        authority.connect()
        val permit = authority.open(InputTask.REALTIME, 5L).permit!!

        var invoked = 0
        val accepted = authority.dispatch(permit) { invoked += 1; true }
        assertEquals(DispatchReceipt.ACCEPTED, accepted.receipt)
        assertTrue(accepted.reachedSystem)
        assertTrue(authority.validate(permit))

        val rejected = authority.dispatch(permit) { invoked += 1; false }
        assertEquals(DispatchReceipt.NOT_ACCEPTED, rejected.receipt)
        assertTrue(rejected.reachedSystem)
        assertEquals(2, invoked)
        assertTrue("pre-dispatch rejection does not invalidate the permit", authority.validate(permit))

        val unknown = authority.dispatch(permit) { invoked += 1; error("bridge dropped") }
        assertEquals(DispatchReceipt.UNKNOWN, unknown.receipt)
        assertTrue(unknown.reachedSystem)
        assertEquals("派发结果未知", recoveryReason)
        assertFalse("unknown outcome revokes the permit", authority.validate(permit))

        val afterUnknown = authority.dispatch(permit) { invoked += 1; true }
        assertEquals(DispatchReceipt.NOT_ACCEPTED, afterUnknown.receipt)
        assertFalse(afterUnknown.reachedSystem)
        assertEquals("revoked permit never reaches dispatch", 3, invoked)
    }

    @Test
    fun `unknown report from caller revokes current permit and locks input`() {
        var recoveryReason: String? = null
        val authority = InputPermitAuthority(
            newConnectionId = { "conn-1" },
            onUnknown = { recoveryReason = it },
        )
        authority.connect()
        val permit = authority.open(InputTask.PATHING, 9L).permit!!

        authority.reportUnknown(permit, "桥接超时")

        assertEquals("桥接超时", recoveryReason)
        assertFalse(authority.validate(permit))
        assertTrue(authority.allowsCleanup(permit.connectionId))
        assertFalse(authority.open(InputTask.PATHING, 9L).permit != null)
    }

    @Test
    fun `permit binds one exact package and every validation rechecks that binding`() {
        var packageAllowed = true
        val authority = InputPermitAuthority(
            newConnectionId = { "conn-1" },
            permitAllowed = { permit ->
                packageAllowed && permit.packageName == "com.miHoYo.Yuanshen"
            },
        )
        authority.connect()

        val permit = authority.open(
            InputTask.PATHING,
            21L,
            packageName = "com.miHoYo.Yuanshen",
        ).permit
        assertNotNull(permit)
        assertEquals("com.miHoYo.Yuanshen", permit!!.packageName)
        assertTrue(authority.validate(permit))
        assertFalse(
            "changing the package in the permit must invalidate it",
            authority.validate(permit.copy(packageName = "com.miHoYo.GenshinImpact")),
        )

        packageAllowed = false
        assertFalse(authority.validate(permit))
        assertFalse(authority.open(InputTask.REALTIME, 22L, "com.miHoYo.GenshinImpact").permit != null)
        assertFalse(
            "reopening the same batch must recheck the package gate",
            authority.open(InputTask.PATHING, 21L, "com.miHoYo.Yuanshen").permit != null,
        )
        assertFalse(authority.dispatch(permit) { true }.reachedSystem)
    }

    @Test
    fun `gadget budget lift is not a tap and restore rechecks time after the final guard`() {
        val authority = InputPermitAuthority()
        authority.connect()
        val permit = authority.open(InputTask.PATHING, 1L).permit!!
        val gadget = GadgetTap(500)
        var now = 500L
        val lift = authority.dispatch(permit, gadget, { now }, { true }, budgetLift = true) { true }
        assertEquals(DispatchReceipt.ACCEPTED, lift.receipt)
        assertEquals(null, gadget.dispatchedAtMs)

        val restore = authority.dispatch(permit, gadget, { now }, { now++; true }) { error("expired tap") }
        assertEquals(DispatchReceipt.NOT_ACCEPTED, restore.receipt)
        assertFalse(restore.reachedSystem)
        assertEquals(null, gadget.dispatchedAtMs)
    }

    @Test
    fun `failed final precondition rejects without reaching system or revoking permit`() {
        val authority = InputPermitAuthority(newConnectionId = { "conn-1" })
        authority.connect()
        val permit = authority.open(InputTask.REALTIME, 12L).permit!!

        var invoked = 0
        val rejected = authority.dispatch(permit, precondition = { false }) {
            invoked += 1
            true
        }
        assertEquals(DispatchReceipt.NOT_ACCEPTED, rejected.receipt)
        assertFalse(rejected.reachedSystem)
        assertEquals(0, invoked)
        assertTrue("pre-dispatch guard rejection leaves permit usable for a later frame", authority.validate(permit))

        val accepted = authority.dispatch(permit, precondition = { true }) {
            invoked += 1
            true
        }
        assertEquals(DispatchReceipt.ACCEPTED, accepted.receipt)
        assertEquals(1, invoked)
    }
}
