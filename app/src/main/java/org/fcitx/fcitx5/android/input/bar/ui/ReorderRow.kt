package org.fcitx.fcitx5.android.input.bar.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import kotlin.math.hypot

/**
 * Horizontal row of buttons. Long-press a button, then drag it sideways to change its position.
 * Each child must have a unique String tag; [onOrderChanged] receives the tags in the new order.
 */
@SuppressLint("ClickableViewAccessibility")
class ReorderRow(
    context: Context,
    private val onOrderChanged: (List<String>) -> Unit
) : LinearLayout(context) {

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressMs = 450L

    private var downX = 0f
    private var downY = 0f
    private var pressed: View? = null
    private var dragging: View? = null
    private var dragOriginCenter = 0f

    private val startDragRunnable = Runnable { startDrag() }

    init {
        orientation = HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
    }

    private fun childAt(x: Float, y: Float): View? {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.VISIBLE && x >= c.left && x <= c.right && y >= c.top && y <= c.bottom) return c
        }
        return null
    }

    private fun startDrag() {
        val v = pressed ?: return
        dragging = v
        dragOriginCenter = (v.left + v.right) / 2f
        parent?.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        v.bringToFront()
        v.animate().scaleX(1.3f).scaleY(1.3f).setDuration(120).start()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                pressed = childAt(ev.x, ev.y)
                removeCallbacks(startDragRunnable)
                if (pressed != null) postDelayed(startDragRunnable, longPressMs)
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging == null && hypot(ev.x - downX, ev.y - downY) > slop) {
                    removeCallbacks(startDragRunnable)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(startDragRunnable)
            }
        }
        return dragging != null
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val v = dragging ?: return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                v.translationX = ev.x - downX
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val center = dragOriginCenter + v.translationX
                var index = 0
                for (i in 0 until childCount) {
                    val c = getChildAt(i)
                    if (c === v) continue
                    if ((c.left + c.right) / 2f < center) index++
                }
                v.animate().cancel()
                v.scaleX = 1f
                v.scaleY = 1f
                v.translationX = 0f
                val lp = v.layoutParams
                removeView(v)
                addView(v, index.coerceIn(0, childCount), lp)
                dragging = null
                pressed = null
                onOrderChanged((0 until childCount).mapNotNull { getChildAt(it).tag as? String })
            }
        }
        return true
    }
}
