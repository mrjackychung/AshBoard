package org.fcitx.fcitx5.android.input.handwriting

/** Remembers the last glided word so that backspace can remove it in one go. */
object GlideHistory {
    private const val NONE = 0
    private const val ENGLISH = 1
    private const val CHINESE = 2
    private const val VALID_MS = 60_000L

    @Volatile
    private var kind = NONE

    @Volatile
    private var text = ""

    @Volatile
    private var at = 0L

    fun recordEnglish(committed: String) {
        kind = ENGLISH
        text = committed
        at = System.currentTimeMillis()
    }

    fun recordChinese(letters: String) {
        kind = CHINESE
        text = letters
        at = System.currentTimeMillis()
    }

    fun clear() {
        kind = NONE
        text = ""
    }

    /** called when the pinyin preedit became empty (a candidate was picked, etc.) */
    fun onPreeditEmpty() {
        if (kind == CHINESE && System.currentTimeMillis() - at > 600) clear()
    }

    fun pending(): Boolean =
        kind != NONE && System.currentTimeMillis() - at < VALID_MS

    fun isEnglish() = kind == ENGLISH

    fun englishText(): String = text

    fun chineseLength(): Int = text.length
}
