package org.fcitx.fcitx5.android.input.stroke

import org.fcitx.fcitx5.android.input.handwriting.InkPoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/** Turns a drawn stroke into one of the five basic stroke classes h / s / p / n / z. */
object StrokeClassifier {
    /** returns null when the movement is too small/uncertain to count as a deliberate stroke */
    fun classify(pts: List<InkPoint>, dp: Float, minLenDp: Float = 24f): Char? {
        if (pts.size < 2) return null
        var len = 0f
        for (i in 1 until pts.size) len += hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
        if (len < dp * minLenDp) return null
        val a = pts.first()
        val c = pts.last()
        val cx = c.x - a.x
        val cy = c.y - a.y
        val chord = hypot(cx, cy)
        if (chord < dp * 6f) return 'z' // a loop or hook that comes back
        // farthest point from the chord = candidate corner
        var maxD = 0f
        var peak = 0
        for (i in pts.indices) {
            val d = abs((pts[i].x - a.x) * cy - (pts[i].y - a.y) * cx) / chord
            if (d > maxD) {
                maxD = d
                peak = i
            }
        }
        val b = pts[peak]
        val ab = hypot(b.x - a.x, b.y - a.y)
        val bc = hypot(c.x - b.x, c.y - b.y)
        val a1 = atan2(b.y - a.y, b.x - a.x)
        val a2 = atan2(c.y - b.y, c.x - b.x)
        var turn = abs(a2 - a1).toDouble()
        if (turn > PI) turn = 2 * PI - turn
        val turnDeg = Math.toDegrees(turn)
        if (maxD > 0.12f * len && turnDeg > 50.0 && ab > 0.12f * len && bc > dp * 8f) return 'z'
        val theta = Math.toDegrees(atan2(cy, cx).toDouble())
        return when {
            theta >= -90.0 && theta <= 25.0 -> 'h'
            theta > 25.0 && theta < 62.0 -> 'n'
            theta in 62.0..112.0 -> 's'
            else -> 'p'
        }
    }

    fun symbol(c: Char): String = when (c) {
        'h' -> "一"
        's' -> "丨"
        'p' -> "丿"
        'n' -> "丶"
        else -> "乙"
    }
}
