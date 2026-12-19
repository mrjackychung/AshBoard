package org.fcitx.fcitx5.android.input

import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.roundToInt

/**
 * Keyboard placement state: free space on the left/right (fraction of screen width),
 * how far the keyboard is lifted from the bottom (fraction of screen height) and a height scale.
 * "One-handed mode" simply means one side has a large free area.
 */
object OneHandedMode {
    const val OFF = 0
    const val LEFT = 1   // keyboard on the left, free space on the right
    const val RIGHT = 2  // keyboard on the right, free space on the left

    const val MAX_SIDE_TOTAL = 0.40f
    const val MIN_HEIGHT = 0.7f
    const val MAX_HEIGHT = 1.4f
    const val MAX_LIFT = 0.15f
    private const val ENTER_MARGIN = 0.18f

    fun interface Listener {
        fun onChange()
    }

    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile
    var onResizeRequest: (() -> Unit)? = null

    private val prefs get() = AppPrefs.getInstance().internal

    val left: Float get() = prefs.kbLeft.getValue() / 1000f
    val right: Float get() = prefs.kbRight.getValue() / 1000f
    val lift: Float get() = prefs.kbLift.getValue() / 1000f
    val heightScale: Float get() = prefs.kbHeight.getValue() / 100f

    val mode: Int
        get() {
            val l = left
            val r = right
            return when {
                maxOf(l, r) < 0.10f -> OFF
                l > r -> RIGHT
                else -> LEFT
            }
        }

    fun set(left: Float, right: Float, lift: Float, heightScale: Float) {
        var l = left.coerceAtLeast(0f)
        var r = right.coerceAtLeast(0f)
        val total = l + r
        if (total > MAX_SIDE_TOTAL) {
            val k = MAX_SIDE_TOTAL / total
            l *= k
            r *= k
        }
        prefs.kbLeft.setValue((l * 1000).roundToInt())
        prefs.kbRight.setValue((r * 1000).roundToInt())
        prefs.kbLift.setValue((lift.coerceIn(0f, MAX_LIFT) * 1000).roundToInt())
        prefs.kbHeight.setValue((heightScale.coerceIn(MIN_HEIGHT, MAX_HEIGHT) * 100).roundToInt())
        listeners.forEach { it.onChange() }
    }

    fun enter() {
        if (prefs.oneHandedSide.getValue() == LEFT) {
            set(0f, ENTER_MARGIN, lift, heightScale)
        } else {
            set(ENTER_MARGIN, 0f, lift, heightScale)
        }
    }

    fun exit() = set(0f, 0f, lift, heightScale)

    fun swapSide() {
        set(right, left, lift, heightScale)
        prefs.oneHandedSide.setValue(if (mode == LEFT) LEFT else RIGHT)
    }

    fun reset() = set(0f, 0f, 0f, 1f)

    fun requestResize() {
        onResizeRequest?.invoke()
    }

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }
}
