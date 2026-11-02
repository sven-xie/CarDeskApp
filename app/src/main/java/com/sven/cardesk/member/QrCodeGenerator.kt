package com.sven.cardesk.member

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * 会员二维码生成。参考 CarPhoneExtention QrCodeImageCreator。
 */
object QrCodeGenerator {

    fun create(
        content: String,
        size: Int,
        logo: Bitmap? = null,
        logoScale: Float = 0.16f,
        whitePadding: Int = 8,
        backgroundColor: Int = Color.WHITE,
        foregroundColor: Int = Color.BLACK
    ): Bitmap? {
        if (content.isBlank() || size <= 0) return null
        return runCatching {
            val hints = hashMapOf<EncodeHintType, Any>().apply {
                put(EncodeHintType.CHARACTER_SET, "UTF-8")
                put(EncodeHintType.MARGIN, 0)
                put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.H)
            }
            val matrix = MultiFormatWriter().encode(
                content,
                BarcodeFormat.QR_CODE,
                size,
                size,
                hints
            )
            val pixels = IntArray(size * size)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    pixels[y * size + x] =
                        if (matrix[x, y]) foregroundColor else backgroundColor
                }
            }
            val qrBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            qrBitmap.setPixels(pixels, 0, size, 0, 0, size, size)
            logo ?: return qrBitmap

            val logoSize = (size * logoScale).toInt()
            val scaledLogo = Bitmap.createScaledBitmap(logo, logoSize, logoSize, true)
            val paddedSize = logoSize + 2 * whitePadding
            val paddedLogo = Bitmap.createBitmap(paddedSize, paddedSize, Bitmap.Config.ARGB_8888)
            val logoCanvas = Canvas(paddedLogo)
            logoCanvas.drawColor(backgroundColor)
            logoCanvas.drawBitmap(scaledLogo, whitePadding.toFloat(), whitePadding.toFloat(), null)

            Canvas(qrBitmap).drawBitmap(
                paddedLogo,
                ((size - paddedSize) / 2).toFloat(),
                ((size - paddedSize) / 2).toFloat(),
                null
            )
            qrBitmap
        }.onFailure {
            it.printStackTrace()
        }.getOrNull()
    }
}
