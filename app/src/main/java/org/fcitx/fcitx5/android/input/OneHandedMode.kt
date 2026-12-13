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
