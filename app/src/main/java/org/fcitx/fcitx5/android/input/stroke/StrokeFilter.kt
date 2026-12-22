package org.fcitx.fcitx5.android.input.stroke

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.input.handwriting.ErrorReporter
import timber.log.Timber

/**
 * Stroke filter for pinyin candidates: after typing pinyin, draw the first strokes of the wanted
 * character to narrow the candidate list.
 */
object StrokeFilter {
    class Item(val index: Int, val word: CandidateWord)

    @Volatile
    var strokes: String = ""
        private set

    @Volatile
    var result: List<Item> = emptyList()
        private set

    @Volatile
    var listener: (() -> Unit)? = null

    @Volatile
    var computing: Boolean = false
        private set

    private var preeditAtStart = ""
    private val main = Handler(Looper.getMainLooper())

    val active: Boolean get() = strokes.isNotEmpty()

    fun display(): String =
        strokes.map { StrokeClassifier.symbol(it) }.joinToString("") + "·" + (if (computing) "…" else result.size.toString())

    private fun notifyChanged() {
        main.post { listener?.invoke() }
    }

    fun addStroke(c: Char, context: Context, fcitx: FcitxConnection, preedit: String) {
        if (strokes.isEmpty()) preeditAtStart = preedit
        strokes += c
        result = emptyList()
        computing = true
        notifyChanged()
        recompute(context, fcitx)
    }

    fun clear() {
        if (strokes.isEmpty()) return
        strokes = ""
        result = emptyList()
        notifyChanged()
    }

    /** the pinyin changed (typed more, deleted, candidate chosen): the old strokes no longer apply */
    fun onPreedit(raw: String) {
        if (strokes.isNotEmpty() && raw != preeditAtStart) clear()
    }

    private fun recompute(context: Context, fcitx: FcitxConnection) {
        val s = strokes
        fcitx.launchOnReady { api ->
            try {
                val data = StrokeData.ensure(context)
                val all = api.getCandidates(0, 600)
                val items = ArrayList<Item>()
                for ((i, w) in all.withIndex()) {
                    if (StrokeData.matches(w.text, s, data)) items.add(Item(i, w))
                }
                if (s == strokes) {
                    result = items
                    computing = false
                    notifyChanged()
                }
            } catch (t: Throwable) {
                computing = false
                notifyChanged()
                Timber.w(t, "stroke filter failed")
                ErrorReporter.init(context)
                ErrorReporter.report("stroke filter", t)
            }
        }
    }
}
