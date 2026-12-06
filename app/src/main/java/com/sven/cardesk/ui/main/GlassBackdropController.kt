package com.sven.cardesk.ui.main

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.os.Handler
import android.os.Looper
import android.view.View
import com.sven.cardesk.databinding.ActivityMainBinding
import com.sven.cardesk.widget.GlassView
import kotlin.math.max

/**
 * 桌面磨砂玻璃底图控制器。
 *
 * 状态栏 / 操作栏 / 窗口的 GlassView 共用同一张当前桌面背景快照，
 * 图片、视频帧与遮罩变化后由这里统一重建，避免各模块重复截图。
 */
class GlassBackdropController(
    private val binding: ActivityMainBinding
) {

    private val handler = Handler(Looper.getMainLooper())
    private val glassBitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var windowGlasses: List<GlassView> = emptyList()
    private var dockGlass: GlassView? = null
    private var topBarGlass: GlassView? = null
    private var backdrop: Bitmap? = null
    private var refreshScheduled = false

    private val refreshRunnable = Runnable { performRefresh() }

    fun setWindowGlasses(glasses: List<GlassView>): Boolean {
        if (windowGlasses == glasses) return false
        windowGlasses = glasses
        return true
    }

    fun setDockGlass(glass: GlassView) {
        dockGlass = glass
    }

    fun setTopBarGlass(glass: GlassView) {
        topBarGlass = glass
    }

    /**
     * 合并同一帧内的多次刷新请求，避免返回首页时重复创建全屏 Bitmap 阻塞主线程。
     */
    fun refresh() {
        if (refreshScheduled) return
        refreshScheduled = true
        handler.post(refreshRunnable)
    }

    private fun performRefresh() {
        refreshScheduled = false
        val glasses = buildList {
            addAll(windowGlasses)
            dockGlass?.let { add(it) }
            topBarGlass?.let { add(it) }
        }
        if (glasses.isEmpty()) return

        val root = binding.mainRoot
        val width = root.width
        val height = root.height
        if (width <= 0 || height <= 0) return

        // 磨砂玻璃会做高斯模糊，底图无需全分辨率；半分辨率可显著降低
        // 全屏 Bitmap 的内存占用与视频背景刷新时的分配 / 绘制开销。
        val bitmapWidth = (width * BACKDROP_SCALE).toInt().coerceAtLeast(1)
        val bitmapHeight = (height * BACKDROP_SCALE).toInt().coerceAtLeast(1)
        val reusable = backdrop?.takeIf {
            it.width == bitmapWidth && it.height == bitmapHeight && !it.isRecycled
        }
        val bitmap = reusable ?: runCatching {
            Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return

        val canvas = Canvas(bitmap)
        // 复用同一张底图，避免视频背景刷新时反复分配全屏 Bitmap。
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.scale(
            bitmapWidth.toFloat() / width,
            bitmapHeight.toFloat() / height
        )
        root.background?.let { background ->
            background.setBounds(0, 0, width, height)
            background.draw(canvas)
        }
        if (binding.backgroundImage.visibility == View.VISIBLE) {
            binding.backgroundImage.draw(canvas)
        }
        if (binding.backgroundVideo.visibility == View.VISIBLE) {
            binding.backgroundVideo.snapshot(bitmapWidth, bitmapHeight)?.let { frame ->
                drawCover(canvas, frame, width, height)
            }
        }
        binding.backgroundScrim.draw(canvas)
        glasses.forEach { it.setBackdrop(bitmap) }

        val previous = backdrop
        backdrop = bitmap
        if (previous != null && previous !== bitmap) {
            handler.postDelayed({ previous.recycle() }, 1_000L)
        }
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        refreshScheduled = false
        backdrop?.recycle()
        backdrop = null
        windowGlasses = emptyList()
        dockGlass = null
        topBarGlass = null
    }

    private fun drawCover(canvas: Canvas, bitmap: Bitmap, width: Int, height: Int) {
        if (bitmap.width <= 0 || bitmap.height <= 0) return
        val scale = max(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
        val dx = (width - bitmap.width * scale) / 2f
        val dy = (height - bitmap.height * scale) / 2f
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        canvas.drawBitmap(bitmap, matrix, glassBitmapPaint)
    }

    private companion object {
        const val BACKDROP_SCALE = 0.5f
    }
}
