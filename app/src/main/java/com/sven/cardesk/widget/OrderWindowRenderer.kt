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

    fun captureOcrFrame(fullPage: Boolean): OcrFrame?
    fun orderRoiHashResult(): OrderOcrHelper.RoiHashResult?
}