package com.sven.cardesk.widget

import android.view.Surface
import com.sven.cardesk.orderassistant.OcrFrame
import com.sven.cardesk.orderassistant.OrderOcrHelper

/**
 * [AppWindowHostView] 使用的最小渲染器契约。
 *
 * 存在两种实现：
 *  - [WindowGlRenderer]：原有的自包含 GL 渲染器（roiHash + OCR 截图）。
 */
interface OrderWindowRenderer {

    fun isRunning(): Boolean

    fun setListener(value: WindowGlRenderer.Listener?)

    /** 第一帧渲染完成后回调；用于启动流程确认页面真正显示。 */
    fun setFirstFrameListener(listener: (() -> Unit)?)

    fun setRoi(left: Float, top: Float, right: Float, bottom: Float)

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

    /**
     * 截取一帧用于 OCR。
     *
     * @param expandRatio 未识别到 type 时放大截图区域的比例：截图高度上下各扩展
     *        `原截图高度 * expandRatio`，总高度变为原来的 `1 + 2 * expandRatio` 倍
     *        （向下最多扩展到窗口最底部）。0 表示不放大。
     */
    fun captureOcrFrame(fullPage: Boolean, expandRatio: Float = 0f): OcrFrame?
    fun orderRoiHashResult(): OrderOcrHelper.RoiHashResult?
}