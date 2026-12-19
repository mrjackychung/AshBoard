package org.fcitx.fcitx5.android.input

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp
import kotlin.math.hypot

/** Gboard-style resize mode: drag the edges/corners to resize, the centre handle to move. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class ResizeOverlay(
    context: Context,
    theme: Theme,
    private val baseHeightPx: () -> Int,
    private val handwritingOn: () -> Boolean,
    private val onToggleHandwriting: () -> Unit,
    private val onSwapSide: () -> Unit,
    private val onMore: () -> Unit,
    private val onDone: () -> Unit
) : FrameLayout(context) {

    private enum class Region { NONE, LEFT, RIGHT, TOP, BOTTOM, TL, TR, BL, BR, MOVE }

    private val brown = 0xffb0722f.toInt()
    private val dark = 0xff9c4a00.toInt()
    private val chipColor = 0xffffdcc8.toInt()
    private val chipText = 0xff3a2a20.toInt()

    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
        color = brown
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(6f)
        strokeCap = Paint.Cap.ROUND
        color = dark
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(6f)
        strokeCap = Paint.Cap.ROUND
        color = brown
    }

    private var region = Region.NONE
    private var lastX = 0f
    private var lastY = 0f

    private fun chip(label: String, small: Boolean = false, action: () -> Unit) = TextView(context).apply {
        text = label
        textSize = if (small) 14f else 16f
        setTextColor(chipText)
        gravity = Gravity.CENTER
        if (small) setPadding(dp(14), dp(9), dp(14), dp(9)) else setPadding(dp(22), dp(11), dp(22), dp(11))
        background = GradientDrawable().apply {
            setColor(chipColor)
            cornerRadius = dp(40f)
        }
        isClickable = true
        setOnClickListener { action() }
    }

    private fun wrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private lateinit var handwritingChip: TextView

    private fun handwritingLabel() = if (handwritingOn()) "✎ 手写 开" else "✎ 手写 关"

    init {
        setWillNotDraw(false)
        setBackgroundColor((theme.keyboardColor and 0x00ffffff) or 0xB8000000.toInt())
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val extras = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        handwritingChip = chip(handwritingLabel(), small = true) {
            onToggleHandwriting()
            handwritingChip.text = handwritingLabel()
        }
        extras.addView(handwritingChip, wrap().apply { marginEnd = dp(8) })
        extras.addView(chip("⇄ 切换左右", small = true) { onSwapSide() }, wrap().apply { marginEnd = dp(8) })
        extras.addView(chip("⋯ 更多", small = true) { onMore() }, wrap())
        column.addView(extras, wrap().apply { bottomMargin = dp(10) })
        column.addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_open_with)
                setColorFilter(0xff201a17.toInt())
                setPadding(dp(14), dp(14), dp(14), dp(14))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xffeddcd2.toInt())
                }
            },
            LinearLayout.LayoutParams(dp(52), dp(52))
        )
        val bottom = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        bottom.addView(chip("↻ 重置") { OneHandedMode.reset() }, wrap().apply { marginEnd = dp(12) })
        bottom.addView(chip("✓ 完成") { onDone() }, wrap())
        column.addView(bottom, wrap().apply { topMargin = dp(10) })
        addView(column, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    fun refreshLabels() {
        handwritingChip.text = handwritingLabel()
    }

    override fun onDraw(c: Canvas) {
        val inset = dp(3f)
        val rad = dp(30f)
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawRoundRect(inset, inset, w - inset, h - inset, rad, rad, framePaint)
        val d = rad * 2
        c.drawArc(inset, inset, inset + d, inset + d, 180f, 90f, false, cornerPaint)
        c.drawArc(w - inset - d, inset, w - inset, inset + d, 270f, 90f, false, cornerPaint)
        c.drawArc(inset, h - inset - d, inset + d, h - inset, 90f, 90f, false, cornerPaint)
        c.drawArc(w - inset - d, h - inset - d, w - inset, h - inset, 0f, 90f, false, cornerPaint)
        val half = dp(28f)
        c.drawLine(w / 2 - half, inset, w / 2 + half, inset, barPaint)
        c.drawLine(w / 2 - half, h - inset, w / 2 + half, h - inset, barPaint)
        c.drawLine(inset, h / 2 - half, inset, h / 2 + half, barPaint)
        c.drawLine(w - inset, h / 2 - half, w - inset, h / 2 + half, barPaint)
    }

    private fun hit(x: Float, y: Float): Region {
        val s = dp(40f)
        val l = x < s
        val r = x > width - s
        val t = y < s
        val b = y > height - s
        return when {
            l && t -> Region.TL
            r && t -> Region.TR
            l && b -> Region.BL
            r && b -> Region.BR
            l -> Region.LEFT
            r -> Region.RIGHT
            t -> Region.TOP
            b -> Region.BOTTOM
            hypot(x - width / 2f, y - height / 2f) < dp(48f) -> Region.MOVE
            else -> Region.NONE
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                region = hit(ev.x, ev.y)
                lastX = ev.rawX
                lastY = ev.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - lastX
                val dy = ev.rawY - lastY
                lastX = ev.rawX
                lastY = ev.rawY
                if (region != Region.NONE) drag(region, dx, dy)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> region = Region.NONE
        }
        return true
    }

    private fun drag(reg: Region, dx: Float, dy: Float) {
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toFloat()
        val sh = dm.heightPixels.toFloat()
        val base = baseHeightPx().coerceAtLeast(1).toFloat()
        var l = OneHandedMode.left
        var r = OneHandedMode.right
        var lift = OneHandedMode.lift
        var hs = OneHandedMode.heightScale
        val dragLeft = reg == Region.LEFT || reg == Region.TL || reg == Region.BL
        val dragRight = reg == Region.RIGHT || reg == Region.TR || reg == Region.BR
        val dragTop = reg == Region.TOP || reg == Region.TL || reg == Region.TR
        val dragBottom = reg == Region.BOTTOM || reg == Region.BL || reg == Region.BR
        if (dragLeft) l += dx / sw
        if (dragRight) r -= dx / sw
        if (dragTop) hs -= dy / base
        if (dragBottom) {
            val liftPx = lift * sh
            val d = if (dy > 0) minOf(dy, liftPx) else dy
            lift = (liftPx - d) / sh
            hs += d / base
        }
        if (reg == Region.MOVE) {
            val shift = (dx / sw).coerceIn(-l, r)
            l += shift
            r -= shift
            lift -= dy / sh
        }
        OneHandedMode.set(l, r, lift, hs)
    }
}
