package com.sven.cardesk.orderassistant

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * ML Kit Chinese OCR wrapper. All recognition runs through one recognizer so the model only
 * initialises once. Callers are throttled and gated by [quickSignature], which keeps the CPU cost low.
 */
object OrderOcrHelper {

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    fun recognize(bitmap: Bitmap, timeoutMs: Long = 5_000L): List<OrderTextGroup>? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        // ML Kit keeps a reference to the input image until the task completes. Use a private
        // copy so the caller can safely recycle its capture bitmap even if the task times out.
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
                    release.run()
                    latch.countDown()
                }
                .addOnCanceledListener {
                    release.run()
                    latch.countDown()
                }
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        } catch (_: Throwable) {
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
            }
            OrderTextGroup(total.toString(), textLines)
        }
    }

    /**
     * Coarse 32x32 grayscale signature. Comparing cell deltas ignores small animated areas
     * (radar / blinking cursor) while still detecting a changed button or status text.
     */
    fun quickSignature(bitmap: Bitmap, size: Int = SIGNATURE_SIZE): IntArray {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return IntArray(size * size)
        }
        val result = IntArray(size * size)
        val cellWidth = max(1, bitmap.width / size)
        val cellHeight = max(1, bitmap.height / size)
        var index = 0
        for (row in 0 until size) {
            val y = min(bitmap.height - 1, row * cellHeight + cellHeight / 2)
            for (column in 0 until size) {
                val x = min(bitmap.width - 1, column * cellWidth + cellWidth / 2)
                val pixel = bitmap.getPixel(x, y)
                val r = pixel shr 16 and 0xFF
                val g = pixel shr 8 and 0xFF
                val b = pixel and 0xFF
                result[index++] = (r * 77 + g * 150 + b * 29) shr 8
            }
        }
        return result
    }

    fun signatureChanged(previous: IntArray?, current: IntArray): Boolean {
        if (previous == null || previous.size != current.size) return true
        var changed = 0
        for (index in current.indices) {
            if (abs(current[index] - previous[index]) >= SIGNATURE_DELTA) changed++
        }
        return changed.toFloat() / current.size >= SIGNATURE_CHANGE_RATIO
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
    private const val SIGNATURE_SIZE = 32
    private const val SIGNATURE_DELTA = 20
    private const val SIGNATURE_CHANGE_RATIO = 0.01f
    private const val BLACK_SAMPLE_SIZE = 24
}
