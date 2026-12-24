package org.fcitx.fcitx5.android.input.handwriting

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import org.fcitx.fcitx5.android.input.keyboard.KeyView
import org.fcitx.fcitx5.android.input.stroke.StrokeClassifier
import org.fcitx.fcitx5.android.input.typo.Tap
import org.fcitx.fcitx5.android.input.typo.TouchBias
import org.fcitx.fcitx5.android.input.typo.TypoAssist
import splitties.dimensions.dp
import kotlin.math.hypot

/**
 * Wraps the keyboard windows. When enabled, sliding a finger that starts on a letter key
 * switches to handwriting: the key press is cancelled, the strokes are drawn over the keyboard,
 * and after a short pause the strokes are recognized and shown as candidates.
 */
@SuppressLint("ViewConstructor")
class HandwritingFrame(
    context: Context,
    private val theme: Theme,
    private val recognizer: InkRecognizerHelper,
    private val slideMode: () -> Int,
    private val commit: (String) -> Unit,
    private val replace: (String, String) -> Unit,
    private val isChinese: () -> Boolean,
    private val sendLetters: (String) -> Unit,
    private val backspaceLetters: (Int) -> Unit,
    private val hasPinyinPreedit: () -> Boolean,
    private val onFilterStroke: (Char) -> Unit
) : FrameLayout(context) {

    private val strokes = mutableListOf<MutableList<InkPoint>>()
    private var current: MutableList<InkPoint>? = null
    private var writing = false
    private var recognized = false
    private var committed: String? = null
    private var downX = 0f
    private var downY = 0f
    private var downT = 0L
    private var downOnLetter = false
    private var downOnStrip = false
    private var lastUpAt = 0L
    private var dotsSinceStroke = 0
    private var gliding = false
    private var filterMode = false
    private var downLetter: Char? = null
    private var lastShortToast = 0L
    private var lastDebugToast = 0L

    private fun debugToast(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastDebugToast < 1200) return
        lastDebugToast = now
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
    private var filterSessionUntil = 0L

    private val slop = dp(20f)
    private val gapMs = 500L
    private val handler = Handler(Looper.getMainLooper())
    private val recognizeRunnable = Runnable { recognizeNow() }

    private val paint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(5f)
        isAntiAlias = true
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = theme.accentKeyBackgroundColor.toInt()
    }

    private val candidateRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val strip = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(theme.barColor.toInt())
        elevation = dp(4f)
        visibility = View.GONE
        addView(candidateRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }

    init {
        setWillNotDraw(false)
    }

    private var shifted = false
    private var shiftX = 0f
    private var shiftY = 0f
    private var tapKey: KeyView? = null
    private var tapDownX = 0f
    private var tapDownY = 0f
    private var tapMoved = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (slideMode() == HandwritingState.OFF && (writing || strokes.isNotEmpty() || strip.visibility == View.VISIBLE)) {
            writing = false
            clearAll()
        }
        val biasOn = TouchBias.enabled()
        if (!biasOn && !TypoAssist.enabled()) {
            shifted = false
            return super.dispatchTouchEvent(ev)
        }
        try {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tapKey = null
                    tapMoved = false
                    val b = if (biasOn) TouchBias.current() else Pair(0f, 0f)
                    shiftX = b.first
                    shiftY = b.second
                    val k = keyUnder(ev.x - shiftX, ev.y - shiftY)
                    if (k != null && k.def is KeyDef.Appearance.AltText) {
                        tapKey = k
                        tapDownX = ev.x
                        tapDownY = ev.y
                    }
                    shifted = tapKey != null && (shiftX != 0f || shiftY != 0f)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (tapKey != null && hypot(ev.x - tapDownX, ev.y - tapDownY) > slop) tapMoved = true
                }
                MotionEvent.ACTION_UP -> {
                    if (tapKey != null && !tapMoved && !writing) recordTap(biasOn)
                }
            }
        } catch (t: Throwable) {
            timber.log.Timber.w(t, "touch assist error")
        }
        if (!shifted) return super.dispatchTouchEvent(ev)
        val copy = MotionEvent.obtain(ev)
        copy.offsetLocation(-shiftX, -shiftY)
        val handled = super.dispatchTouchEvent(copy)
        copy.recycle()
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) shifted = false
        return handled
    }

    private fun recordTap(learn: Boolean) {
        val k = tapKey ?: return
        val def = k.def as? KeyDef.Appearance.AltText ?: return
        val letter = def.displayText.lowercase().singleOrNull() ?: return
        if (letter !in 'a'..'z' || k.width == 0 || k.height == 0) return
        val r = Rect(0, 0, k.width, k.height)
        offsetDescendantRectToMyCoords(k, r)
        val cx = (r.left + r.right) / 2f
        val cy = (r.top + r.bottom) / 2f
        val rawDx = tapDownX - cx
        val rawDy = tapDownY - cy
        // position after bias correction is the best estimate of intent
        val dx = (tapDownX - shiftX) - cx
        val dy = (tapDownY - shiftY) - cy
        if (TypoAssist.enabled()) {
            TypoAssist.recordTap(Tap(letter, dx / k.width, dy / k.height))
        }
        if (learn && kotlin.math.abs(rawDx) < k.width * 0.6f && kotlin.math.abs(rawDy) < k.height * 0.6f) {
            TouchBias.learn(rawDx, rawDy, dp(6f))
        }
    }

    /** the candidate strip is placed by the parent, over the top bar */
    val stripView: View get() = strip

    private fun keyUnder(x: Float, y: Float): KeyView? {
        fun find(v: View, px: Float, py: Float): KeyView? {
            if (v is KeyView) return v
            if (v !is ViewGroup) return null
            for (i in v.childCount - 1 downTo 0) {
                val c = v.getChildAt(i)
                if (c.visibility != View.VISIBLE) continue
                val cx = px + v.scrollX - c.left
                val cy = py + v.scrollY - c.top
                if (cx >= 0f && cx <= c.width && cy >= 0f && cy <= c.height) {
                    find(c, cx, cy)?.let { return it }
                }
            }
            return null
        }
        return find(this, x, y)
    }

    /** a following stroke of the same character starts close to what was already written */
    private fun nearStrokes(x: Float, y: Float): Boolean {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (s in strokes) for (p in s) {
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
        }
        val m = dp(70f)
        return x >= minX - m && x <= maxX + m && y >= minY - m && y <= maxY + m
    }

    private fun clearAll() {
        dotsSinceStroke = 0
        handler.removeCallbacks(recognizeRunnable)
        strokes.clear()
        current = null
        recognized = false
        committed = null
        candidateRow.removeAllViews()
        strip.visibility = View.GONE
        invalidate()
    }

    private fun beginStroke(x: Float, y: Float, t: Long) {
        val s = mutableListOf(InkPoint(x, y, t))
        strokes.add(s)
        current = s
    }

    private fun addPoint(x: Float, y: Float, t: Long) {
        current?.add(InkPoint(x, y, t))
    }

    private fun fail(t: Throwable) {
        ErrorReporter.init(context)
        ErrorReporter.report("handwriting frame", t)
        timber.log.Timber.e(t, "handwriting error")
        writing = false
        current = null
        showStatus("手写错误：${t.javaClass.simpleName}: ${t.message}")
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        return try {
            interceptImpl(ev)
        } catch (t: Throwable) {
            fail(t)
            false
        }
    }

    private fun interceptImpl(ev: MotionEvent): Boolean {
        val mode = slideMode()
        if (mode == HandwritingState.OFF) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                downT = ev.eventTime
                writing = false
                downOnLetter = false
                downOnStrip = false
                if (downOnStrip) return false
                if (recognized) clearAll()
                val dkey = keyUnder(ev.x, ev.y)
                downLetter = (dkey?.def as? KeyDef.Appearance.AltText)?.displayText
                    ?.lowercase()?.singleOrNull()?.takeIf { it in 'a'..'z' }
                if (mode == HandwritingState.HANDWRITING && dkey != null &&
                    ev.eventTime < filterSessionUntil && hasPinyinPreedit() && nearStrokes(ev.x, ev.y)
                ) {
                    // next stroke of the stroke filter, even a tiny dot
                    writing = true
                    filterMode = true
                    return true
                }
                val continuing = mode == HandwritingState.HANDWRITING && strokes.isNotEmpty() &&
                    (ev.eventTime - lastUpAt) < gapMs &&
                    dotsSinceStroke < 2 &&
                    nearStrokes(ev.x, ev.y)
                if (continuing) {
                    // next stroke of the same character, even a tiny dot
                    handler.removeCallbacks(recognizeRunnable)
                    writing = true
                    return true
                }
                downOnLetter = keyUnder(ev.x, ev.y)?.def is KeyDef.Appearance.AltText
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val filtering = mode == HandwritingState.HANDWRITING && hasPinyinPreedit()
                val threshold = when {
                    mode == HandwritingState.GLIDE -> dp(12f)
                    filtering -> dp(18f)
                    else -> slop
                }
                if (downOnLetter && !downOnStrip && !writing && ev.pointerCount == 1 &&
                    hypot(ev.x - downX, ev.y - downY) > threshold
                ) {
                    clearAll()
                    if (mode == HandwritingState.HANDWRITING) {
                        debugToast(if (filtering) "[诊断] 笔画筛选：已进入" else "[诊断] 普通手写：没有检测到拼音待选")
                    }
                    filterMode = filtering
                    gliding = mode == HandwritingState.GLIDE
                    beginStroke(downX, downY, downT)
                    addPoint(ev.x, ev.y, ev.eventTime)
                    writing = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        return try {
            touchImpl(ev)
        } catch (t: Throwable) {
            fail(t)
            true
        }
    }

    private fun touchImpl(ev: MotionEvent): Boolean {
        if (!writing || slideMode() == HandwritingState.OFF) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handler.removeCallbacks(recognizeRunnable)
                beginStroke(ev.x, ev.y, ev.eventTime)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until ev.historySize) {
                    addPoint(ev.getHistoricalX(i), ev.getHistoricalY(i), ev.getHistoricalEventTime(i))
                }
                addPoint(ev.x, ev.y, ev.eventTime)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                addPoint(ev.x, ev.y, ev.eventTime)
                if (gliding) {
                    current = null
                    writing = false
                    gliding = false
                    if (ev.actionMasked == MotionEvent.ACTION_UP) finishGlide() else clearAll()
                    invalidate()
                    return true
                }
                if (filterMode) {
                    finishFilterStroke(ev.eventTime, ev.actionMasked == MotionEvent.ACTION_UP)
                    return true
                }
                val stroke = current
                val isDot = stroke != null && stroke.size > 0 &&
                    hypot(stroke.last().x - stroke.first().x, stroke.last().y - stroke.first().y) < dp(10f)
                if (isDot) {
                    dotsSinceStroke++
                } else {
                    dotsSinceStroke = 0
                    lastUpAt = ev.eventTime
                }
                current = null
                writing = false
                handler.postDelayed(recognizeRunnable, gapMs)
                invalidate()
            }
        }
        return true
    }

    /** centres of all letter keys (a..z) in this frame's coordinates, plus average key size */
    private fun collectKeys(): FloatArray {
        val arr = FloatArray(54) { Float.NaN }
        var wSum = 0f
        var hSum = 0f
        var n = 0
        fun walk(v: View) {
            if (v is KeyView) {
                val d = v.def as? KeyDef.Appearance.AltText ?: return
                val ch = d.displayText.lowercase().singleOrNull() ?: return
                if (ch !in 'a'..'z' || v.width == 0 || v.height == 0) return
                val r = Rect(0, 0, v.width, v.height)
                offsetDescendantRectToMyCoords(v, r)
                arr[(ch - 'a') * 2] = (r.left + r.right) / 2f
                arr[(ch - 'a') * 2 + 1] = (r.top + r.bottom) / 2f
                wSum += v.width
                hSum += v.height
                n++
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (c.visibility == View.VISIBLE) walk(c)
                }
            }
        }
        walk(this)
        arr[52] = if (n > 0) wSum / n else 0f
        arr[53] = if (n > 0) hSum / n else 0f
        return arr
    }

    private fun finishFilterStroke(now: Long, ok: Boolean) {
        val stroke = current
        current = null
        writing = false
        filterMode = false
        val cls = if (ok && stroke != null && stroke.isNotEmpty()) {
            val minDp = runCatching {
                org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.strokeMinDp.getValue()
            }.getOrDefault(20).toFloat()
            StrokeClassifier.classify(stroke, dp(1f), minDp)
        } else {
            null
        }
        if (cls != null) {
            debugToast("[诊断] 识别为笔画 " + StrokeClassifier.symbol(cls))
            onFilterStroke(cls)
            filterSessionUntil = now + 500
        } else {
            // not a deliberate stroke after all: it was a (sloppy) key press, so type the letter
            filterSessionUntil = 0L
            if (ok && System.currentTimeMillis() - lastShortToast > 2500) {
                lastShortToast = System.currentTimeMillis()
                android.widget.Toast.makeText(context, "笔画太短，当作按键处理", android.widget.Toast.LENGTH_SHORT).show()
            }
            downLetter?.let { sendLetters(it.toString()) }
            strokes.clear()
        }
        invalidate()
        // let the finger see the stroke for a moment, then fade it
        handler.postDelayed({
            if (!writing) {
                strokes.clear()
                current = null
                invalidate()
            }
        }, 450)
    }

    private fun finishGlide() {
        val stroke = strokes.firstOrNull()
        if (stroke == null || stroke.size < 4) {
            clearAll()
            return
        }
        val pts = FloatArray(stroke.size * 2)
        for ((i, p) in stroke.withIndex()) {
            pts[2 * i] = p.x
            pts[2 * i + 1] = p.y
        }
        val keys = collectKeys()
        val chinese = isChinese()
        GlideEngine.decode(context, chinese, pts, keys, 6) { result, message ->
            post { handleGlide(chinese, result, message) }
        }
        // the trail fades right away; the result shows up as soon as it is decoded
        handler.postDelayed({
            if (!writing) {
                strokes.clear()
                current = null
                invalidate()
            }
        }, 150)
    }

    private fun handleGlide(chinese: Boolean, result: GlideEngine.Result?, message: String?) {
        if (result == null || result.letters.isEmpty()) {
            recognized = true
            showStatus(message ?: "没有匹配的词")
            return
        }
        val best = result.letters[0]
        if (result.chinese) {
            // feed the letters to the pinyin engine; its own candidate bar takes over
            sendLetters(best)
            GlideHistory.recordChinese(best)
            val alts = result.altWords
            handler.postDelayed({ TypoAssist.setExtra(alts) }, 150)
            committed = null
            recognized = false
            candidateRow.removeAllViews()
            strip.visibility = View.GONE
        } else {
            val text = "$best "
            committed = text
            commit(text)
            GlideHistory.recordEnglish(text)
            recognized = true
            showCandidates(result.letters) { index, word ->
                val prev = committed
                if (index != 0 && prev != null) {
                    replace(prev, "$word ")
                    GlideHistory.recordEnglish("$word ")
                }
                clearAll()
            }
        }
    }

    private fun showStatus(message: String) {
        candidateRow.removeAllViews()
        candidateRow.addView(
            TextView(context).apply {
                text = message
                textSize = 15f
                setTextColor(theme.keyTextColor.toInt())
                setPadding(dp(16), 0, dp(16), 0)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
        )
        strip.visibility = View.VISIBLE
    }

    private fun showCandidates(list: List<String>, onPick: (Int, String) -> Unit) {
        candidateRow.removeAllViews()
        for ((index, c) in list.take(12).withIndex()) {
            candidateRow.addView(
                TextView(context).apply {
                    text = c
                    textSize = 24f
                    gravity = Gravity.CENTER
                    if (index == 0) {
                        // already committed automatically
                        setTextColor(theme.accentKeyTextColor.toInt())
                        setBackgroundColor(theme.accentKeyBackgroundColor.toInt())
                    } else {
                        setTextColor(theme.keyTextColor.toInt())
                    }
                    setPadding(dp(14), 0, dp(14), 0)
                    isClickable = true
                    setOnClickListener { onPick(index, c) }
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
            )
        }
        strip.scrollTo(0, 0)
        strip.visibility = View.VISIBLE
    }

    private fun recognizeNow() {
        try {
            recognizeImpl()
        } catch (t: Throwable) {
            fail(t)
        }
    }

    private fun recognizeImpl() {
        if (strokes.isEmpty()) return
        if (slideMode() != HandwritingState.HANDWRITING) {
            clearAll()
            return
        }
        recognized = true
        val snapshot = strokes.map { it.toList() }
        recognizer.recognize(snapshot) { candidates, message ->
            post {
                if (!recognized) return@post
                if (candidates != null && candidates.isNotEmpty()) {
                    if (committed == null) {
                        // the first candidate is assumed correct unless the user picks another
                        committed = candidates[0]
                        commit(candidates[0])
                    }
                    showCandidates(candidates) { index, text ->
                        val prev = committed
                        if (index != 0 && prev != null) {
                            replace(prev, text)
                        }
                        clearAll()
                    }
                } else {
                    showStatus(message ?: "没有识别出来")
                }
            }
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        for (s in strokes) {
            if (s.isEmpty()) continue
            val path = Path()
            path.moveTo(s[0].x, s[0].y)
            if (s.size == 1) path.lineTo(s[0].x + 0.1f, s[0].y + 0.1f)
            for (i in 1 until s.size) path.lineTo(s[i].x, s[i].y)
            canvas.drawPath(path, paint)
        }
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(recognizeRunnable)
        super.onDetachedFromWindow()
    }
}
