package org.fcitx.fcitx5.android.input.handwriting

import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/** Single source of truth for the "keyboard handwriting" switch. */
object HandwritingState {
    @Volatile
    private var cached: Boolean? = null

    fun enabled(): Boolean {
        cached?.let { return it }
        val v = runCatching { AppPrefs.getInstance().internal.keyboardHandwriting.getValue() }
            .getOrDefault(true)
        cached = v
        return v
    }

    fun set(value: Boolean) {
        cached = value
        runCatching { AppPrefs.getInstance().internal.keyboardHandwriting.setValue(value) }
    }

    fun toggle(): Boolean {
        set(!enabled())
        return enabled()
    }
}
