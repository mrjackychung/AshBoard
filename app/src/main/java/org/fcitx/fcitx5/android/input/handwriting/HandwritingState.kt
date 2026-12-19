package org.fcitx.fcitx5.android.input.handwriting

import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/** What sliding a finger across the letter keys does: nothing, handwriting, or glide typing. */
object HandwritingState {
    const val OFF = 0
    const val HANDWRITING = 1
    const val GLIDE = 2

    @Volatile
    private var cached: Int? = null

    fun mode(): Int {
        cached?.let { return it }
        val p = runCatching { AppPrefs.getInstance().internal }.getOrNull()
        var m = runCatching { p?.slideMode?.getValue() ?: -1 }.getOrDefault(-1)
        if (m !in 0..2) {
            // migrate from the old on/off switch
            val old = runCatching { p?.keyboardHandwriting?.getValue() ?: true }.getOrDefault(true)
            m = if (old) HANDWRITING else OFF
        }
        cached = m
        return m
    }

    fun set(mode: Int) {
        cached = mode
        runCatching {
            val p = AppPrefs.getInstance().internal
            p.slideMode.setValue(mode)
            p.keyboardHandwriting.setValue(mode == HANDWRITING)
        }
    }

    /** glide -> handwriting -> off -> glide */
    fun cycle(): Int {
        val next = when (mode()) {
            GLIDE -> HANDWRITING
            HANDWRITING -> OFF
            else -> GLIDE
        }
        set(next)
        return next
    }

    /** true when handwriting specifically is active */
    fun enabled(): Boolean = mode() == HANDWRITING

    fun toggle(): Boolean {
        cycle()
        return enabled()
    }

    fun label(mode: Int): String = when (mode) {
        GLIDE -> "滑行输入"
        HANDWRITING -> "手写输入"
        else -> "滑动输入已关闭"
    }
}
