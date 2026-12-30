package com.bettergi.pocket.debug

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.MotionEvent
import android.widget.TextView
import com.bettergi.pocket.input.InputAccessibilityService

/** 仅 Debug 的真实输入回归界面，接收测试触控，避免向原神注入压力测试动作。 */
class GestureProbeActivity : Activity() {
    val activePointers = linkedSetOf<Int>()
    val errors = mutableListOf<String>()
    var tapDowns = 0
        private set
    var pointerDowns = 0
        private set
    var pointerUps = 0
        private set
    var cancelEvents = 0
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "输入回归测试（仅 Debug）"
            textSize = 24f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(20, 35, 45))
        })
    }

    private var focusWriter: ParcelFileDescriptor? = null

    fun enableProbe(game: String, withCaptureFrames: Boolean): Boolean {
        if (!hasWindowFocus()) return false
        val (reader, writer) = ParcelFileDescriptor.createPipe()
        focusWriter?.close()
        focusWriter = writer
        return reader.use { InputAccessibilityService.enableDebugForegroundForTest(it, game, withCaptureFrames) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) endProbe()
    }

    override fun onPause() {
        endProbe()
        super.onPause()
    }

    private fun endProbe() {
        focusWriter?.close() ?: return
        focusWriter = null
        InputAccessibilityService.disableDebugForegroundForTest()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val ids = (0 until event.pointerCount).map { event.getPointerId(it) }.toSet()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                pointerDowns += 1
                val id = event.getPointerId(event.actionIndex)
                if (event.actionMasked == MotionEvent.ACTION_DOWN && activePointers.isNotEmpty()) errors += "旧触点未释放即 DOWN"
                if (!activePointers.add(id) || ids != activePointers) errors += "DOWN 触点集合不一致"
                if (event.getX(event.actionIndex) in 850f..950f) tapDowns++
            }
            MotionEvent.ACTION_MOVE -> if (ids != activePointers) errors += "MOVE 触点集合不一致"
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                pointerUps += 1
                if (ids != activePointers) errors += "UP 触点集合不一致"
                activePointers.remove(event.getPointerId(event.actionIndex))
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelEvents += 1
                activePointers.clear()
            }
        }
        return true
    }
}
