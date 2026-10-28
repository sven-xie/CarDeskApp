package com.sven.cardesk.widget

import android.view.Surface
import com.sven.cardesk.orderassistant.OcrFrame

/**
 * [AppWindowHostView] 使用的最小渲染器契约。
 *
 * 存在两种实现：
 *  - [WindowGlRenderer]：原有的自包含 GL 渲染器（roiHash + OCR 截图）。
 *  - [RobotOrderGlRenderer]：驱动复制而来的 CarPhoneExtention `OpenGLRunner` + 检测。
 */
interface OrderWindowRenderer {

    fun isRunning(): Boolean

    fun setListener(value: WindowGlRenderer.Listener?)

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
}