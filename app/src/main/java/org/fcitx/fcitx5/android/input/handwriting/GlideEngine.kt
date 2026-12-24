package org.fcitx.fcitx5.android.input.handwriting

import android.content.Context
import org.fcitx.fcitx5.android.core.PinyinNative
import java.io.File
import java.util.concurrent.Executors

/** Glide typing decoder. Lexicons are prepared lazily on a background thread. */
object GlideEngine {
    /** [chinese] tells how to output: pinyin letters for the engine, or a finished English word */
    class Result(val letters: List<String>, val altWords: List<String>, val chinese: Boolean)

    private class Entry(val text: String, val score: Float)

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var enReady = false

    @Volatile
    private var pyReady = false

    @Volatile
    private var preparing = false

    fun prepare(context: Context) {
        if (preparing || (enReady && pyReady)) return
        preparing = true
        val app = context.applicationContext
        executor.execute {
            try {
                if (!enReady) {
                    val text = app.assets.open("glide/en_words.txt").bufferedReader().use { it.readText() }
                    PinyinNative.glideSetEnglish(text)
                    enReady = true
                }
                if (!pyReady) {
                    val tmp = File(app.cacheDir, "glide_dump.txt")
                    pyReady = PinyinNative.glideBuildPinyin(tmp.absolutePath)
                    tmp.delete()
                }
            } catch (t: Throwable) {
                ErrorReporter.init(app)
                ErrorReporter.report("glide prepare", t)
            } finally {
                preparing = false
            }
        }
    }

    private fun parse(raw: Array<String>): List<Entry> = raw.map {
        val i = it.lastIndexOf('\t')
        if (i > 0) Entry(it.substring(0, i), it.substring(i + 1).toFloatOrNull() ?: 9f) else Entry(it, 9f)
    }

    fun decode(
        context: Context,
        chinese: Boolean,
        pts: FloatArray,
        keys: FloatArray,
        maxResults: Int,
        callback: (Result?, String?) -> Unit
    ) {
        ErrorReporter.init(context)
        prepare(context)
        if (!enReady && !(chinese && pyReady)) {
            callback(null, "正在准备滑行词库，请稍后再滑…")
            return
        }
        executor.execute {
            try {
                val en = if (enReady) parse(PinyinNative.glideDecode(0, pts, keys, maxResults)) else emptyList()
                val py = if (chinese && pyReady) parse(PinyinNative.glideDecode(1, pts, keys, maxResults)) else emptyList()
                val enBest = en.firstOrNull()
                val pyBest = py.firstOrNull()
                // in Chinese mode an English word is also welcome: take it when it clearly fits the path better
                val useEnglish = !chinese || pyBest == null ||
                    (enBest != null && enBest.score + 0.2f < pyBest.score)
                if (useEnglish) {
                    if (en.isEmpty()) {
                        callback(null, "没有匹配的词")
                    } else {
                        callback(Result(en.map { it.text }, emptyList(), false), null)
                    }
                    return@execute
                }
                val alts = py.drop(1).take(3).mapNotNull { e ->
                    val r = PinyinNative.queryPinyin(e.text)
                    val i = r.lastIndexOf('\t')
                    if (i > 0) r.substring(0, i) else null
                } + en.take(2).map { it.text }
                callback(Result(py.map { it.text }, alts, true), null)
            } catch (t: Throwable) {
                ErrorReporter.report("glide decode", t)
                callback(null, "滑行识别出错")
            }
        }
    }
}
