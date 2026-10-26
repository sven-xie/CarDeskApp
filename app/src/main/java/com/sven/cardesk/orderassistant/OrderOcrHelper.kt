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
 * ML Kit Chinese OCR wrapper.
 *
 * The bottom status area is also reduced to a stable float ROI hash (ported from
 * CarPhoneExtention's NewPixelHashDetector). The hash lets the engine reuse a previously
 * recognised trip state without running OCR again on every frame.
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

    data class RoiHashResult(
        val hash: Float,
        val left: Float,
        val right: Float,
        val center: Float,
        val isBlack: Boolean = false
    )

    /**
     * CarPhoneExtention-compatible ROI hash.
     *
     * Samples a 19x11 grid over the bottom status area and combines average luminance, RGB
     * averages and high-frequency detail. Static pages produce the same float, so it can be
     * used as a cache key for the detected trip state.
     */
    fun roiHash(
        bitmap: Bitmap,
        topFraction: Float = 0.78f,
        bottomFraction: Float = 1f,
        leftFraction: Float = 0f,
        rightFraction: Float = 1f
    ): RoiHashResult {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return RoiHashResult(0f, 0f, 0f, 0f)
        }
        val top = topFraction.coerceIn(0f, 0.99f)
        val bottom = bottomFraction.coerceIn(top + 0.01f, 1f)
        val left = leftFraction.coerceIn(0f, 0.99f)
        val right = rightFraction.coerceIn(left + 0.01f, 1f)
        val width = bitmap.width
        val height = bitmap.height

        var sumLum = 0.0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var sumHighFreq = 0.0
        var leftHash = 0.0
        var rightHash = 0.0
        var centerHash = 0.0
        var total = 0
        val centerX = ROI_SAMPLE_X / 2
        val centerY = ROI_SAMPLE_Y / 2

        for (gy in 0 until ROI_SAMPLE_Y) {
            val y = sampleCoordinate(top, bottom, gy, ROI_SAMPLE_Y, height)
            for (gx in 0 until ROI_SAMPLE_X) {
                val x = sampleCoordinate(left, right, gx, ROI_SAMPLE_X, width)
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 16 and 0xFF) / 255f
                val g = (pixel shr 8 and 0xFF) / 255f
                val b = (pixel and 0xFF) / 255f
                val lum = (r * 0.299f + g * 0.587f + b * 0.114f).toDouble()
                sumLum += lum
                sumR += r
                sumG += g
                sumB += b

                val rightPixel = bitmap.getPixel(min(width - 1, x + 1), y)
                val downPixel = bitmap.getPixel(x, min(height - 1, y + 1))
                val lumRight = (
                        ((rightPixel shr 16 and 0xFF) / 255f) * 0.299f +
                                ((rightPixel shr 8 and 0xFF) / 255f) * 0.587f +
                                ((rightPixel and 0xFF) / 255f) * 0.114f
                        ).toDouble()
                val lumDown = (
                        ((downPixel shr 16 and 0xFF) / 255f) * 0.299f +
                                ((downPixel shr 8 and 0xFF) / 255f) * 0.587f +
                                ((downPixel and 0xFF) / 255f) * 0.114f
                        ).toDouble()
                sumHighFreq += abs(lum - lumRight) + abs(lum - lumDown)

                if (gx == 0) leftHash += lum
                if (gx == ROI_SAMPLE_X - 1) rightHash += lum
                if (gx == centerX && gy == centerY) centerHash = lum
                total++
            }
        }
        if (total <= 0) return RoiHashResult(0f, 0f, 0f, 0f)
        val avgLum = sumLum / total
        val avgR = sumR / total
        val avgG = sumG / total
        val avgB = sumB / total
        val avgHighFreq = sumHighFreq / total
        val hash = (
                avgLum * 0.40 +
                        avgR * 0.15 +
                        avgG * 0.15 +
                        avgB * 0.15 +
                        avgHighFreq * 0.15
                ).toFloat()
        // The reference reads an RGBA8 FBO, so all four values are quantized to 1/255.
        return RoiHashResult(
            quantize(hash),
            quantize((leftHash / ROI_SAMPLE_Y).toFloat()),
            quantize((rightHash / ROI_SAMPLE_Y).toFloat()),
            quantize(centerHash.toFloat())
        )
    }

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
