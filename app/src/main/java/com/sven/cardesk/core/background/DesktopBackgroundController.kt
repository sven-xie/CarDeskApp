package com.sven.cardesk.core.background

import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.view.View
import android.widget.ImageView
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.widget.VideoBackgroundView

class DesktopBackgroundController(
    private val context: Context,
    private val imageView: ImageView,
    private val videoView: VideoBackgroundView,
    private val scrim: View
) {

    /** 缓存已解码的图片背景，返回桌面时直接复用，避免重复解码大图导致卡顿。 */
    private var imageUriKey: String? = null
    private var imageDrawable: Drawable? = null

    /** 桌面被应用窗口覆盖时暂停动态背景，降低解码 / 渲染 / 磨砂刷新功耗。 */
    private var playbackPaused = false

    fun setPlaybackPaused(paused: Boolean) {
        if (playbackPaused == paused) return
        playbackPaused = paused
        videoView.setPlaybackPaused(paused)
        val animated = imageView.drawable as? AnimatedImageDrawable ?: return
        if (paused) {
            animated.stop()
        } else if (!animated.isRunning) {
            animated.start()
        }
    }

    /** 当前是否有动态背景正在播放（视频或 GIF）。 */
    fun isAnimating(): Boolean {
        if (playbackPaused) return false
        if (videoView.visibility == View.VISIBLE && videoView.isPlaying()) return true
        val animated = imageView.drawable as? AnimatedImageDrawable
        return animated != null && animated.isRunning
    }

    fun apply(preferences: DesktopPreferences) {
        val uri = preferences.backgroundUri?.toUriOrNull()
        when {
            uri == null -> {
                AppLog.logI("DesktopBackgroundController 未设置自定义背景，使用默认背景")
                showDefault()
            }
            preferences.backgroundType == DesktopPreferences.BackgroundType.VIDEO -> {
                AppLog.logI("DesktopBackgroundController 切换为视频背景")
                showVideo(uri)
            }
            else -> {
                AppLog.logI("DesktopBackgroundController 切换为图片背景")
                showImage(uri)
            }
        }
        scrim.visibility = View.VISIBLE
    }

    fun showDefault() {
        AppLog.logI("DesktopBackgroundController 恢复默认背景")
        stopVideo()
        stopAnimatedImage()
        imageUriKey = null
        imageDrawable = null
        imageView.setImageResource(R.drawable.main_default_bg_1)
        imageView.visibility = View.VISIBLE
        videoView.visibility = View.GONE
    }

    fun release() {
        AppLog.logI("DesktopBackgroundController 释放背景资源")
        stopVideo()
        stopAnimatedImage()
    }

    private fun showImage(uri: Uri) {
        stopVideo()
        imageView.visibility = View.VISIBLE
        videoView.visibility = View.GONE
        val key = uri.toString()
        val cached = imageDrawable
        if (cached != null && imageUriKey == key && imageView.drawable === cached) {
            // 从设置页 / 后台返回时直接复用上次解码结果，只恢复动图播放。
            if (cached is AnimatedImageDrawable && !cached.isRunning && !playbackPaused) {
                imageView.post { if (imageUriKey == key) cached.start() }
            }
            return
        }
        stopAnimatedImage()
        try {
            val drawable: Drawable = ImageDecoder.decodeDrawable(
                ImageDecoder.createSource(context.contentResolver, uri)
            ) { decoder, info, _ ->
                // GlassView 会把背景捕获成软件 Bitmap，
                // 硬件 Bitmap 无法绘制到该 Canvas 上。
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                // 背景最终铺满全屏，按屏幕尺寸解码，避免 4K 图片占用几十 MB 内存。
                val sourceSize = info.size
                if (sourceSize.width > 0 && sourceSize.height > 0) {
                    val metrics = context.resources.displayMetrics
                    val scale = maxOf(
                        metrics.widthPixels.toFloat() / sourceSize.width,
                        metrics.heightPixels.toFloat() / sourceSize.height
                    )
                    if (scale < 1f) {
                        decoder.setTargetSize(
                            (sourceSize.width * scale).toInt().coerceAtLeast(1),
                            (sourceSize.height * scale).toInt().coerceAtLeast(1)
                        )
                    }
                }
            }
            imageUriKey = key
            imageDrawable = drawable
            imageView.setImageDrawable(drawable)
            if (drawable is AnimatedImageDrawable) {
                drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                if (!playbackPaused) {
                    imageView.post { drawable.start() }
                }
            }
            AppLog.logI("DesktopBackgroundController 图片背景加载成功")
        } catch (error: Exception) {
            AppLog.logW("DesktopBackgroundController 图片背景解码失败：${error.message}")
            imageUriKey = null
            imageDrawable = null
            showDefault()
        }
    }

    private fun showVideo(uri: Uri) {
        stopAnimatedImage()
        imageUriKey = null
        imageDrawable = null
        imageView.setImageDrawable(null)
        imageView.visibility = View.GONE
        videoView.visibility = View.VISIBLE
        try {
            videoView.setVideoUri(uri)
            videoView.setPlaybackPaused(playbackPaused)
            AppLog.logI("DesktopBackgroundController 视频背景加载成功")
        } catch (error: Exception) {
            AppLog.logW("DesktopBackgroundController 视频背景播放失败：${error.message}")
            videoView.visibility = View.GONE
        }
    }

    private fun stopVideo() {
        videoView.stop()
        videoView.visibility = View.GONE
    }

    private fun stopAnimatedImage() {
        (imageView.drawable as? AnimatedImageDrawable)?.stop()
    }

    private fun String.toUriOrNull(): Uri? = runCatching { Uri.parse(this) }.getOrNull()
}
