package com.sven.cardesk.widget.host

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ViewAppWindowContentBinding
import com.sven.cardesk.orderassistant.OcrFrame
import com.sven.cardesk.orderassistant.OrderOcrHelper
import com.sven.cardesk.orderassistant.RobotOrderBridge
import com.sven.cardesk.superserver.ShizukuApiHelper
import com.sven.cardesk.userservice.UserServiceClient
import com.sven.cardesk.widget.OrderWindowRenderer
import com.sven.cardesk.widget.WindowGlRenderer
import com.sven.cardesk.widget.WindowLayoutSpec
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 虚拟屏 / 渲染层。
 *
 * <p>负责窗口虚拟屏的完整生命周期：TextureView Surface 绑定、VirtualDisplay
 * 创建 / 释放 / resize、GL 渲染器与 ROI 哈希、TextureView 变换矩阵、屏幕方向
 * 监听。启动流程与 UI 展示不在这里处理，通过 [Callbacks] 回调给上层。</p>
 */
class WindowDisplayController(
    private val context: Context,
    private val hostView: FrameLayout,
    private val binding: ViewAppWindowContentBinding,
    private val preferences: DesktopPreferences,
    private val mainHandler: Handler,
    private val isAppRequested: () -> Boolean,
    private val isServerRestartPending: () -> Boolean,
    private val isAppRunning: () -> Boolean,
    private val callbacks: Callbacks,
) {

    interface Callbacks {
        /** 虚拟屏创建成功，上层可以继续启动目标应用。 */
        fun onDisplayCreated(displayId: Int, width: Int, height: Int)

        /** 虚拟屏创建失败，上层决定重试或恢复。 */
        fun onDisplayCreateFailed()

        /** 虚拟屏尺寸真正变化，接单助手需要重置识别逻辑。 */
        fun onDisplaySizeChanged(oldWidth: Int, oldHeight: Int, width: Int, height: Int)

        /** 虚拟屏已释放，上层需要复位“当前运行应用”等状态。 */
        fun onDisplayReleased(displayId: Int)

        /** 虚拟屏尺寸同步给系统任务（节流由上层决定）。 */
        fun onDisplayResized(displayId: Int, width: Int, height: Int)

        /** 虚拟屏方向变化。 */
        fun onWindowOrientationChanged(landscape: Boolean)
    }

    private val displayManager =
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val displayCreateExecutor = Executors.newSingleThreadExecutor()

    var virtualDisplayDisplayId: Int = -1
        private set

    var displayWidth: Int = 0
        private set

    var displayHeight: Int = 0
        private set

    var hostWidth: Int = 0
        private set

    var hostHeight: Int = 0
        private set

    var renderer: OrderWindowRenderer? = null
        private set

    var isResizeDeferred: Boolean = false
        private set

    val hasOutputSurface: Boolean
        get() = outputSurface != null

    val isWindowLandscape: Boolean
        get() = windowLandscape

    /**
     * 注入触摸时的速度补偿系数。
     *
     * <p>窗口里的虚拟屏按窗口像素创建，density 为了让内容铺满 360dp 会落在
     * 160~420dpi。Android 的惯性滑动（OverScroller / VelocityTracker）按
     * **像素/秒** 计算，density 越低，同样的手指速度换算出的像素速度越小，
     * 松手后的惯性距离就越短；窗口越小越明显。</p>
     *
     * <p>这里按“等效 420dpi 手机”补偿：对拖动部分把事件时间压缩
     * [touchVelocityGain] 倍，目标 App 算出的甩动速度随之放大，惯性距离按
     * 平方增长。点击 / 长按不受影响（只压缩拖动阶段的时间增量）。</p>
     */
    val touchVelocityGain: Float
        get() {
            val density = virtualDisplayDensity
            if (density <= 0) return 1f
            return sqrt(REFERENCE_TOUCH_DENSITY_DPI / density.toFloat())
                .coerceIn(1f, MAX_TOUCH_VELOCITY_GAIN)
        }

    /** 区分“点击 / 长按”和“拖动”的位移阈值，约 8dp（虚拟屏像素）。 */
    val touchDragSlopPx: Float
        get() {
            val density = if (virtualDisplayDensity > 0) virtualDisplayDensity else 160
            return 8f * density / 160f
        }

    /**
     * 触摸注入连续被系统丢弃、补发 CANCEL 也无效时的回调。
     *
     * <p>由窗口层把当前应用重新带回该虚拟屏前台，让系统重建输入焦点 /
     * 触摸状态。回调由 [notifyTouchInjectionStuck] 从注入线程切回主线程。</p>
     */
    var onTouchInjectionStuck: (() -> Unit)? = null

    /** 注入线程发现 display 触摸卡死时调用，切回主线程通知窗口层恢复。 */
    fun notifyTouchInjectionStuck() {
        mainHandler.post {
            onTouchInjectionStuck?.invoke()
        }
    }

    private var creatingVirtualDisplay = false
    private var displayCreateGeneration = 0
    private var outputSurface: Surface? = null
    private var virtualDisplaySurface: Surface? = null
    private var virtualDisplayDensity = 0
    private var windowLandscape = false

    private var textureScale = 1f
    private var textureOffsetX = 0f
    private var textureOffsetY = 0f

    @Volatile
    private var orderHashListener: ((OrderOcrHelper.RoiHashResult) -> Unit)? = null

    /** 启动流程使用：虚拟屏输出出现新帧后回调一次。 */
    @Volatile
    private var firstFrameListener: (() -> Unit)? = null

    @Volatile
    private var frameSeenSinceReset = false

    @Volatile
    private var surfaceRecreateRetryCount = 0

    @Volatile
    private var hashRoiLeft = 0f

    @Volatile
    private var hashRoiTop = 0.8f

    @Volatile
    private var hashRoiRight = 1f

    @Volatile
    private var hashRoiBottom = 1f

    private var displayListenerRegistered = false
    private var orientationCheckRunnable: Runnable? = null
    private var lastOrientationChangeAt = 0L

    init {
        binding.appTexture.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surfaceTexture: SurfaceTexture,
                    width: Int,
                    height: Int
                ) {
                    handleSurfaceAvailable(surfaceTexture, width, height)
                }

                override fun onSurfaceTextureSizeChanged(
                    surfaceTexture: SurfaceTexture,
                    width: Int,
                    height: Int
                ) {
                    hostWidth = width
                    hostHeight = height
                    if (isResizeDeferred) return
                    updateSurfaceBufferSize()
                    resizeVirtualDisplay(width, height)
                }

                override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                    releaseVirtualDisplay()
                    outputSurface?.release()
                    outputSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
                    notifyFrame()
                }
            }
    }

    // ------------------------------------------------------------------ 生命周期

    fun onAttachedToWindow() {
        registerDisplayListener()
        scheduleDisplayOrientationCheck()
        val textureView = binding.appTexture
        if (!textureView.isAvailable || outputSurface != null) return
        if (hostView.width <= 0 || hostView.height <= 0) return
        val surfaceTexture = textureView.surfaceTexture ?: return
        hostWidth = hostView.width
        hostHeight = hostView.height
        updateSurfaceBufferSize()
        renderer?.stop()
        renderer = null
        virtualDisplaySurface = null
        outputSurface = Surface(surfaceTexture)
        if (isAppRequested() && !isResizeDeferred && !isServerRestartPending()) {
            createVirtualDisplay()
        }
    }

    fun onDetachedFromWindow() {
        unregisterDisplayListener()
        // releaseVirtualDisplay() 内部会先补发 CANCEL，清掉残留的按下状态。
        releaseVirtualDisplay()
        outputSurface?.release()
        outputSurface = null
    }

    /** 宿主 View 尺寸变化（包含首次布局）。 */
    fun onHostSizeChanged(width: Int, height: Int) {
        hostWidth = width
        hostHeight = height
        if (isResizeDeferred) return
        updateSurfaceBufferSize()
    }

    /** 宿主 View 布局稳定后：按需创建 / 调整虚拟屏。 */
    fun onHostLayoutSettled(width: Int, height: Int) {
        if (isResizeDeferred) return
        if (virtualDisplayDisplayId <= 0 &&
            outputSurface != null &&
            isAppRequested() &&
            !isServerRestartPending() &&
            width > 0 &&
            height > 0
        ) {
            createVirtualDisplay()
        } else {
            resizeVirtualDisplay(width, height)
        }
    }

    fun setResizeDeferred(deferred: Boolean) {
        isResizeDeferred = deferred
        if (deferred && virtualDisplayDisplayId > 0) {
            binding.appTexture.visibility = View.INVISIBLE
        }
    }

    /** resize 过渡结束后恢复内容：创建新虚拟屏或同步尺寸。 */
    fun onResizeDeferredEnded(width: Int, height: Int) {
        if (virtualDisplayDisplayId <= 0 &&
            outputSurface != null &&
            isAppRequested() &&
            !isServerRestartPending() &&
            width > 0 &&
            height > 0
        ) {
            createVirtualDisplay()
            return
        }
        resizeVirtualDisplay(width, height)
        if (virtualDisplayDisplayId > 0 && isAppRunning()) {
            binding.appTexture.visibility = View.VISIBLE
        }
        AppLog.logI(
            "AppWindowHostView resize 完成 ${width}x$height " +
                    "displayId=$virtualDisplayDisplayId"
        )
    }

    /**
     * 开始一次“等待首帧”的启动校验。
     *
     * 必须在 startActivity 前调用 [resetFrameSignal]，把之前虚拟屏的黑帧 / 启动占位帧
     * 排除掉；startActivity 成功后调用本方法，下一帧到达即视为页面已开始输出。
     */
    fun resetFrameSignal() {
        firstFrameListener = null
        frameSeenSinceReset = false
        // 重新武装渲染器的首帧回调。WindowGlRenderer 的 firstFrameReported 只在
        // 设置监听时重置；如果不重新设置，虚拟屏创建阶段的黑帧会把标志位用掉，
        // 应用真正出画面时反而收不到回调。
        renderer?.setFirstFrameListener { notifyFrame() }
    }

    fun expectFirstFrame(listener: (() -> Unit)?) {
        if (listener == null) {
            firstFrameListener = null
            renderer?.setFirstFrameListener(null)
            return
        }
        firstFrameListener = listener
        renderer?.setFirstFrameListener { notifyFrame() }
        if (frameSeenSinceReset) {
            dispatchFirstFrame()
        }
    }

    private fun notifyFrame() {
        frameSeenSinceReset = true
        if (firstFrameListener != null) {
            dispatchFirstFrame()
        }
    }

    private fun dispatchFirstFrame() {
        val callback = firstFrameListener ?: return
        firstFrameListener = null
        renderer?.setFirstFrameListener(null)
        mainHandler.post { callback.invoke() }
    }

    private fun handleSurfaceAvailable(
        surfaceTexture: SurfaceTexture,
        width: Int,
        height: Int
    ) {
        hostWidth = width
        hostHeight = height
        val newSurface = Surface(surfaceTexture)
        val activeDisplayId = virtualDisplayDisplayId
        if (activeDisplayId > 0) {
            val display = displayManager.getDisplay(activeDisplayId)
            if (display == null || !display.isValid) {
                // TextureView 的 Surface 被系统重建时，旧 VirtualDisplay
                // 仍指向已经释放的 Surface，会表现为黑屏 / 启动校验失败。
                // 这里优先把新 Surface 重新绑定到现有虚拟屏，避免必须
                // 关闭窗口再重新打开才能恢复。
                AppLog.logW(
                    "AppWindowHostView 虚拟屏已失效 displayId=$activeDisplayId，重建"
                )
                val oldSurface = outputSurface
                outputSurface = newSurface
                if (oldSurface !== newSurface) oldSurface?.release()
                updateSurfaceBufferSize()
                releaseVirtualDisplay()
                if (isAppRequested() && !isResizeDeferred && !isServerRestartPending()) {
                    createVirtualDisplay()
                }
                return
            }
            rebindOutputSurface(newSurface, activeDisplayId)
            return
        }
        updateSurfaceBufferSize()
        renderer?.stop()
        renderer = null
        virtualDisplaySurface = null
        outputSurface?.release()
        outputSurface = newSurface
        // 虚拟屏创建成功后，创建回调会继续启动应用。
        if (isAppRequested() && !isResizeDeferred && !isServerRestartPending()) {
            createVirtualDisplay()
        }
    }

    // ------------------------------------------------------------------ 虚拟屏

    fun createVirtualDisplay() {
        if (creatingVirtualDisplay || virtualDisplayDisplayId > 0) return
        val displaySurface = outputSurface ?: return
        val targetWidth = if (hostWidth > 0) hostWidth else hostView.width
        val targetHeight = if (hostHeight > 0) hostHeight else hostView.height
        if (targetWidth <= 0 || targetHeight <= 0) return
        val oldWidth = displayWidth
        val oldHeight = displayHeight
        displayWidth = targetWidth
        displayHeight = targetHeight
        updateSurfaceBufferSize()
        virtualDisplayDensity = displayDensityDpi(targetWidth, targetHeight)
        val width = targetWidth
        val height = targetHeight
        val density = virtualDisplayDensity
        val name = "MyCarDesk-window-${hashCode()}"

        // 每个窗口一个 GL 渲染器：superServer 创建的虚拟屏写入渲染器的
        // SurfaceTexture，GL 线程将其渲染到 TextureView 并计算 roiHash。
        val activeRenderer = renderer ?: createRenderer().also { renderer = it }
        activeRenderer.setRoi(hashRoiLeft, hashRoiTop, hashRoiRight, hashRoiBottom)
        activeRenderer.setFirstFrameListener { notifyFrame() }
        val currentListener = orderHashListener
        val glInputSurface = activeRenderer.start(
            displaySurface,
            width,
            height,
            currentListener?.let { callback -> toGlListener(callback) }
        )
        val surface: Surface
        if (glInputSurface != null) {
            virtualDisplaySurface = glInputSurface
            surface = glInputSurface
        } else {
            // 该 ROM 上 GL 不可用；保留旧的直接 TextureView 路径。
            renderer = null
            virtualDisplaySurface = null
            surface = displaySurface
        }

        creatingVirtualDisplay = true
        val generation = ++displayCreateGeneration
        displayCreateExecutor.execute {
            // 排队期间窗口可能已经关闭 / 重建，旧任务直接放弃，
            // 避免浪费一次最长 8 秒的 Binder 等待并阻塞新任务。
            if (generation != displayCreateGeneration) {
                return@execute
            }
            // 唯一创建入口：superServer 进程中的 UserService。
            var createdDisplayId = -1
            val displayId = runCatching {
                UserServiceClient.createVirtualDisplay(
                    context,
                    name, width, height, density, surface
                )
            }.onFailure {
                Log.w(TAG, "UserService createVirtualDisplay failed ", it)
            }.getOrDefault(-1)
            if (displayId > 0) {
                createdDisplayId = displayId
                Log.i(TAG, "Created virtual display via superServer displayId=$displayId")
            }

            mainHandler.post {
                handleDisplayCreateResult(
                    generation = generation,
                    createdDisplayId = createdDisplayId,
                    displaySurface = displaySurface,
                    name = name,
                    width = width,
                    height = height,
                    oldWidth = oldWidth,
                    oldHeight = oldHeight
                )
            }
        }
    }

    private fun handleDisplayCreateResult(
        generation: Int,
        createdDisplayId: Int,
        displaySurface: Surface,
        name: String,
        width: Int,
        height: Int,
        oldWidth: Int,
        oldHeight: Int
    ) {
        // 必须先判断 generation：旧任务的回调不能把新任务刚设置的
        // creatingVirtualDisplay 清成 false，否则启动重试会误判为“没有
        // 在创建”并提前报错，用户只能关闭窗口再重新打开。
        if (generation != displayCreateGeneration) {
            if (createdDisplayId > 0) {
                UserServiceClient.releaseVirtualDisplay(createdDisplayId)
            }
            return
        }
        creatingVirtualDisplay = false
        if (createdDisplayId <= 0) {
            renderer?.stop()
            renderer = null
            virtualDisplaySurface = null
            AppLog.logW(
                "AppWindowHostView 创建虚拟屏失败 name=$name ${width}x$height"
            )
            callbacks.onDisplayCreateFailed()
            return
        }

        // 创建期间窗口可能已经 detach / 重新绑定，释放服务端刚创建的分屏。
        if (!hostView.isAttachedToWindow || outputSurface !== displaySurface) {
            UserServiceClient.releaseVirtualDisplay(createdDisplayId)
            // Surface 在创建过程中被重建时，旧 display 已经不能继续使用。
            // 只要窗口仍然挂载且应用仍被请求，就自动用新的 Surface 再创建一次；
            // 否则会停留在“虚拟屏已释放、也没有新创建任务”的空白状态。
            if (hostView.isAttachedToWindow && outputSurface != null &&
                isAppRequested() && !isResizeDeferred && !isServerRestartPending()
            ) {
                if (surfaceRecreateRetryCount < MAX_SURFACE_RECREATE_RETRY) {
                    surfaceRecreateRetryCount++
                    AppLog.logW(
                        "AppWindowHostView 虚拟屏创建期间 Surface 已重建，" +
                                "自动重建第 ${surfaceRecreateRetryCount} 次"
                    )
                    mainHandler.post { createVirtualDisplay() }
                } else {
                    surfaceRecreateRetryCount = 0
                    AppLog.logW("AppWindowHostView Surface 反复重建，放弃创建虚拟屏")
                    callbacks.onDisplayCreateFailed()
                }
            }
            return
        }

        surfaceRecreateRetryCount = 0
        virtualDisplayDisplayId = createdDisplayId
        updateSurfaceBufferSize()
        val currentWidth = if (hostWidth > 0) hostWidth else hostView.width
        val currentHeight = if (hostHeight > 0) hostHeight else hostView.height
        if (currentWidth > 0 && currentHeight > 0 &&
            (currentWidth != width || currentHeight != height)
        ) {
            resizeVirtualDisplay(currentWidth, currentHeight)
        }
        AppLog.logI(
            "AppWindowHostView 创建虚拟屏成功 name=$name ${width}x$height " +
                    "displayId=$createdDisplayId"
        )
        scheduleDisplayOrientationCheck()
        notifyDisplaySizeChanged(oldWidth, oldHeight, width, height)
        callbacks.onDisplayCreated(createdDisplayId, width, height)
    }

    fun resizeVirtualDisplay(width: Int, height: Int) {
        if (isResizeDeferred || width <= 0 || height <= 0) return
        val displayId = virtualDisplayDisplayId
        if (displayId <= 0) return
        val oldWidth = displayWidth
        val oldHeight = displayHeight
        displayWidth = width
        displayHeight = height
        updateSurfaceBufferSize()
        renderer?.resize(width, height)
        virtualDisplayDensity = displayDensityDpi(width, height)
        UserServiceClient.resizeVirtualDisplay(displayId, width, height, virtualDisplayDensity)
        callbacks.onDisplayResized(displayId, width, height)
        notifyDisplaySizeChanged(oldWidth, oldHeight, width, height)
    }

    /** 虚拟屏尺寸真正变化后，通知上层重置该窗口的识别逻辑。 */
    private fun notifyDisplaySizeChanged(
        oldWidth: Int,
        oldHeight: Int,
        width: Int,
        height: Int
    ) {
        if (oldWidth <= 0 || oldHeight <= 0) return
        if (oldWidth == width && oldHeight == height) return
        callbacks.onDisplaySizeChanged(oldWidth, oldHeight, width, height)
    }

    /**
     * TextureView Surface 被系统重建，但虚拟屏仍然有效时：
     * 重启 GL 渲染器并把新的输入 Surface 重新挂到虚拟屏上。
     *
     * <p>不能只释放旧 Surface 而不更新 VirtualDisplay，否则虚拟屏会继续向
     * 已销毁的 Surface 合成，窗口表现为黑屏，最后被启动校验误判为失败。</p>
     */
    private fun rebindOutputSurface(newSurface: Surface, displayId: Int) {
        val width = if (displayWidth > 0) displayWidth else hostWidth
        val height = if (displayHeight > 0) displayHeight else hostHeight
        val oldSurface = outputSurface
        renderer?.stop()
        renderer = null
        virtualDisplaySurface = null
        outputSurface = newSurface
        updateSurfaceBufferSize()
        if (oldSurface !== newSurface) oldSurface?.release()

        if (width <= 0 || height <= 0) {
            UserServiceClient.setVirtualDisplaySurface(displayId, newSurface)
            return
        }

        val listener = orderHashListener?.let { callback -> toGlListener(callback) }
        val newRenderer = createRenderer()
        newRenderer.setRoi(hashRoiLeft, hashRoiTop, hashRoiRight, hashRoiBottom)
        newRenderer.setFirstFrameListener { notifyFrame() }
        val glInputSurface = runCatching {
            newRenderer.start(newSurface, width, height, listener)
        }.onFailure {
            Log.w(TAG, "Unable to restart GL renderer for new surface", it)
        }.getOrNull()
        if (glInputSurface != null) {
            renderer = newRenderer
            virtualDisplaySurface = glInputSurface
            UserServiceClient.setVirtualDisplaySurface(displayId, glInputSurface)
        } else {
            runCatching { newRenderer.stop() }
            renderer = null
            virtualDisplaySurface = null
            UserServiceClient.setVirtualDisplaySurface(displayId, newSurface)
        }
        AppLog.logI(
            "AppWindowHostView 已重新绑定 TextureView Surface displayId=$displayId " +
                    "${width}x$height gl=${glInputSurface != null}"
        )
    }

    // ------------------------------------------------------------------ 释放

    fun releaseVirtualDisplay() {
        if (windowLandscape) {
            windowLandscape = false
            AppLog.logI("AppWindowHostView 释放虚拟屏前恢复竖屏")
            callbackOrientationChanged(false)
        }
        val releaseDisplayId = virtualDisplayDisplayId
        if (releaseDisplayId > 0) {
            // 手势进行到一半时窗口被切换 / 移除：目标应用会一直停留在“按下”
            // 状态，后续第一次点击会被忽略，这里主动补一个 CANCEL。
            ShizukuApiHelper.cancelTouch(releaseDisplayId)
            // 唯一销毁入口：superServer 进程中的 UserService。
            UserServiceClient.releaseVirtualDisplay(releaseDisplayId)
        }
        displayCreateGeneration++
        virtualDisplayDisplayId = -1
        creatingVirtualDisplay = false
        renderer?.stop()
        renderer = null
        virtualDisplaySurface = null
        virtualDisplayDensity = 0
        displayWidth = 0
        displayHeight = 0
        firstFrameListener = null
        frameSeenSinceReset = false
        cancelOrientationCheck()
        updateSurfaceBufferSize()
        callbacks.onDisplayReleased(releaseDisplayId)
        AppLog.logI("AppWindowHostView 释放虚拟屏 displayId=$releaseDisplayId")
    }

    /**
     * MySuperServer Binder 断开：旧 VirtualDisplay 已随 UserService 进程销毁，
     * 这里只复位本地状态，不能再用旧 binder。
     */
    fun releaseForServerRestart() {
        displayCreateGeneration++
        creatingVirtualDisplay = false
        virtualDisplayDisplayId = -1
        renderer?.stop()
        renderer = null
        virtualDisplaySurface = null
        displayWidth = 0
        displayHeight = 0
        virtualDisplayDensity = 0
        firstFrameListener = null
        frameSeenSinceReset = false
        cancelOrientationCheck()
        updateSurfaceBufferSize()
    }

    // ------------------------------------------------------------------ 渲染 / 变换

    private fun createRenderer(): OrderWindowRenderer {
        if (!preferences.orderAssistantEnabled) {
            return WindowGlRenderer()
        }
        // 使用复制而来的 CarPhoneExtention 管线（OpenGLRunner + RemoteRobotOrderHelper）。
        RobotOrderBridge.syncSettings(
            enabled = true,
            disabledPackages = preferences.orderAssistantDisabledPackages()
        )
        return WindowGlRenderer()
    }

    /**
     * 虚拟屏密度（dpi）决定窗口内 APP 的物理字号。
     *
     * <p>以最窄窗口（[WindowLayoutSpec.MIN_WIDTH_RATIO] × 行高）保持
     * [TARGET_WINDOW_WIDTH_DP] 手机逻辑宽度计算基础密度，保证窄窗口字号不变。
     * 窗口宽度从最窄拖到最宽时，字号按宽度进度适度放大，最多放大
     * [MAX_FONT_GROWTH_SCALE] 倍；剩余宽度用于增加 APP 逻辑宽度、展示更多内容。
     * 这样既能让宽窗口的字号略大一些，又不会像之前那样跟着宽度成比例膨胀。</p>
     *
     * <p>横向窗口的宽度是按竖屏宽度倒置计算出来的，这里反向换算回竖屏宽度后再
     * 计算字号比例，保证横竖屏切换前后的字号连续，不会突然跳变。</p>
     */
    private fun displayDensityDpi(widthPx: Int, heightPx: Int): Int {
        val densityDpi = context.resources.displayMetrics.densityDpi
        if (heightPx <= 0) return densityDpi
        val minWidthPx = heightPx * WindowLayoutSpec.MIN_WIDTH_RATIO
        val maxWidthPx = heightPx * WindowLayoutSpec.MAX_WIDTH_RATIO
        val baseDensityDpi = minWidthPx * 160f / TARGET_WINDOW_WIDTH_DP
        // 横屏窗口宽度 = 行高² / 竖屏宽度，这里反推竖屏宽度，保证旋转前后字号连续。
        val portraitWidthPx = if (widthPx <= heightPx) {
            widthPx.toFloat()
        } else {
            heightPx.toFloat() * heightPx / widthPx
        }
        val growthProgress = if (maxWidthPx > minWidthPx) {
            ((portraitWidthPx - minWidthPx) / (maxWidthPx - minWidthPx)).coerceIn(0f, 1f)
        } else {
            0f
        }
        val fontScale = 1f + growthProgress * (MAX_FONT_GROWTH_SCALE - 1f)
        val displayDensityDpi = (baseDensityDpi * fontScale)
            .roundToInt()
            .coerceIn(
                MIN_WINDOW_DENSITY_DPI,
                MAX_WINDOW_DENSITY_DPI
            )
        AppLog.logI(
            "AppWindowHostView displayDensityDpi=$displayDensityDpi " +
                    "window=${widthPx}x$heightPx " +
                    "font=${(fontScale * 100).roundToInt()}%"
        )
        return displayDensityDpi
    }

    fun updateSurfaceBufferSize() {
        val width = if (virtualDisplayDisplayId > 0) displayWidth else hostWidth
        val height = if (virtualDisplayDisplayId > 0) displayHeight else hostHeight
        if (width > 0 && height > 0) {
            binding.appTexture.surfaceTexture?.setDefaultBufferSize(width, height)
        }
        updateTextureTransform()
    }

    private fun updateTextureTransform() {
        if (displayWidth <= 0 || displayHeight <= 0 || hostWidth <= 0 || hostHeight <= 0) {
            textureScale = 1f
            textureOffsetX = 0f
            textureOffsetY = 0f
            binding.appTexture.setTransform(Matrix())
            return
        }
        val pixelScale = maxOf(
            hostWidth.toFloat() / displayWidth.toFloat(),
            hostHeight.toFloat() / displayHeight.toFloat()
        )
        val dx = (hostWidth - displayWidth * pixelScale) / 2f
        val dy = (hostHeight - displayHeight * pixelScale) / 2f
        textureScale = pixelScale
        textureOffsetX = dx
        textureOffsetY = dy
        // 默认情况下 TextureView 会把整个 surface 映射到 View，因此
        // 该矩阵需要先抵消这种非等比拉伸，再应用
        // 等比适配缩放。
        val xScale = pixelScale * displayWidth.toFloat() / hostWidth.toFloat()
        val yScale = pixelScale * displayHeight.toFloat() / hostHeight.toFloat()
        binding.appTexture.setTransform(
            Matrix().apply {
                setScale(xScale, yScale)
                postTranslate(dx, dy)
            }
        )
    }

    fun transformToDisplay(event: MotionEvent): MotionEvent {
        val copy = MotionEvent.obtain(event)
        if (textureScale != 1f || textureOffsetX != 0f || textureOffsetY != 0f) {
            val matrix = Matrix().apply {
                setScale(1f / textureScale, 1f / textureScale)
                postTranslate(-textureOffsetX / textureScale, -textureOffsetY / textureScale)
            }
            copy.transform(matrix)
        }
        return copy
    }

    // ------------------------------------------------------------------ 接单助手渲染接口

    fun setRoiHashListener(listener: ((OrderOcrHelper.RoiHashResult) -> Unit)?) {
        orderHashListener = listener
        renderer?.setListener(listener?.let { callback -> toGlListener(callback) })
    }

    fun setRoiHashRegion(left: Float, top: Float, right: Float, bottom: Float) {
        hashRoiLeft = left
        hashRoiTop = top
        hashRoiRight = right
        hashRoiBottom = bottom
        renderer?.setRoi(left, top, right, bottom)
    }

    fun hasGlHash(): Boolean = renderer?.isRunning() == true

    fun captureOcrFrame(fullPage: Boolean, expandRatio: Float = 0f): OcrFrame? {
        val renderer = renderer ?: return null
        if (!renderer.isRunning()) return null
        return renderer.captureOcrFrame(fullPage, expandRatio)
    }

    fun orderGlRioHash(): OrderOcrHelper.RoiHashResult? {
        val renderer = renderer ?: return null
        if (!renderer.isRunning()) return null
        return renderer.orderRoiHashResult()
    }

    private fun toGlListener(
        callback: (OrderOcrHelper.RoiHashResult) -> Unit
    ): WindowGlRenderer.Listener = WindowGlRenderer.Listener { hash, left, right, center, isBlack ->
        callback(OrderOcrHelper.RoiHashResult(hash, left, right, center, isBlack))
    }

    // ------------------------------------------------------------------ 屏幕方向

    fun setWindowLandscape(landscape: Boolean) {
        if (windowLandscape == landscape) return
        windowLandscape = landscape
        // 窗口比例刚变化时先观察一段时间，避免把 resize 引发的
        // 瞬时显示变化误判为应用再次切换方向。
        lastOrientationChangeAt = SystemClock.elapsedRealtime()
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        displayManager.registerDisplayListener(displayListener, mainHandler)
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        displayManager.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
        cancelOrientationCheck()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) {
        }

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == virtualDisplayDisplayId) {
                scheduleDisplayOrientationCheck()
            }
        }
    }

    /**
     * DisplayManager 可能连续回调多次（rotation、mode、HDR 等），
     * 这里做一次短延迟合并，再读取当前 display 的逻辑宽高。
     */
    private fun scheduleDisplayOrientationCheck() {
        orientationCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            orientationCheckRunnable = null
            checkDisplayOrientation()
        }
        orientationCheckRunnable = runnable
        mainHandler.postDelayed(runnable, DISPLAY_ORIENTATION_DEBOUNCE_MS)
    }

    private fun cancelOrientationCheck() {
        orientationCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        orientationCheckRunnable = null
    }

    private fun checkDisplayOrientation() {
        val displayId = virtualDisplayDisplayId
        if (displayId <= 0) return
        if (!isAppRunning() || creatingVirtualDisplay || isResizeDeferred) return
        val displayInfo = UserServiceClient.getDisplayInfo(displayId)
        var widthPixels = 0
        var heightPixels = 0
        if (displayInfo != null) {
            widthPixels = displayInfo.displayWidth
            heightPixels = displayInfo.displayHeight
        } else {
            val display = displayManager.getDisplay(displayId) ?: return
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            widthPixels = metrics.widthPixels
            heightPixels = metrics.heightPixels
        }
        if (widthPixels <= 0 || heightPixels <= 0) return
        if (widthPixels == heightPixels) return
        val landscape = widthPixels > heightPixels
        if (landscape == windowLandscape) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastOrientationChangeAt < ORIENTATION_CHANGE_COOLDOWN_MS) return
        lastOrientationChangeAt = now
        windowLandscape = landscape
        AppLog.logI(
            "AppWindowHostView DisplayManager 方向变化 landscape=$landscape " +
                    "displayId=$displayId size=${widthPixels}x${heightPixels}"
        )
        callbackOrientationChanged(landscape)
    }

    private fun callbackOrientationChanged(landscape: Boolean) {
        callbacks.onWindowOrientationChanged(landscape)
    }

    private companion object {
        const val TAG = "AppWindowHost"
        const val DISPLAY_ORIENTATION_DEBOUNCE_MS = 50L
        const val ORIENTATION_CHANGE_COOLDOWN_MS = 800L
        const val TARGET_WINDOW_WIDTH_DP = 360f
        const val MIN_WINDOW_DENSITY_DPI = 160
        const val MAX_WINDOW_DENSITY_DPI = 420

        /** 触摸速度补偿的目标密度：按主流手机（420dpi）的甩动手感对齐。 */
        const val REFERENCE_TOUCH_DENSITY_DPI = 420f

        /** 速度补偿上限，避免极小窗口被放大到失控。 */
        const val MAX_TOUCH_VELOCITY_GAIN = 2.0f

        /** 创建虚拟屏期间 TextureView Surface 被重建时，最多自动重建几次。 */
        const val MAX_SURFACE_RECREATE_RETRY = 2

        /** 窗口从最窄拖到最宽时，字号最多放大的倍数。 */
        const val MAX_FONT_GROWTH_SCALE = 1.3f
    }
}
