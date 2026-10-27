package com.sven.cardesk.widget

import android.view.Surface
import com.sven.cardesk.orderassistant.OcrFrame

/**
 * Minimal renderer contract used by [AppWindowHostView].
 *
 * Two implementations exist:
 *  - [WindowGlRenderer]: the original self-contained GL renderer (roiHash + OCR capture).
 *  - [RobotOrderGlRenderer]: drives the copied CarPhoneExtention `OpenGLRunner` + detection.
 */
interface OrderWindowRenderer {

    fun isRunning(): Boolean

    fun setListener(value: WindowGlRenderer.Listener?)

    fun setRoi(left: Float, top: Float, right: Float, bottom: Float)

    /**
     * Starts rendering [output] and returns the surface the virtual display must draw into,
     * or null if GL is unavailable.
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