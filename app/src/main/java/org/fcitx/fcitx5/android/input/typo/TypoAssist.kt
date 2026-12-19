package org.fcitx.fcitx5.android.input.typo

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.core.PinyinNative
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import timber.log.Timber
import kotlin.math.ln

/**
 * Touch-aware typo assistance: remembers where each letter was tapped, and when the pinyin
 * string is ambiguous, asks libime what the neighbouring-key variants would give.
 * Suggestions are shown as extra candidates (they never replace the engine's own list).
 */
object TypoAssist {

    fun interface Listener {
        fun onSuggestions(list: List<String>)
    }

    private class Query(val text: String, val score: Float)

    private val taps = ArrayList<Tap>()
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var version = 0

    @Volatile
    var suggestions: List<String> = emptyList()
        private set

    @Volatile
    var listener: Listener? = null

    @Volatile
    private var extra: List<String> = emptyList()
    private var computed: List<String> = emptyList()

    /** words offered by glide typing as alternatives; cleared when the preedit becomes empty */
    fun setExtra(words: List<String>) {
        extra = words
        publish(computed)
    }

    private const val TOUCH_WEIGHT = 1.0f
    private const val SCORE_MARGIN = 4.0f
    private const val MIN_RATIO = 0.1f

    fun enabled(): Boolean = try {
        AppPrefs.getInstance().internal.typoAssist.getValue()
    } catch (_: Throwable) {
        false
    }

    fun recordTap(tap: Tap) {
        synchronized(taps) {
            if (taps.size >= 40) taps.clear()
            taps.add(tap)
        }
    }

    private fun publish(list: List<String>) {
        computed = list
        val merged = (extra + list).distinct()
        suggestions = merged
        main.post { listener?.onSuggestions(merged) }
    }

    /** Called whenever the pinyin preedit changes. */
    fun onPreedit(raw: String) {
        job?.cancel()
        version++
        val v = version
        if (raw.isEmpty()) {
            org.fcitx.fcitx5.android.input.handwriting.GlideHistory.onPreeditEmpty()
            extra = emptyList()
            synchronized(taps) { taps.clear() }
            publish(emptyList())
            return
        }
        // only handle pure pinyin preedit (no already-selected hanzi)
        if (raw.any { it.code > 127 }) {
            publish(emptyList())
            return
        }
        val letters = raw.filter { it in 'a'..'z' || it in 'A'..'Z' }.lowercase()
        val snapshot = synchronized(taps) {
            if (taps.size > letters.length) {
                // backspace: drop taps from the end
                while (taps.size > letters.length) taps.removeAt(taps.size - 1)
            } else if (taps.size < letters.length) {
                taps.clear()
            }
            taps.toList()
        }
        if (!enabled() || letters.length < 3 || snapshot.size != letters.length) {
            publish(emptyList())
            return
        }
        job = scope.launch {
            try {
                compute(v, letters, snapshot)
            } catch (t: Throwable) {
                org.fcitx.fcitx5.android.input.handwriting.ErrorReporter.report("typo assist", t)
                Timber.w(t, "typo assist failed")
            }
        }
    }

    private fun query(letters: String): Query? {
        val r = PinyinNative.queryPinyin(letters)
        if (r.isEmpty()) return null
        val i = r.lastIndexOf('\t')
        if (i <= 0) return null
        val score = r.substring(i + 1).toFloatOrNull() ?: return null
        return Query(r.substring(0, i), score)
    }

    private class Alt(val letters: String, val logRatio: Float)

    private fun generateAlts(taps: List<Tap>, letters: String): List<Alt> {
        val alts = ArrayList<Alt>()
        for (i in taps.indices) {
            val like = KeyGeometry.likelihoods(taps[i])
            val pk = like[letters[i]] ?: continue
            if (pk <= 0f) continue
            for ((ch, p) in like) {
                if (ch == letters[i]) continue
                val ratio = p / pk
                if (ratio >= MIN_RATIO) {
                    val sb = StringBuilder(letters)
                    sb.setCharAt(i, ch)
                    alts.add(Alt(sb.toString(), ln(ratio)))
                }
            }
        }
        return alts.sortedByDescending { it.logRatio }.take(8)
    }

    private fun compute(v: Int, letters: String, taps: List<Tap>) {
        val orig = query(letters)
        val results = generateAlts(taps, letters).mapNotNull { alt ->
            val q = query(alt.letters) ?: return@mapNotNull null
            Pair(q.text, q.score + TOUCH_WEIGHT * alt.logRatio)
        }
        val threshold = (orig?.score ?: Float.NEGATIVE_INFINITY) - SCORE_MARGIN
        val best = results
            .filter { it.first != orig?.text && it.second > threshold }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinct()
            .take(2)
        if (v == version) publish(best)
    }
}
