package com.bettergi.pocket.pathing.input

import com.bettergi.pocket.input.DispatchReceipt
import com.bettergi.pocket.input.GadgetTap

/**
 * 地图追踪发到无障碍进程的触控指令。坐标都是原生屏幕像素。
 * 持续触点与瞬时触点由 [com.bettergi.pocket.input.GestureComposer] 合并派发。
 */
interface TouchClient {
    fun padHold(x: Int, y: Int): Boolean
    fun padRelease(): Boolean
    fun buttonDown(id: String, x: Int, y: Int): Boolean
    fun buttonUp(id: String): Boolean
    fun tap(x: Int, y: Int, durationMs: Long): Boolean
    val permitActive: Boolean get() = true
    /** 旧接口的布尔结果无法证明系统是否已受理。 */
    fun tapReceipt(x: Int, y: Int, durationMs: Long, gadget: GadgetTap? = null): DispatchReceipt {
        tap(x, y, durationMs)
        return DispatchReceipt.UNKNOWN
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean
    /** 同步双指缩放，span 是两指间距；不支持的客户端明确返回失败。 */
    fun pinch(centerX: Int, centerY: Int, startSpan: Int, endSpan: Int, durationMs: Long): Boolean = false
    fun dragBegin(x: Int, y: Int): Boolean
    fun dragStep(x: Int, y: Int, durationMs: Long): Boolean
    fun dragEnd(): Boolean
    fun releaseAll(): Boolean
    /** 工作线程调用：等待实际抬手完成；同步客户端可沿用 releaseAll。 */
    fun releaseAllAndWait(timeoutMs: Long = 3000L): Boolean = releaseAll()
    /** 让行前撤销当前动作许可、丢弃排队动作并确认触点已释放。 */
    fun revokePermitAndRelease(timeoutMs: Long = 3000L): Boolean = releaseAllAndWait(timeoutMs)
    /** 为让行后的对话或路线动作重新取得许可。单许可客户端返回 false。 */
    fun reopenPermit(deadlineElapsedMs: Long? = null): Boolean = true
}
