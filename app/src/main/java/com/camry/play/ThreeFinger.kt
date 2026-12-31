package com.camry.play

/** 认三指下滑：三根手指都按下后，一起往下移动超过 [travel] 像素。 */
class ThreeFinger(private val travel: Float) {
    private var startY = 0f
    private var armed = false

    /** 三根手指正按着，还没滑够。这时触摸不该再发给手机。 */
    val holding: Boolean get() = armed

    /** 投屏隐藏、失焦或取消手势时重置，避免残留半截三指状态。 */
    fun reset() {
        armed = false
        startY = 0f
    }

    /**
     * 每个触摸事件调一次。[action] 是 MotionEvent 的 actionMasked，[count] 是手指数，
     * [y] 是所有手指的平均纵坐标。认出手势时返回 true，只返回一次。
     */
    fun onTouch(action: Int, count: Int, y: Float): Boolean {
        when (action) {
            POINTER_DOWN -> {
                armed = count == 3
                startY = y
            }
            MOVE -> if (armed && count == 3 && y - startY >= travel) {
                armed = false
                return true
            }
            else -> armed = false
        }
        return false
    }

    companion object {
        const val MOVE = 2          // MotionEvent.ACTION_MOVE
        const val POINTER_DOWN = 5  // MotionEvent.ACTION_POINTER_DOWN
    }
}
