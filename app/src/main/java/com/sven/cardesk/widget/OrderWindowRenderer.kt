package com.sven.cardesk.widget

import android.view.Surface
import com.sven.cardesk.order.AffineMatrix
import com.sven.cardesk.orderassistant.OcrFrame
import com.sven.cardesk.orderassistant.OrderOcrHelper

/**
 * 一帧虚拟屏画面到窗口的完整映射，字段与 CarPhoneExtention
 * `NewDisplayCapture.prepare()/start()` 保持一致：
 *
 * - [inputWidth]/[inputHeight]：虚拟屏物理 buffer 尺寸（`physicalSize`），
 *   SurfaceTexture 按该尺寸接收画面；
 * - [contentWidth]/[contentHeight]：过滤后的逻辑画面尺寸（`videoSize`），
 *   ROI 哈希 / OCR / 触摸坐标都以它为基准；
 * - [outputWidth]/[outputHeight]：窗口 TextureView buffer 尺寸；
 * - [displayTransform]：`NewDisplayCapture.displayTransform`，把逻辑画面 UV
 *   映射到虚拟屏物理 buffer UV（处理显示旋转）；
 * - [userMatrix]：`displayTransform × 窗口 contain 映射` 的 4x4 列主序矩阵，
 *   直接传给 AffineOpenGLFilter 风格的 shader（`tex_matrix * user_matrix`）。
 */
data class WindowRenderMapping(
    val inputWidth: Int,
    val inputHeight: Int,
    val contentWidth: Int,
    val contentHeight: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val displayTransform: AffineMatrix,
    val userMatrix: FloatArray
)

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
     *
     * <p>[mapping] 与 NewDisplayCapture 的 `physicalSize / videoSize /
     * displayTransform` 一一对应：输入纹理按物理 buffer 尺寸接收，shader 先做
     * 显示旋转，再按 contain 映射到窗口 buffer。</p>
     */
    fun start(
        output: Surface,
        mapping: WindowRenderMapping,
        initialListener: WindowGlRenderer.Listener?
    ): Surface?

    /** 窗口尺寸 / 虚拟屏尺寸 / 显示旋转变化后重新计算 GL 映射。 */
    fun resize(mapping: WindowRenderMapping)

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
