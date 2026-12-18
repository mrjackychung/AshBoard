package org.fcitx.fcitx5.android.core

object PinyinNative {
    init {
        System.loadLibrary("native-lib")
    }

    /** best sentence for the given pinyin letters, as "text\tscore" (empty on failure) */
    @JvmStatic
    external fun queryPinyin(letters: String): String
}
