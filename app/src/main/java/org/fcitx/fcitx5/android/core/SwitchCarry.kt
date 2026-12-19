package org.fcitx.fcitx5.android.core

/**
 * When the input method is switched with letters still pending, the old engine commits them as
 * plain text and we replay them into the new engine. This lets the service drop that duplicate commit.
 */
object SwitchCarry {
    @Volatile
    private var letters: String? = null

    @Volatile
    private var at = 0L

    fun arm(value: String) {
        letters = value.ifEmpty { null }
        at = System.currentTimeMillis()
    }

    /** true if this commit is the leftover of the letters being carried over */
    fun shouldDrop(text: String): Boolean {
        val l = letters ?: return false
        if (System.currentTimeMillis() - at > 1500) {
            letters = null
            return false
        }
        if (text.trim().equals(l, ignoreCase = true)) {
            letters = null
            return true
        }
        return false
    }
}
