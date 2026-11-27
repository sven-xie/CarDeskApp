package com.sven.cardesk.orderassistant

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.sven.cardesk.core.base.CommonLogUtils
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * ML Kit 中文 OCR 封装。
 *
 * 底部状态区域还会被压缩成一个稳定的浮点 ROI hash（移植自
 * CarPhoneExtention 的 NewPixelHashDetector）。借助该 hash，引擎在没有变化时
 * 可以复用上一次识别出的行程状态，而不必每帧都执行 OCR。
 */
object OrderOcrHelper {

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    fun recognize(bitmap: Bitmap, timeoutMs: Long = 5_000L): List<OrderTextGroup>? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        // ML Kit 在任务完成前会持有输入图像的引用。这里使用一份私有拷贝，
        // 这样即使任务超时，调用方也能安全回收自己采集的 bitmap。
        val inputBitmap = runCatching {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }.getOrNull() ?: return null
        val latch = CountDownLatch(1)
        var result: List<OrderTextGroup>? = null
        val release = Runnable {
            if (!inputBitmap.isRecycled) inputBitmap.recycle()
        }
        try {
            val image = InputImage.fromBitmap(inputBitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { text ->
                    result = runCatching { mergeLines(text) }.getOrNull()
                    release.run()
                    latch.countDown()
                }
                .addOnFailureListener {
                    AppLog.logW("OrderOcrHelper OCR 识别失败：${it.message}")
                    release.run()
                    latch.countDown()
                }
                .addOnCanceledListener {
                    release.run()
                    latch.countDown()
                }
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                AppLog.logW("OrderOcrHelper OCR 识别超时 timeoutMs=$timeoutMs")
                return null
            }
        } catch (_: InterruptedException) {
            // OCR 线程被中断（助手停止 / 关闭）：恢复中断标记并安静退出，
            // 让 OCR 线程的循环能立即结束，不当作识别异常。
            Thread.currentThread().interrupt()
            AppLog.logW("OrderOcrHelper OCR 识别被中断，取消本次识别")
            return null
        } catch (t: Throwable) {
            AppLog.logE("OrderOcrHelper OCR 识别异常", t)
            return null
        }
        return result
    }

    private fun mergeLines(visionText: Text): List<OrderTextGroup> {
        val lines = visionText.textBlocks
            .flatMap { it.lines }
            .filter { it.boundingBox != null }
            .sortedBy { it.boundingBox!!.centerY() }

        val grouped = ArrayList<MutableList<Text.Line>>()
        for (line in lines) {
            val rect = line.boundingBox ?: continue
            val centerY = rect.centerY()
            val group = grouped.firstOrNull { existing ->
                val first = existing.first().boundingBox ?: return@firstOrNull false
                abs(first.centerY() - centerY) < LINE_MERGE_THRESHOLD_PX
            }
            if (group != null) {
                group.add(line)
            } else {
                grouped.add(mutableListOf(line))
            }
        }

        return grouped.map { group ->
            val sorted = group.sortedBy { it.boundingBox!!.left }
            val textLines = ArrayList<OrderTextLine>(sorted.size)
            val total = StringBuilder()
            for (line in sorted) {
                val rect = line.boundingBox ?: continue
                val text = line.text.trim()
                if (text.isEmpty()) continue
                textLines.add(OrderTextLine(text, Rect(rect), line.confidence))
                total.append(text)
                CommonLogUtils.i("OrderOcrHelper text=$text;rect=$rect;confidence=${line.confidence}")
            }
            OrderTextGroup(total.toString(), textLines)
        }
    }

    data class RoiHashResult(
        val hash: Float,
        val left: Float,
        val right: Float,
        val center: Float,
        val isBlack: Boolean = false
    ) : BaseBean()

    private fun quantize(value: Float): Float {
        return (value.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255) / 255f
    }

    private fun sampleCoordinate(
        start: Float,
        end: Float,
        index: Int,
        count: Int,
        size: Int
    ): Int {
        if (count <= 1) return ((start + end) * 0.5f * (size - 1)).toInt()
        val fraction = start + (index.toFloat() / (count - 1)) * (end - start)
        return (fraction * (size - 1)).toInt().coerceIn(0, size - 1)
    }

    fun isMostlyBlack(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return true
        val stepX = max(1, bitmap.width / BLACK_SAMPLE_SIZE)
        val stepY = max(1, bitmap.height / BLACK_SAMPLE_SIZE)
        var dark = 0
        var total = 0
        var y = stepY / 2
        while (y < bitmap.height) {
            var x = stepX / 2
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val r = pixel shr 16 and 0xFF
                val g = pixel shr 8 and 0xFF
                val b = pixel and 0xFF
                if (r + g + b < 45) dark++
                total++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && dark.toFloat() / total > 0.97f
    }

    fun cropBottom(source: Bitmap, topFraction: Float): Bitmap? {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
        val top = (source.height * topFraction.coerceIn(0f, 0.95f)).toInt()
            .coerceIn(0, source.height - 1)
        val height = source.height - top
        if (height <= 0) return null
        return runCatching {
            Bitmap.createBitmap(source, 0, top, source.width, height)
        }.getOrNull()
    }

    fun cropTop(source: Bitmap, bottomFraction: Float): Bitmap? {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
        val bottom = (source.height * bottomFraction.coerceIn(0.05f, 1f)).toInt()
        if (bottom <= 0) return null
        return runCatching {
            Bitmap.createBitmap(source, 0, 0, source.width, min(bottom, source.height))
        }.getOrNull()
    }

    private const val LINE_MERGE_THRESHOLD_PX = 20
    private const val ROI_SAMPLE_X = 19
    private const val ROI_SAMPLE_Y = 11
    private const val BLACK_SAMPLE_SIZE = 24
}
