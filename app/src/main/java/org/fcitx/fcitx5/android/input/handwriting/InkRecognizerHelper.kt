package org.fcitx.fcitx5.android.input.handwriting

import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import timber.log.Timber

data class InkPoint(val x: Float, val y: Float, val t: Long)

/**
 * Thin wrapper around ML Kit Digital Ink Recognition.
 * The recognizer is intentionally behind this class so it can be swapped for an offline
 * open-source engine (e.g. Zinnia) later.
 */
class InkRecognizerHelper(
    private val context: Context,
    private val modelTag: () -> String
) {

    private var currentTag: String? = null
    private var model: DigitalInkRecognitionModel? = null
    private var recognizer: DigitalInkRecognizer? = null
    private var modelReady = false
    private var downloading = false

    private fun resolveIdentifier(tag: String): DigitalInkRecognitionModelIdentifier? {
        for (t in listOf(tag, "zh-Hant-TW", "zh-Hani", "zh-Hans-CN")) {
            val id = runCatching { DigitalInkRecognitionModelIdentifier.fromLanguageTag(t) }.getOrNull()
            if (id != null) return id
        }
        return null
    }

    private fun setup(): Boolean {
        val tag = modelTag()
        if (tag == currentTag && recognizer != null) return true
        runCatching { recognizer?.close() }
        recognizer = null
        modelReady = false
        downloading = false
        currentTag = tag
        val id = resolveIdentifier(tag) ?: return false
        val m = DigitalInkRecognitionModel.builder(id).build()
        model = m
        recognizer = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(m).build())
        return true
    }

    /**
     * @param onResult candidates (best first) or null, plus an optional message to show the user
     */
    fun recognize(strokes: List<List<InkPoint>>, onResult: (List<String>?, String?) -> Unit) {
        try {
            recognizeUnsafe(strokes, onResult)
        } catch (t: Throwable) {
            ErrorReporter.report("recognize", t)
            Timber.e(t, "handwriting engine error")
            onResult(null, "手写引擎错误：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun recognizeUnsafe(strokes: List<List<InkPoint>>, onResult: (List<String>?, String?) -> Unit) {
        ErrorReporter.init(context)
        MlKitContext.initializeIfNeeded(context.applicationContext)
        if (!setup()) {
            onResult(null, "找不到手写识别模型")
            return
        }
        val m = model!!
        val r = recognizer!!
        if (!modelReady) {
            if (downloading) {
                onResult(null, "正在下载手写模型，请稍候再写…")
                return
            }
            RemoteModelManager.getInstance().isModelDownloaded(m)
                .addOnSuccessListener { downloaded ->
                    if (downloaded) {
                        modelReady = true
                        doRecognize(r, strokes, onResult)
                    } else {
                        downloading = true
                        onResult(null, "首次使用，正在下载手写模型（约20MB）…")
                        RemoteModelManager.getInstance().download(m, DownloadConditions.Builder().build())
                            .addOnSuccessListener {
                                downloading = false
                                modelReady = true
                                onResult(null, "手写模型已就绪，请再写一次")
                            }
                            .addOnFailureListener { e ->
                                downloading = false
                                ErrorReporter.report("model download", e)
                                Timber.w(e, "ink model download failed")
                                onResult(null, "模型下载失败，请检查网络")
                            }
                    }
                }
                .addOnFailureListener { e ->
                    ErrorReporter.report("isModelDownloaded", e)
                    Timber.w(e, "isModelDownloaded failed")
                    onResult(null, "无法检查手写模型")
                }
            return
        }
        doRecognize(r, strokes, onResult)
    }

    private fun doRecognize(
        r: DigitalInkRecognizer,
        strokes: List<List<InkPoint>>,
        onResult: (List<String>?, String?) -> Unit
    ) {
        val ink = try {
            buildInk(strokes)
        } catch (t: Throwable) {
            ErrorReporter.report("build ink", t)
            Timber.e(t, "build ink failed")
            onResult(null, "笔迹数据错误：${t.javaClass.simpleName}: ${t.message}")
            return
        }
        try {
            r.recognize(ink)
                .addOnSuccessListener { result ->
                    val list = result.candidates.map { it.text }.filter { it.isNotEmpty() }
                    onResult(list, if (list.isEmpty()) "没有识别出来" else null)
                }
                .addOnFailureListener { e ->
                    ErrorReporter.report("ink recognition", e)
                    Timber.w(e, "ink recognition failed")
                    onResult(null, "识别失败：${e.javaClass.simpleName}: ${e.message}")
                }
        } catch (t: Throwable) {
            ErrorReporter.report("recognize call", t)
            Timber.e(t, "recognize threw")
            onResult(null, "手写引擎错误：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun buildInk(strokes: List<List<InkPoint>>): Ink {
        return Ink.builder().apply {
            strokes.forEach { s ->
                addStroke(Ink.Stroke.builder().apply {
                    s.forEach { addPoint(Ink.Point.create(it.x, it.y, it.t)) }
                }.build())
            }
        }.build()
    }
}
