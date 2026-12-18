package org.fcitx.fcitx5.android.input.typo

import kotlin.math.exp

/** One finger tap on a letter key; dx/dy are offsets from the key centre in key widths/heights. */
class Tap(val letter: Char, val dx: Float, val dy: Float)

/** Approximate QWERTY geometry in "key units", used as a touch model. */
object KeyGeometry {
    private val rows = arrayOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    private val rowOffset = floatArrayOf(0f, 0.5f, 1.5f)

    val position: Map<Char, Pair<Float, Float>> = buildMap {
        rows.forEachIndexed { r, s ->
            s.forEachIndexed { c, ch -> put(ch, Pair(c + rowOffset[r], r.toFloat())) }
        }
    }

    private const val SIGMA = 0.5f

    /** Probability (unnormalised) that the user meant each letter, given the tap. */
    fun likelihoods(tap: Tap): Map<Char, Float> {
        val (px, py) = position[tap.letter] ?: return emptyMap()
        val tx = px + tap.dx
        val ty = py + tap.dy
        val out = HashMap<Char, Float>()
        for ((ch, p) in position) {
            val ddx = tx - p.first
            val ddy = ty - p.second
            val d2 = ddx * ddx + ddy * ddy
            out[ch] = exp(-d2 / (2 * SIGMA * SIGMA))
        }
        return out
    }
}
