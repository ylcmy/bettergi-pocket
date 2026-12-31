package com.bettergi.pocket.pathing.executor

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.pathing.vision.MotionStatus
import com.bettergi.pocket.pathing.vision.PathingVision

/** 确认地面：连续的新画面都有地面证据才成立；任一画面不是地面或证据不足时立即失效。 */
internal class GroundConfirmation {
    private var session: Long? = null
    private var sequence = 0L
    private var previousGround = false

    fun invalidate() {
        previousGround = false
    }

    fun observe(frame: CapturedBgrFrame, vision: PathingVision): Boolean {
        if (frame.sessionId != session) {
            session = frame.sessionId
            sequence = 0L
            invalidate()
        }
        if (frame.sequence <= sequence) return false
        sequence = frame.sequence
        val ground = vision.motionAvailable && vision.motionStatus(frame.bgr) == MotionStatus.Ground
        val confirmed = previousGround && ground
        previousGround = ground
        return confirmed
    }
}
