package org.fcitx.fcitx5.android.input.handwriting

import android.content.Context
import org.fcitx.fcitx5.android.core.PinyinNative
import java.io.File
import java.util.concurrent.Executors

/** Glide typing decoder. Lexicons are prepared lazily on a background thread. */
object GlideEngine {
    class Result(val letters: List<String>, val altWords: List<String>)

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
        val ready = if (chinese) pyReady else enReady
        if (!ready) {
            callback(null, "正在准备滑行词库，请稍后再滑…")
            return
        }
        executor.execute {
            try {
                val letters = PinyinNative.glideDecode(if (chinese) 1 else 0, pts, keys, maxResults).toList()
                if (letters.isEmpty()) {
                    callback(null, "没有匹配的词")
                    return@execute
                }
                val alts = if (chinese) {
                    letters.drop(1).take(3).mapNotNull { l ->
                        val r = PinyinNative.queryPinyin(l)
                        val i = r.lastIndexOf('\t')
                        if (i > 0) r.substring(0, i) else null
                    }
                } else {
                    emptyList()
                }
                callback(Result(letters, alts), null)
            } catch (t: Throwable) {
                ErrorReporter.report("glide decode", t)
                callback(null, "滑行识别出错")
            }
        }
    }
}
