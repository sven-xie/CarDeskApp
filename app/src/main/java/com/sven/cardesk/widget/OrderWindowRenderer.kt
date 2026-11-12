package com.sven.cardesk.widget

import android.view.Surface
import com.sven.cardesk.orderassistant.OcrFrame

/**
 * [AppWindowHostView] 使用的最小渲染器契约。
 *
 * 存在两种实现：
 *  - [WindowGlRenderer]：原有的自包含 GL 渲染器（roiHash + OCR 截图）。
 */
interface OrderWindowRenderer {

    fun isRunning(): Boolean

    fun setListener(value: WindowGlRenderer.Listener?)

    fun setRoi(left: Float, top: Float, right: Float, bottom: Float)

    /**
     * 是否已经渲染过至少一帧。
     * 首帧成功判定（TextureView.onSurfaceTextureUpdated）会参考该状态。
     */
    fun hasContentState(): Boolean = false

    /**
     * 当前画面是否仍被判定为黑屏 / 空白。
     * 仅 GL 渲染路径可以给出结论，直接 Surface 路径由上层采样位图判断。
     */
    fun isContentBlack(): Boolean = false

    /**
     * 开始渲染 [output]，并返回虚拟屏必须绘制到的 surface；
     * 若 GL 不可用则返回 null。
     */
    fun start(
        output: Surface,
        width: Int,
        height: Int,
        initialListener: WindowGlRenderer.Listener?
    ): Surface?

    fun resize(width: Int, height: Int)

    fun stop()

    fun captureOcrFrame(fullPage: Boolean): OcrFrame?
}