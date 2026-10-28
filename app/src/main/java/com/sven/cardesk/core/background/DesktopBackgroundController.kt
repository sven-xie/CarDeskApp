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

    fun apply(preferences: DesktopPreferences) {
        val uri = preferences.backgroundUri?.toUriOrNull()
        when {
            uri == null -> {
                AppLog.i("DesktopBackgroundController 未设置自定义背景，使用默认背景")
                showDefault()
            }
            preferences.backgroundType == DesktopPreferences.BackgroundType.VIDEO -> {
                AppLog.i("DesktopBackgroundController 切换为视频背景")
                showVideo(uri)
            }
            else -> {
                AppLog.i("DesktopBackgroundController 切换为图片背景")
                showImage(uri)
            }
        }
        scrim.visibility = View.VISIBLE
    }

    fun showDefault() {
        AppLog.i("DesktopBackgroundController 恢复默认背景")
        stopVideo()
        stopAnimatedImage()
        imageView.setImageResource(R.drawable.main_default_bg_1)
        imageView.visibility = View.VISIBLE
        videoView.visibility = View.GONE
    }

    fun release() {
        AppLog.i("DesktopBackgroundController 释放背景资源")
        stopVideo()
        stopAnimatedImage()
    }

    private fun showImage(uri: Uri) {
        stopVideo()
        stopAnimatedImage()
        imageView.visibility = View.VISIBLE
        videoView.visibility = View.GONE
        try {
            val drawable: Drawable = ImageDecoder.decodeDrawable(
                ImageDecoder.createSource(context.contentResolver, uri)
            ) { decoder, _, _ ->
                // GlassView 会把背景捕获成软件 Bitmap，
                // 硬件 Bitmap 无法绘制到该 Canvas 上。
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            imageView.setImageDrawable(drawable)
            if (drawable is AnimatedImageDrawable) {
                drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                imageView.post { drawable.start() }
            }
            AppLog.i("DesktopBackgroundController 图片背景加载成功")
        } catch (error: Exception) {
            AppLog.w("DesktopBackgroundController 图片背景解码失败：${error.message}")
            showDefault()
        }
    }

    private fun showVideo(uri: Uri) {
        stopAnimatedImage()
        imageView.setImageDrawable(null)
        imageView.visibility = View.GONE
        videoView.visibility = View.VISIBLE
        try {
            videoView.setVideoUri(uri)
            AppLog.i("DesktopBackgroundController 视频背景加载成功")
        } catch (error: Exception) {
            AppLog.w("DesktopBackgroundController 视频背景播放失败：${error.message}")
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
