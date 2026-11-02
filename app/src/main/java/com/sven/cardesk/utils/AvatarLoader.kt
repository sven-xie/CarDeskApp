package com.sven.cardesk.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.sven.cardesk.core.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * 微信头像加载器。
 *
 * 头像地址来自微信开放平台，可能是 http 地址；这里统一升级为 https，
 * 避免 Android 9+ 默认禁止明文流量导致加载失败。
 */
object AvatarLoader {

    private val cache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 异步加载头像，并在内存中按 URL 缓存。
     *
     * @param targetSize 目标显示尺寸（像素），用于计算采样率，避免解码过大的图片。
     */
    suspend fun load(url: String?, targetSize: Int): Bitmap? {
        val normalized = normalize(url) ?: return null
        cache.get(normalized)?.let { return it }
        return withContext(Dispatchers.IO) {
            cache.get(normalized) ?: runCatching {
                download(normalized, targetSize)
            }.onFailure {
                AppLog.w("AvatarLoader 头像加载失败：${it.message}")
            }.getOrNull()?.also { cache.put(normalized, it) }
        }
    }

    private fun normalize(url: String?): String? {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> "https://${trimmed.removePrefix("http://")}"
            trimmed.startsWith("https://") -> trimmed
            else -> null
        }
    }

    private fun download(url: String, targetSize: Int): Bitmap? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MyCarDesk/1.0")
            setRequestProperty("Accept", "image/*")
        }
        return try {
            if (connection.responseCode !in 200..299) return null
            val data = connection.inputStream.use { it.readBytes() }
            if (data.isEmpty()) return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds, targetSize)
            }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
        } finally {
            connection.disconnect()
        }
    }

    private fun calculateInSampleSize(options: BitmapFactory.Options, targetSize: Int): Int {
        if (targetSize <= 0) return 1
        val longestSide = maxOf(options.outWidth, options.outHeight)
        var sampleSize = 1
        while (longestSide / (sampleSize * 2) >= targetSize) {
            sampleSize *= 2
        }
        return sampleSize
    }
}
