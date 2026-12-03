package com.kingzcheung.xime.service

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * 轻量键盘根容器（取代原 VoiceKeyboardContainer，移除语音长按手势追踪）。
 */
internal class KeyboardContainer(
    context: Context,
    private val acceptTouchDown: (Long) -> Boolean = { true },
    private val allowPreviewTouch: (MotionEvent) -> Boolean = { true },
    private val onTouchCancel: () -> Unit = {},
) : FrameLayout(context) {

    private var edgeExclusion: KeyboardEdgeExclusion? = null
    private var currentHeightPx: Int = -1

    fun updateHeight(heightDp: Int) {
        val targetPx = (heightDp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        if (targetPx == currentHeightPx && layoutParams?.height == targetPx) return
        currentHeightPx = targetPx
        val lp = layoutParams
        if (lp == null) {
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, targetPx)
        } else {
            lp.height = targetPx
            layoutParams = lp
        }
        requestLayout()
    }

    fun setEdgeExclusion(spec: KeyboardEdgeExclusion?) {
        if (edgeExclusion == spec) return
        edgeExclusion = spec
        applyEdgeExclusion()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) applyEdgeExclusion()
    }

    private fun applyEdgeExclusion() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val bands = keyboardEdgeExclusionBands(width, height, edgeExclusion, resources.displayMetrics.density)
        systemGestureExclusionRects = bands.map { Rect(it.left, it.top, it.right, it.bottom) }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!allowPreviewTouch(ev) || !acceptTouchDown(ev.downTime)) return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            onTouchCancel()
        }
        return super.dispatchTouchEvent(ev)
    }
}
