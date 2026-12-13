package org.fcitx.fcitx5.android.input

import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import java.util.concurrent.CopyOnWriteArraySet

object OneHandedMode {
    const val OFF = 0
    const val LEFT = 1
    const val RIGHT = 2

    fun interface Listener {
        fun onChange()
    }

    private val listeners = CopyOnWriteArraySet<Listener>()

    private val prefs get() = AppPrefs.getInstance().internal

    val mode: Int
        get() = prefs.oneHandedMode.getValue()

    private fun update(value: Int) {
        prefs.oneHandedMode.setValue(value)
        listeners.forEach { it.onChange() }
    }

    fun enter() {
        update(if (prefs.oneHandedSide.getValue() == LEFT) LEFT else RIGHT)
    }

    fun exit() = update(OFF)

    const val MIN_SCALE = 60
    const val MAX_SCALE = 90

    /** keyboard width in percent of screen width while in one-handed mode */
    val scale: Int
        get() = prefs.oneHandedScale.getValue().coerceIn(MIN_SCALE, MAX_SCALE)

    fun grow() = setScale(scale + 4)

    fun shrink() = setScale(scale - 4)

    private fun setScale(v: Int) {
        prefs.oneHandedScale.setValue(v.coerceIn(MIN_SCALE, MAX_SCALE))
        listeners.forEach { it.onChange() }
    }

    fun swapSide() {
        val next = if (mode == LEFT) RIGHT else LEFT
        prefs.oneHandedSide.setValue(next)
        update(next)
    }

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }
}
