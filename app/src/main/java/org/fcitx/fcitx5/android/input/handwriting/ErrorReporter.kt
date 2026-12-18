package org.fcitx.fcitx5.android.input.handwriting

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import timber.log.Timber

/** Copies full error details to the clipboard so they can be pasted into a bug report. */
object ErrorReporter {
    private var appContext: Context? = null
    private var lastKey = ""
    private var lastAt = 0L
    private val main = Handler(Looper.getMainLooper())

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    fun report(where: String, t: Throwable) {
        Timber.e(t, "AshBoard error in $where")
        val ctx = appContext ?: return
        val key = where + t.javaClass.name + t.message
        val now = System.currentTimeMillis()
        if (key == lastKey && now - lastAt < 10_000) return
        lastKey = key
        lastAt = now
        val text = buildString {
            append("AshBoard error @ ").append(where).append('\n')
            append("Android ").append(Build.VERSION.RELEASE).append(" / ").append(Build.MODEL).append('\n')
            append(Log.getStackTraceString(t).take(6000))
        }
        main.post {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AshBoard error", text))
                Toast.makeText(ctx, "错误信息已复制，请粘贴发给开发者", Toast.LENGTH_LONG).show()
            }
        }
    }
}
