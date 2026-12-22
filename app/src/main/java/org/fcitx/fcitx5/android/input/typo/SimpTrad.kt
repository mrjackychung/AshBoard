package org.fcitx.fcitx5.android.input.typo

import android.content.Context
import org.fcitx.fcitx5.android.core.Action

/**
 * Character-level simplified -> traditional conversion (OpenCC STCharacters, Apache-2.0),
 * used for the candidates AshBoard adds itself, which bypass the engine's own converter.
 */
object SimpTrad {
    @Volatile
    private var map: HashMap<Int, Int>? = null

    @Synchronized
    private fun ensure(context: Context): HashMap<Int, Int> {
        map?.let { return it }
        val m = HashMap<Int, Int>(5000)
        context.applicationContext.assets.open("opencc/STCharacters.txt").bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line.isEmpty() || line[0] == '#') continue
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val key = line.codePointAt(0)
                val value = line.substring(tab + 1).trim().split(' ').firstOrNull()?.takeIf { it.isNotEmpty() }
                    ?: continue
                m[key] = value.codePointAt(0)
            }
        }
        // prefer the common Taiwan/Hong Kong form where OpenCC lists the mainland-style one first
        m['里'.code] = '裡'.code
        map = m
        return m
    }

    fun toTraditional(context: Context, text: String): String {
        val m = ensure(context)
        val sb = StringBuilder(text.length)
        text.codePoints().forEach { cp -> sb.appendCodePoint(m[cp] ?: cp) }
        return sb.toString()
    }

    /** is the engine's simplified/traditional converter switched on? */
    fun converterOn(actions: Array<Action>?): Boolean {
        if (actions == null) return false
        for (a in actions) {
            if (a.name == "chttrans") {
                // the engine signals the state through the icon, not through the checked flag
                return when {
                    a.icon.endsWith("chttrans-active") -> true
                    a.icon.endsWith("chttrans-inactive") -> false
                    else -> a.isChecked
                }
            }
            if (converterOn(a.menu)) return true
        }
        return false
    }
}
