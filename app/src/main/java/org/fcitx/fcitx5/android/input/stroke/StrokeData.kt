package org.fcitx.fcitx5.android.input.stroke

import android.content.Context

/** First strokes of each character: h = 横, s = 竖, p = 撇, n = 点/捺, z = 折 (incl. hooks). */
object StrokeData {
    @Volatile
    private var map: HashMap<Int, String>? = null

    @Synchronized
    fun ensure(context: Context): HashMap<Int, String> {
        map?.let { return it }
        val m = HashMap<Int, String>(60000)
        context.applicationContext.assets.open("stroke/stroke6.txt").bufferedReader().useLines { lines ->
            for (line in lines) {
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val cp = line.codePointAt(0)
                m[cp] = line.substring(tab + 1)
            }
        }
        map = m
        return m
    }

    private fun prefixMatch(code: String, s: String): Boolean {
        if (code.length < s.length) return false
        val p = code.substring(0, s.length)
        if (p == s) return true
        // tolerate one adjacent swap (e.g. 门: 竖点 vs 点竖 differs between regions)
        val diff = ArrayList<Int>(3)
        for (i in s.indices) if (p[i] != s[i]) {
            diff.add(i)
            if (diff.size > 2) return false
        }
        return diff.size == 2 && diff[1] == diff[0] + 1 &&
            p[diff[0]] == s[diff[1]] && p[diff[1]] == s[diff[0]]
    }

    /** does the candidate text match the strokes typed so far? */
    fun matches(text: String, strokes: String, data: Map<Int, String>): Boolean {
        if (strokes.isEmpty() || text.isEmpty()) return true
        val cps = text.codePoints().toArray()
        val first = data[cps[0]] ?: return false
        if (prefixMatch(first, strokes)) return true
        if (cps.size < 2) return false
        // several characters: the first k strokes of every character, in order
        for (k in 1..3) {
            val sb = StringBuilder()
            for (cp in cps) {
                val c = data[cp] ?: return false
                sb.append(c, 0, minOf(k, c.length))
            }
            if (prefixMatch(sb.toString(), strokes)) return true
        }
        return false
    }
}
