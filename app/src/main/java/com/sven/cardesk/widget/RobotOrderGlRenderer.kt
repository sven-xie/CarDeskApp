//package com.sven.cardesk.widget
//
//import android.util.Log
//import android.view.MotionEvent
//import android.view.Surface
//import com.sven.cardesk.order.AffineMatrix
//import com.sven.cardesk.order.AffineOpenGLFilter
//import com.sven.cardesk.order.OpenGLRunner
//import com.sven.cardesk.order.PhonePushVideoInfo
//import com.sven.cardesk.order.RemoteAdbManager
//import com.sven.cardesk.order.Size
//import com.sven.cardesk.order.TouchHelper
//import com.sven.cardesk.orderassistant.OcrFrame
//
///**
// * 基于复制而来的 CarPhoneExtention [OpenGLRunner] 实现的 [OrderWindowRenderer]。
// *
// * 虚拟屏渲染到 [start] 返回的 surface；[OpenGLRunner] 负责显示该内容，
// * 并运行底部 ROI 变化检测，用于驱动 `RemoteRobotOrderHelper` 截图 + OCR。
// */
//class RobotOrderGlRenderer(
//    private val windowUUID: Int,
//    private val packageNameProvider: () -> String?,
//    private val displayIdProvider: () -> Int,
//    private val touchInjector: (event: MotionEvent) -> Unit
//) : OrderWindowRenderer {
//
//    private var runner: OpenGLRunner? = null
//    private var info: PhonePushVideoInfo? = null
//
//    @Volatile
//    private var running = false
//
//    override fun isRunning(): Boolean = running
//
//    override fun setListener(value: WindowGlRenderer.Listener?) {
//        // 检测/OCR/决策由 RemoteRobotOrderHelper 内部驱动。
//    }
//
//    override fun setRoi(left: Float, top: Float, right: Float, bottom: Float) {
//        // 复制而来的处理管线会自行校准底部 ROI。
//    }
//
//    override fun start(
//        output: Surface,
//        width: Int,
//        height: Int,
//        initialListener: WindowGlRenderer.Listener?
//    ): Surface? {
//        if (running) return null
//        val packageName = packageNameProvider()
//        if (packageName.isNullOrBlank() || width <= 0 || height <= 0) return null
//        return try {
//            val videoInfo = PhonePushVideoInfo()
//            videoInfo.pkgActName = packageName
//            videoInfo.windowUUID = windowUUID
//            videoInfo.displayId = displayIdProvider()
//            videoInfo.videoPushWidth = width
//            videoInfo.videoPushHeight = height
//
//            val glRunner = OpenGLRunner(AffineOpenGLFilter(AffineMatrix.IDENTITY))
//            glRunner.setPhonePushVideoInfo(videoInfo)
//            videoInfo.setOpenGLRunner(glRunner)
//            RemoteAdbManager.getInstance().phonePushVideoInfoMap[windowUUID] = videoInfo
//            TouchHelper.setTouchInjector(windowUUID) { event -> touchInjector(event) }
//
//            val input = glRunner.start(Size(width, height), Size(width, height), output)
//            runner = glRunner
//            info = videoInfo
//            running = true
//            input
//        } catch (t: Throwable) {
//            Log.w(TAG, "RobotOrderGlRenderer start failed", t)
//            stop()
//            null
//        }
//    }
//
//    override fun resize(width: Int, height: Int) {
//        if (width <= 0 || height <= 0) return
//        info?.videoPushWidth = width
//        info?.videoPushHeight = height
//        runner?.resize(width, height)
//    }
//
//    override fun stop() {
//        running = false
//        runCatching { runner?.stopAndRelease() }
//        runCatching { runner?.quit() }
//        runner = null
//        info?.let { RemoteAdbManager.getInstance().phonePushVideoInfoMap.remove(windowUUID) }
//        info = null
//        TouchHelper.setTouchInjector(windowUUID, null)
//    }
//
//    override fun captureOcrFrame(fullPage: Boolean): OcrFrame? = null
//
//    private companion object {
//        const val TAG = "RobotOrderGlRenderer"
//    }
//}