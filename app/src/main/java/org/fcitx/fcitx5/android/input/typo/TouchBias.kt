package org.fcitx.fcitx5.android.input.typo

import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/** Learns the user's systematic tap offset (px) relative to key centres. */
object TouchBias {
    var x = 0f
        private set
    var y = 0f
        private set

    private var loaded = false
    private var sinceSave = 0
    private const val ALPHA = 0.02f

    private fun load() {
        if (loaded) return
        loaded = true
        runCatching {
            val p = AppPrefs.getInstance().internal
            x = p.touchBiasX.getValue() / 100f
            y = p.touchBiasY.getValue() / 100f
        }
    }

    fun enabled(): Boolean = try {
        AppPrefs.getInstance().internal.learnTouchHabit.getValue()
    } catch (_: Throwable) {
        false
    }

    fun current(): Pair<Float, Float> {
        load()
        return Pair(x, y)
    }

    fun learn(dx: Float, dy: Float, maxPx: Float) {
        load()
        x = (x + ALPHA * (dx - x)).coerceIn(-maxPx, maxPx)
        y = (y + ALPHA * (dy - y)).coerceIn(-maxPx, maxPx)
        if (++sinceSave >= 25) save()
    }

    private fun save() {
        sinceSave = 0
        runCatching {
            val p = AppPrefs.getInstance().internal
            p.touchBiasX.setValue((x * 100).toInt())
            p.touchBiasY.setValue((y * 100).toInt())
        }
    }

    fun reset() {
        x = 0f
        y = 0f
        loaded = true
        save()
    }
}
