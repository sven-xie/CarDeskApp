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
import com.sven.cardesk.order.AffineMatrix
import com.sven.cardesk.order.Orientation
import com.sven.cardesk.order.Size
import com.sven.cardesk.order.VideoFilter
import com.sven.cardesk.orderassistant.OcrFrame
import com.sven.cardesk.orderassistant.OrderOcrHelper
import com.sven.cardesk.orderassistant.RobotOrderBridge
import com.sven.cardesk.superserver.ShizukuApiHelper
import com.sven.cardesk.userservice.UserServiceClient
import com.sven.cardesk.widget.OrderWindowRenderer
import com.sven.cardesk.widget.WindowGlRenderer
import com.sven.cardesk.widget.WindowImeInputOverlay
import com.sven.cardesk.widget.WindowRenderMapping
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 虚拟屏 / 渲染层。
 *
 * <p>负责窗口虚拟屏的完整生命周期：TextureView Surface 绑定、按窗口比例
 * 计算手机基准输入尺寸、VirtualDisplay 创建 / 释放 / resize、GL 渲染器与
 * ROI 哈希、输出映射与触摸逆变换、屏幕方向监听。启动流程与 UI 展示不在这里
 * 处理，通过 [Callbacks] 回调给上层。</p>
 *
 * <p>显示链路对齐 CarPhoneExtention `NewDisplayCapture.prepare()/start()`：
 * 虚拟屏基准分辨率 / 密度来自设置页“窗口分辨率”，按系统密度换算为实际像素，
 * 高度保持基准不变、宽度按窗口卡片宽高比计算；窗口宽高比变化时调用
 * `VirtualDisplay.resize()` 让 APP 按新视口重新布局并完整铺满窗口，不拉伸 /
 * 裁剪画面。`VideoFilter` + `AffineMatrix` 计算 `physicalSize / videoSize /
 * displayTransform`，GL 渲染器先按 displayTransform 处理显示旋转，再 contain
 * 映射到实际窗口（比例一致时画面完整铺满整个窗口）。</p>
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
     * <p>虚拟屏以主流手机高度 2400 / 450dpi 为基准，宽度随窗口比例变化；
     * 按 contain 等比缩进窗口后，手指在玻璃上每移动 1 英寸，目标 App 看到的是
     * `玻璃密度 / 缩放比` 个像素。Android 的惯性滑动（OverScroller /
     * VelocityTracker）按 **像素/秒** 计算，窗口越小缩放比越小，同样手指速度
     * 换算出的像素速度越小，惯性距离越短。</p>
     *
     * <p>这里按“等效 420dpi 手机”补偿：对拖动部分把事件时间压缩
     * [touchVelocityGain] 倍，目标 App 算出的甩动速度随之放大，惯性距离按
     * 平方增长。点击 / 长按不受影响（只压缩拖动阶段的时间增量）。</p>
     */
    val touchVelocityGain: Float
        get() {
            val glassDensityDpi = context.resources.displayMetrics.densityDpi
            if (displayWidth <= 0 || displayHeight <= 0 ||
                hostWidth <= 0 || hostHeight <= 0 || glassDensityDpi <= 0
            ) {
                return 1f
            }
            val scale = containPixelScale()
            if (scale <= 0f) return 1f
            val effectiveDensity = glassDensityDpi / scale
            return sqrt(REFERENCE_TOUCH_DENSITY_DPI / effectiveDensity)
                .coerceIn(1f, MAX_TOUCH_VELOCITY_GAIN)
        }

    /** 区分“点击 / 长按”和“拖动”的位移阈值，约 8dp（虚拟屏像素）。 */
    val touchDragSlopPx: Float
        get() {
            val density = if (virtualDisplayDensity > 0) {
                virtualDisplayDensity
            } else {
                context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
            }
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

    /**
     * NewDisplayCapture 的显示状态：
     * - [displayWidth]/[displayHeight] 是逻辑画面尺寸（videoSize）；
     * - [displayRotation] 是虚拟屏当前 rotation（0..3）；
     * - [physicalWidth]/[physicalHeight] 是 GL 输入纹理尺寸（physicalSize）；
     * - [displayTransform] 把逻辑画面 UV 映射到物理 buffer UV。
     */
    private var displayRotation = 0
    private var physicalWidth = 0
    private var physicalHeight = 0
    private var contentWidth = 0
    private var contentHeight = 0
    private var displayTransform: AffineMatrix = AffineMatrix.IDENTITY

    /** 最近一次 resize 虚拟屏的时间，避免读取到 resize 前的旧 displayInfo。 */
    private var lastDisplayResizeAt = 0L

    /** 创建虚拟屏那一刻的窗口尺寸，用于创建完成后判断窗口是否又变了。 */
    private var createdHostWidth = 0
    private var createdHostHeight = 0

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
                    // 打开设置页等二级页面时宿主窗口只是短暂隐藏，TextureView 的
                    // Surface 会被系统回收，但窗口本身并没有销毁。此时保留虚拟屏，
                    // 返回桌面后把新 Surface 重新绑定到原虚拟屏，应用无需释放并
                    // 重新启动一遍；真正 detach / 退出时由 onDetachedFromWindow 释放。
                    if (hostView.isAttachedToWindow && virtualDisplayDisplayId > 0) {
                        detachOutputSurfaceForRebind()
                    } else {
                        releaseVirtualDisplay()
                        outputSurface?.release()
                        outputSurface = null
                    }
                    return true
                }

                override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
                    notifyFrame()
                }
            }
    }

    // ------------------------------------------------------------------ 尺寸计算

    /**
     * 将设置页选择的分辨率 / DPI 换算成虚拟屏实际使用的像素尺寸与密度。
     *
     * <p>APP 的逻辑视口由 `配置宽高 × 160 / 配置DPI` 决定；但 React Native 等
     * 框架会混用平板系统密度与虚拟屏像素尺寸，若虚拟屏 densityDpi 与平板
     * 系统密度不一致（例如平板 320dpi、虚拟屏 450dpi），RN 根视图会被放大
     * `450/320` 倍导致页面右侧被截断。这里保持目标逻辑 dp 不变，把虚拟屏密度
     * 统一为系统密度，并按比例换算像素宽高：例如 1080×2400@450（384×853dp）
     * 在 320dpi 平板上创建为 768×1707@320。</p>
     *
     * @return IntArray [actualWidthPx, actualHeightPx, actualDensityDpi]
     */
    private fun normalizedDisplaySpec(): IntArray {
        val configWidth = preferences.windowResolutionWidth
        val configHeight = preferences.windowResolutionHeight
        val configDpi = preferences.windowResolutionDpi
        val systemDpi = context.resources.displayMetrics.densityDpi
            .coerceAtLeast(160)
        val widthDp = configWidth * 160f / configDpi
        val widthPx = (widthDp * systemDpi / 160f).roundToInt().coerceAtLeast(8)
        val heightPx = (widthPx.toFloat() * configHeight / configWidth)
            .roundToInt()
            .coerceAtLeast(8)
        return intArrayOf(widthPx, heightPx, systemDpi)
    }

    /**
     * 按当前窗口卡片宽高比计算虚拟屏实际像素尺寸与密度。
     *
     * <p>配置的分辨率 / DPI 决定虚拟屏的基准高度与逻辑视口尺寸：默认窗口比例下
     * 得到设置页选择的配置比例；用户拖动窗口改变宽高比后保持高度与密度不变，
     * 只按窗口比例重新计算宽度，让虚拟屏、APP 视口与窗口卡片比例一致，APP
     * 重新布局后可以完整铺满整个窗口，不需要拉伸或裁剪画面。</p>
     *
     * @return IntArray [actualWidthPx, actualHeightPx, densityDpi]，宽高为虚拟屏
     *         自然方向（未旋转）的像素尺寸。
     */
    private fun resolveDisplaySpecForWindow(outputWidth: Int, outputHeight: Int): IntArray {
        val spec = normalizedDisplaySpec()
        val baseWidth = spec[0]
        val baseHeight = spec[1]
        val density = spec[2]
        if (outputWidth <= 0 || outputHeight <= 0) return spec
        val shortSide = minOf(outputWidth, outputHeight).toFloat()
        val longSide = maxOf(outputWidth, outputHeight).toFloat()
        if (shortSide <= 0f || longSide <= 0f) return spec
        val aspect = (shortSide / longSide).coerceIn(0.2f, 0.99f)
        val targetWidth = (baseHeight * aspect).roundToInt().coerceAtLeast(8)
        // 与配置宽度只差取整级像素时沿用配置宽度，避免默认窗口因像素取整反复 resize。
        val width = if (abs(targetWidth - baseWidth) <= DISPLAY_RESIZE_TOLERANCE_PX) {
            baseWidth
        } else {
            targetWidth
        }
        return intArrayOf(width, baseHeight, density)
    }

    /** NewDisplayCapture.prepare()/start() 一次计算得到的显示几何。 */
    private data class DisplayGeometry(
        val logicalWidth: Int,
        val logicalHeight: Int,
        val rotation: Int,
        val physicalWidth: Int,
        val physicalHeight: Int,
        val contentWidth: Int,
        val contentHeight: Int,
        val displayTransform: AffineMatrix
    )

    /**
     * 严格按 NewDisplayCapture.prepare() 计算显示几何：
     *
     * 1. `VideoFilter(displaySize)` + `addOrientation(rotation, false, Orient0)` +
     *    `addAngle(0)`，输出 `videoSize` 与 `eventTransform`；
     * 2. 尺寸不是 8 的倍数时 `round8()` 并通过 `addResize()` 交给 viewport；
     * 3. `physicalSize` 按 rotation 奇偶取逻辑尺寸或互换后的 buffer 尺寸；
     * 4. `VideoFilter(physicalSize)` + `addRotation(rotation)` 得到显示旋转矩阵，
     *    `displayTransform = displayRotationMatrix * eventTransform`。
     *
     * <p>桌面窗口没有视频推流，`maxSize` 固定为 0（不限制），其余流程与手机端
     * NewDisplayCapture 完全一致。</p>
     */
    private fun buildDisplayGeometry(
        logicalWidth: Int,
        logicalHeight: Int,
        rotation: Int
    ): DisplayGeometry {
        val logicalSize = Size(logicalWidth.coerceAtLeast(1), logicalHeight.coerceAtLeast(1))
        val filter = VideoFilter(logicalSize)
        filter.addOrientation(rotation, false, Orientation.Orient0)
        filter.addAngle(0.0)

        var videoSize = filter.outputSize
        if (!videoSize.isMultipleOf8()) {
            videoSize = videoSize.round8()
            filter.addResize(videoSize)
        }
        val eventTransform = filter.inverseTransform ?: AffineMatrix.IDENTITY

        // physicalSize：rotation 90/270 时逻辑宽高与 buffer 宽高互换。
        // displayInfo 的 logicalWidth/Height 已是 rotation 后的逻辑尺寸，因此
        // 这里直接按 rotation 奇偶反推 physical buffer，与 NewDisplayCapture
        // prepare() 最终的 physicalSize 公式一致。
        val physicalSize = if (rotation % 2 == 0) logicalSize else logicalSize.rotate()

        val displayFilter = VideoFilter(physicalSize)
        displayFilter.addRotation(rotation)
        val displayRotationMatrix = displayFilter.inverseTransform ?: AffineMatrix.IDENTITY
        val transform = AffineMatrix.multiplyAll(displayRotationMatrix, eventTransform)
            ?: AffineMatrix.IDENTITY

        return DisplayGeometry(
            logicalWidth = logicalSize.width,
            logicalHeight = logicalSize.height,
            rotation = rotation,
            physicalWidth = physicalSize.width,
            physicalHeight = physicalSize.height,
            contentWidth = videoSize.width,
            contentHeight = videoSize.height,
            displayTransform = transform
        )
    }

    private fun applyDisplayGeometry(geometry: DisplayGeometry) {
        displayWidth = geometry.logicalWidth
        displayHeight = geometry.logicalHeight
        displayRotation = geometry.rotation
        physicalWidth = geometry.physicalWidth
        physicalHeight = geometry.physicalHeight
        contentWidth = geometry.contentWidth
        contentHeight = geometry.contentHeight
        displayTransform = geometry.displayTransform
    }

    /** 窗口输出 UV → 逻辑画面 UV 的 contain 映射（与 GL user_matrix 同源）。 */
    private fun windowFitMatrix(
        contentWidth: Int,
        contentHeight: Int,
        outputWidth: Int,
        outputHeight: Int
    ): AffineMatrix {
        if (contentWidth <= 0 || contentHeight <= 0 ||
            outputWidth <= 0 || outputHeight <= 0
        ) {
            return AffineMatrix.IDENTITY
        }
        val scale = min(
            outputWidth.toDouble() / contentWidth,
            outputHeight.toDouble() / contentHeight
        )
        val fittedWidth = contentWidth * scale
        val fittedHeight = contentHeight * scale
        val dx = (outputWidth - fittedWidth) / 2.0
        val dy = (outputHeight - fittedHeight) / 2.0
        // x' = x × W/cw - dx/cw；y' = y × H/ch - dy/ch。
        return AffineMatrix(
            outputWidth / fittedWidth,
            0.0,
            0.0,
            outputHeight / fittedHeight,
            -dx / fittedWidth,
            -dy / fittedHeight
        )
    }

    private fun buildRenderMapping(outputWidth: Int, outputHeight: Int): WindowRenderMapping {
        val fit = windowFitMatrix(contentWidth, contentHeight, outputWidth, outputHeight)
        val userMatrix = displayTransform.multiply(fit) ?: fit
        return WindowRenderMapping(
            inputWidth = physicalWidth.coerceAtLeast(1),
            inputHeight = physicalHeight.coerceAtLeast(1),
            contentWidth = contentWidth.coerceAtLeast(1),
            contentHeight = contentHeight.coerceAtLeast(1),
            outputWidth = outputWidth,
            outputHeight = outputHeight,
            displayTransform = displayTransform,
            userMatrix = userMatrix.to4x4()
        )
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
        // 调整尺寸期间可能错过 displayInfo 变化，结束后再校准一次显示几何。
        if (virtualDisplayDisplayId > 0) {
            scheduleDisplayOrientationCheck(RESIZE_SETTLE_MS)
        }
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
        val outputWidth = if (hostWidth > 0) hostWidth else hostView.width
        val outputHeight = if (hostHeight > 0) hostHeight else hostView.height
        if (outputWidth <= 0 || outputHeight <= 0) return
        // 虚拟屏分辨率与 DPI 来自设置页“外观 → 窗口分辨率”，并按当前窗口卡片
        // 宽高比计算宽度，使 APP 视口与窗口比例一致、完整铺满窗口。
        val spec = resolveDisplaySpecForWindow(outputWidth, outputHeight)
        val logicalWidth = spec[0]
        val logicalHeight = spec[1]
        if (logicalWidth <= 0 || logicalHeight <= 0) return
        val geometry = buildDisplayGeometry(logicalWidth, logicalHeight, 0)
        applyDisplayGeometry(geometry)
        virtualDisplayDensity = spec[2]
        createdHostWidth = outputWidth
        createdHostHeight = outputHeight
        lastDisplayResizeAt = SystemClock.elapsedRealtime()
        updateSurfaceBufferSize()
        val name = "MyCarDesk-window-${hashCode()}"

        // 每个窗口一个 GL 渲染器：superServer 创建的虚拟屏写入渲染器的
        // SurfaceTexture（physicalSize），GL 按 NewDisplayCapture 的
        // displayTransform 旋正后 contain 映射到窗口 TextureView。
        val activeRenderer = renderer ?: createRenderer().also { renderer = it }
        activeRenderer.setRoi(hashRoiLeft, hashRoiTop, hashRoiRight, hashRoiBottom)
        activeRenderer.setFirstFrameListener { notifyFrame() }
        val currentListener = orderHashListener
        val mapping = buildRenderMapping(outputWidth, outputHeight)

        creatingVirtualDisplay = true
        val generation = ++displayCreateGeneration
        displayCreateExecutor.execute {
            // 排队期间窗口可能已经关闭 / 重建，旧任务直接放弃，
            // 避免浪费一次最长 8 秒的 Binder 等待并阻塞新任务。
            if (generation != displayCreateGeneration) {
                return@execute
            }
            // GL 初始化和 Binder 创建统一放在后台线程，避免打开 APP 时阻塞主线程。
            val glInputSurface = runCatching {
                activeRenderer.start(
                    displaySurface,
                    mapping,
                    currentListener?.let { callback -> toGlListener(callback) }
                )
            }.onFailure {
                Log.w(TAG, "Unable to start GL renderer for display", it)
            }.getOrNull()
            val surface: Surface = glInputSurface ?: displaySurface
            // 统一创建入口：系统签名模式在 APP 进程内创建；其它构建走
            // superServer 进程中的 UserService。
            var createdDisplayId = -1
            val displayId = runCatching {
                UserServiceClient.createVirtualDisplay(
                    context,
                    name, geometry.logicalWidth, geometry.logicalHeight,
                    virtualDisplayDensity, surface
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
                    rendererAtCreate = activeRenderer,
                    glInputSurface = glInputSurface,
                    name = name,
                    width = geometry.logicalWidth,
                    height = geometry.logicalHeight,
                    hostWidthAtCreate = createdHostWidth,
                    hostHeightAtCreate = createdHostHeight
                )
            }
        }
    }

    private fun handleDisplayCreateResult(
        generation: Int,
        createdDisplayId: Int,
        displaySurface: Surface,
        rendererAtCreate: OrderWindowRenderer,
        glInputSurface: Surface?,
        name: String,
        width: Int,
        height: Int,
        hostWidthAtCreate: Int,
        hostHeightAtCreate: Int
    ) {
        // 必须先判断 generation：旧任务的回调不能把新任务刚设置的
        // creatingVirtualDisplay 清成 false，否则启动重试会误判为“没有
        // 在创建”并提前报错，用户只能关闭窗口再重新打开。
        if (generation != displayCreateGeneration) {
            if (createdDisplayId > 0) {
                UserServiceClient.releaseVirtualDisplay(createdDisplayId)
            }
            if (renderer === rendererAtCreate) {
                renderer = null
                virtualDisplaySurface = null
                displayCreateExecutor.execute { rendererAtCreate.stop() }
            }
            return
        }
        creatingVirtualDisplay = false
        if (createdDisplayId <= 0) {
            if (renderer === rendererAtCreate) {
                renderer = null
                virtualDisplaySurface = null
                displayCreateExecutor.execute { rendererAtCreate.stop() }
            }
            AppLog.logW(
                "AppWindowHostView 创建虚拟屏失败 name=$name ${width}x$height"
            )
            callbacks.onDisplayCreateFailed()
            return
        }

        // 创建期间窗口可能已经 detach / 重新绑定，释放服务端刚创建的分屏。
        if (!hostView.isAttachedToWindow || outputSurface !== displaySurface) {
            UserServiceClient.releaseVirtualDisplay(createdDisplayId)
            if (renderer === rendererAtCreate) {
                renderer = null
                virtualDisplaySurface = null
                displayCreateExecutor.execute { rendererAtCreate.stop() }
            }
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
        if (glInputSurface != null) {
            virtualDisplaySurface = glInputSurface
        } else {
            // 该 ROM 上 GL 不可用；保留旧的直接 TextureView 路径。
            virtualDisplaySurface = null
            renderer = null
        }
        updateSurfaceBufferSize()
        // 创建期间窗口尺寸可能已经变化（排队等待超时 / 转场），按最新窗口方向
        // 同步一次 GL 映射；输入手机屏尺寸只跟横竖屏方向有关。
        val currentWidth = if (hostWidth > 0) hostWidth else hostView.width
        val currentHeight = if (hostHeight > 0) hostHeight else hostView.height
        if (currentWidth > 0 && currentHeight > 0 &&
            (currentWidth != hostWidthAtCreate || currentHeight != hostHeightAtCreate)
        ) {
            resizeVirtualDisplay(currentWidth, currentHeight)
        }
        AppLog.logI(
            "AppWindowHostView 创建虚拟屏成功 name=$name ${width}x$height " +
                    "dpi=$virtualDisplayDensity displayId=$createdDisplayId " +
                    "window=${currentWidth}x$currentHeight " +
                    "physical=${physicalWidth}x$physicalHeight " +
                    "content=${contentWidth}x$contentHeight " +
                    "rotation=$displayRotation transform=$displayTransform " +
                    "configured=${preferences.windowResolutionWidth}x" +
                    "${preferences.windowResolutionHeight}" +
                    "@${preferences.windowResolutionDpi} " +
                    "systemDpi=${context.resources.displayMetrics.densityDpi}"
        )
        scheduleDisplayOrientationCheck()
        callbacks.onDisplayCreated(createdDisplayId, width, height)
    }

    /**
     * 窗口尺寸 / 宽高比变化：保持配置高度与密度不变，按窗口卡片宽高比重新计算
     * 虚拟屏宽度；宽高比变化时调用 VirtualDisplay.resize 让 APP 按新视口重新
     * 布局并完整铺满窗口，仅整体等比缩放（如窗口高度比例调节、状态栏高度变化）
     * 时只更新 TextureView buffer 与 GL contain 映射。
     */
    fun resizeVirtualDisplay(width: Int, height: Int) {
        if (isResizeDeferred || width <= 0 || height <= 0) return
        val displayId = virtualDisplayDisplayId
        if (displayId <= 0) return
        val spec = resolveDisplaySpecForWindow(width, height)
        val targetNativeWidth = spec[0]
        val targetNativeHeight = spec[1]
        val targetDensity = spec[2]
        if (targetNativeWidth <= 0 || targetNativeHeight <= 0) return
        if (physicalWidth <= 0 || contentWidth <= 0) {
            val logicalWidth = if (displayRotation % 2 == 0) {
                targetNativeWidth
            } else {
                targetNativeHeight
            }
            val logicalHeight = if (displayRotation % 2 == 0) {
                targetNativeHeight
            } else {
                targetNativeWidth
            }
            val geometry = buildDisplayGeometry(
                logicalWidth, logicalHeight, displayRotation
            )
            applyDisplayGeometry(geometry)
        }
        val currentNativeWidth = if (displayRotation % 2 == 0) {
            displayWidth
        } else {
            displayHeight
        }
        val currentNativeHeight = if (displayRotation % 2 == 0) {
            displayHeight
        } else {
            displayWidth
        }
        val nativeWidthChanged =
            abs(targetNativeWidth - currentNativeWidth) > DISPLAY_RESIZE_TOLERANCE_PX
        val nativeHeightChanged =
            abs(targetNativeHeight - currentNativeHeight) > DISPLAY_RESIZE_TOLERANCE_PX
        val aspectChanged = nativeWidthChanged || nativeHeightChanged
        if (aspectChanged) {
            val oldWidth = displayWidth
            val oldHeight = displayHeight
            val oldRotation = displayRotation
            val targetLogicalWidth = if (displayRotation % 2 == 0) {
                targetNativeWidth
            } else {
                targetNativeHeight
            }
            val targetLogicalHeight = if (displayRotation % 2 == 0) {
                targetNativeHeight
            } else {
                targetNativeWidth
            }
            // 与 NewDisplayCapture 一致：resize 传自然方向尺寸；随后由
            // checkDisplayOrientation() 读取实际 rotation 并校准显示几何。
            val geometry = buildDisplayGeometry(
                targetLogicalWidth, targetLogicalHeight, oldRotation
            )
            applyDisplayGeometry(geometry)
            virtualDisplayDensity = targetDensity
            lastDisplayResizeAt = SystemClock.elapsedRealtime()
            UserServiceClient.resizeVirtualDisplay(
                displayId,
                targetNativeWidth,
                targetNativeHeight,
                targetDensity
            )
            callbacks.onDisplayResized(
                displayId,
                targetLogicalWidth,
                targetLogicalHeight
            )
            notifyDisplaySizeChanged(
                oldWidth,
                oldHeight,
                targetLogicalWidth,
                targetLogicalHeight
            )
            scheduleDisplayOrientationCheck(RESIZE_SETTLE_MS)
            AppLog.logI(
                "AppWindowHostView 虚拟屏按窗口比例调整 ${oldWidth}x$oldHeight -> " +
                        "${targetLogicalWidth}x$targetLogicalHeight " +
                        "window=${width}x$height " +
                        "native=${currentNativeWidth}x$currentNativeHeight -> " +
                        "${targetNativeWidth}x$targetNativeHeight " +
                        "dpi=$targetDensity displayId=$displayId"
            )
        }
        updateSurfaceBufferSize()
        renderer?.resize(buildRenderMapping(width, height))
        AppLog.logI(
            "AppWindowHostView 窗口尺寸变化窗口=${width}x$height " +
                    "displayId=$displayId 虚拟屏=${displayWidth}x$displayHeight " +
                    "dpi=$virtualDisplayDensity aspectChanged=$aspectChanged"
        )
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
        val outputWidth = if (hostWidth > 0) hostWidth else hostView.width
        val outputHeight = if (hostHeight > 0) hostHeight else hostView.height
        if (physicalWidth <= 0 || physicalHeight <= 0 ||
            contentWidth <= 0 || contentHeight <= 0
        ) {
            val spec = resolveDisplaySpecForWindow(outputWidth, outputHeight)
            val logicalWidth = if (displayRotation % 2 == 0) spec[0] else spec[1]
            val logicalHeight = if (displayRotation % 2 == 0) spec[1] else spec[0]
            if (logicalWidth > 0 && logicalHeight > 0) {
                applyDisplayGeometry(
                    buildDisplayGeometry(logicalWidth, logicalHeight, displayRotation)
                )
            }
        }
        val oldSurface = outputSurface
        renderer?.stop()
        renderer = null
        virtualDisplaySurface = null
        outputSurface = newSurface
        updateSurfaceBufferSize()
        if (oldSurface !== newSurface) oldSurface?.release()

        if (outputWidth <= 0 || outputHeight <= 0) {
            UserServiceClient.setVirtualDisplaySurface(displayId, newSurface)
            return
        }

        val listener = orderHashListener?.let { callback -> toGlListener(callback) }
        val newRenderer = createRenderer()
        newRenderer.setRoi(hashRoiLeft, hashRoiTop, hashRoiRight, hashRoiBottom)
        newRenderer.setFirstFrameListener { notifyFrame() }
        val mapping = buildRenderMapping(outputWidth, outputHeight)
        val glInputSurface = runCatching {
            newRenderer.start(
                newSurface,
                mapping,
                listener
            )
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
                    "input=${mapping.inputWidth}x${mapping.inputHeight} " +
                    "content=${mapping.contentWidth}x${mapping.contentHeight} " +
                    "output=${outputWidth}x$outputHeight rotation=$displayRotation " +
                    "gl=${glInputSurface != null}"
        )
    }

    // ------------------------------------------------------------------ 释放

    /**
     * 宿主窗口暂时不可见（例如打开设置页）时 Surface 被系统回收：
     * 只释放输出 Surface 与 GL 渲染器，保留虚拟屏和当前应用状态。
     * 下次 Surface 可用时 [handleSurfaceAvailable] 会走重新绑定流程。
     */
    private fun detachOutputSurfaceForRebind() {
        val rendererToStop = renderer
        renderer = null
        virtualDisplaySurface = null
        val oldSurface = outputSurface
        outputSurface = null
        oldSurface?.release()
        if (rendererToStop != null) {
            displayCreateExecutor.execute {
                runCatching { rendererToStop.stop() }
            }
        }
        AppLog.logI(
            "AppWindowHostView 宿主窗口暂时隐藏，保留虚拟屏等待重新绑定 " +
                    "displayId=$virtualDisplayDisplayId"
        )
    }

    fun releaseVirtualDisplay() {
        if (windowLandscape) {
            windowLandscape = false
            AppLog.logI("AppWindowHostView 释放虚拟屏前恢复竖屏")
            callbackOrientationChanged(false)
        }
        val releaseDisplayId = virtualDisplayDisplayId
        clearCurrentTouchDisplayId(releaseDisplayId)
        displayCreateGeneration++
        virtualDisplayDisplayId = -1
        creatingVirtualDisplay = false
        val rendererToStop = renderer
        renderer = null
        virtualDisplaySurface = null
        // Binder 释放与 GL 释放都放到创建线程顺序执行，避免卡住主线程。
        if (releaseDisplayId > 0 || rendererToStop != null) {
            displayCreateExecutor.execute {
                if (releaseDisplayId > 0) {
                    // 手势进行到一半时窗口被切换 / 移除：目标应用会一直停留在“按下”
                    // 状态，后续第一次点击会被忽略，这里主动补一个 CANCEL。
                    ShizukuApiHelper.cancelTouch(releaseDisplayId)
                    // 唯一销毁入口：superServer 进程中的 UserService。
                    UserServiceClient.releaseVirtualDisplay(releaseDisplayId)
                }
                runCatching { rendererToStop?.stop() }
            }
        }
        virtualDisplayDensity = 0
        displayWidth = 0
        displayHeight = 0
        displayRotation = 0
        physicalWidth = 0
        physicalHeight = 0
        contentWidth = 0
        contentHeight = 0
        displayTransform = AffineMatrix.IDENTITY
        firstFrameListener = null
        frameSeenSinceReset = false
        cancelOrientationCheck()
        updateSurfaceBufferSize()
        WindowImeInputOverlay.onDisplayReleased(releaseDisplayId)
        callbacks.onDisplayReleased(releaseDisplayId)
        AppLog.logI("AppWindowHostView 释放虚拟屏 displayId=$releaseDisplayId")
    }

    /**
     * MySuperServer Binder 断开：旧 VirtualDisplay 已随 UserService 进程销毁，
     * 这里只复位本地状态，不能再用旧 binder。
     */
    fun releaseForServerRestart() {
        clearCurrentTouchDisplayId(virtualDisplayDisplayId)
        displayCreateGeneration++
        creatingVirtualDisplay = false
        virtualDisplayDisplayId = -1
        renderer?.stop()
        renderer = null
        virtualDisplaySurface = null
        displayWidth = 0
        displayHeight = 0
        virtualDisplayDensity = 0
        displayRotation = 0
        physicalWidth = 0
        physicalHeight = 0
        contentWidth = 0
        contentHeight = 0
        displayTransform = AffineMatrix.IDENTITY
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
     * TextureView 的输出 buffer 始终跟窗口像素尺寸；虚拟屏画面由 GL 渲染器按
     * 等比 contain 的纹理坐标矩阵（user_matrix）直接画满整个 buffer——顶点全屏
     * 铺满 surface，宽高比不一致处由 shader 输出黑色（黑边），不经过 TextureView
     * 变换矩阵。虚拟屏比例与窗口一致时黑边为 0。
     */
    fun updateSurfaceBufferSize() {
        if (hostWidth > 0 && hostHeight > 0) {
            binding.appTexture.surfaceTexture?.setDefaultBufferSize(hostWidth, hostHeight)
        }
    }

    /** contain 缩放比：窗口像素 / 逻辑画面像素（<1 表示缩小，恒不放大）。 */
    private fun containPixelScale(): Float {
        if (contentWidth <= 0 || contentHeight <= 0) return 0f
        return minOf(
            hostWidth.toFloat() / contentWidth.toFloat(),
            hostHeight.toFloat() / contentHeight.toFloat()
        )
    }

    /**
     * 触摸坐标从窗口像素逆映射到虚拟屏逻辑像素。
     *
     * <p>与 GL 渲染器的 contain 映射使用同一份几何（逻辑画面 = videoSize，
     * 居中黑边偏移），再按 `displayWidth/contentWidth` 换算到应用实际看到的
     * 逻辑分辨率，保证手指位置恒等于画面上的对应位置，且不受显示旋转影响。</p>
     */
    fun transformToDisplay(event: MotionEvent): MotionEvent {
        val copy = MotionEvent.obtain(event)
        if (contentWidth > 0 && contentHeight > 0 &&
            displayWidth > 0 && displayHeight > 0 &&
            hostWidth > 0 && hostHeight > 0
        ) {
            val scale = containPixelScale()
            if (scale > 0f) {
                val offsetX = (hostWidth - contentWidth * scale) / 2f
                val offsetY = (hostHeight - contentHeight * scale) / 2f
                val scaleX = displayWidth / (contentWidth * scale)
                val scaleY = displayHeight / (contentHeight * scale)
                if (scaleX != 1f || scaleY != 1f || offsetX != 0f || offsetY != 0f) {
                    copy.transform(
                        Matrix().apply {
                            setScale(scaleX, scaleY)
                            postTranslate(-offsetX * scaleX, -offsetY * scaleY)
                        }
                    )
                }
            }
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
     * 这里做一次短延迟合并，再读取当前 display 的逻辑宽高 / rotation。
     */
    private fun scheduleDisplayOrientationCheck(delayMs: Long = DISPLAY_ORIENTATION_DEBOUNCE_MS) {
        orientationCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            orientationCheckRunnable = null
            checkDisplayOrientation()
        }
        orientationCheckRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelOrientationCheck() {
        orientationCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        orientationCheckRunnable = null
    }

    /**
     * 读取实际 displayInfo，按 NewDisplayCapture 重建显示几何（physicalSize /
     * videoSize / displayTransform），并在横竖屏方向变化时通知窗口板。
     */
    private fun checkDisplayOrientation() {
        val displayId = virtualDisplayDisplayId
        if (displayId <= 0) return
        if (creatingVirtualDisplay || isResizeDeferred) return

        // resize 后短暂等待系统把新的逻辑尺寸 / rotation 稳定下来，避免用旧
        // displayInfo 覆盖刚设置的几何。
        val now = SystemClock.elapsedRealtime()
        val sinceResize = now - lastDisplayResizeAt
        if (sinceResize < RESIZE_SETTLE_MS) {
            scheduleDisplayOrientationCheck(RESIZE_SETTLE_MS - sinceResize)
            return
        }

        var widthPixels = 0
        var heightPixels = 0
        var rotation = 0
        val displayInfo = UserServiceClient.getDisplayInfo(displayId)
        if (displayInfo != null) {
            widthPixels = displayInfo.displayWidth
            heightPixels = displayInfo.displayHeight
            rotation = displayInfo.rotation
        } else {
            val display = displayManager.getDisplay(displayId) ?: return
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            widthPixels = metrics.widthPixels
            heightPixels = metrics.heightPixels
            rotation = display.rotation
        }
        if (widthPixels <= 0 || heightPixels <= 0) return

        // 无论方向是否变化，都按实际 displayInfo 更新物理尺寸 / 显示旋转矩阵。
        val oldWidth = displayWidth
        val oldHeight = displayHeight
        val oldRotation = displayRotation
        val geometry = buildDisplayGeometry(widthPixels, heightPixels, rotation)
        applyDisplayGeometry(geometry)
        virtualDisplayDensity = context.resources.displayMetrics.densityDpi
            .coerceAtLeast(160)
        val outputWidth = if (hostWidth > 0) hostWidth else hostView.width
        val outputHeight = if (hostHeight > 0) hostHeight else hostView.height
        if (outputWidth > 0 && outputHeight > 0) {
            renderer?.resize(buildRenderMapping(outputWidth, outputHeight))
        }
        if (oldWidth != widthPixels || oldHeight != heightPixels || oldRotation != rotation) {
            AppLog.logI(
                "AppWindowHostView 显示几何更新 displayId=$displayId " +
                        "logical=${widthPixels}x$heightPixels rotation=$rotation " +
                        "physical=${physicalWidth}x$physicalHeight " +
                        "content=${contentWidth}x$contentHeight " +
                        "old=${oldWidth}x$oldHeight/r$oldRotation"
            )
            notifyDisplaySizeChanged(oldWidth, oldHeight, widthPixels, heightPixels)
        }

        if (widthPixels == heightPixels) return
        if (!isAppRunning()) {
            // 应用启动过程中就可能直接以横屏输出；启动完成前定时重试，避免
            // 错过方向变化而停在“窗口竖屏、画面横屏”。
            if (isAppRequested()) {
                scheduleDisplayOrientationCheck(ORIENTATION_RETRY_MS)
            }
            return
        }
        val landscape = widthPixels > heightPixels
        if (landscape == windowLandscape) return
        val now2 = SystemClock.elapsedRealtime()
        if (now2 - lastOrientationChangeAt < ORIENTATION_CHANGE_COOLDOWN_MS) {
            // 冷却期内不丢弃方向变化，稍后重试，避免停在“窗口竖屏、画面横屏”。
            scheduleDisplayOrientationCheck(
                ORIENTATION_CHANGE_COOLDOWN_MS - (now2 - lastOrientationChangeAt)
            )
            return
        }
        lastOrientationChangeAt = now2
        windowLandscape = landscape
        AppLog.logI(
            "AppWindowHostView DisplayManager 方向变化 landscape=$landscape " +
                    "displayId=$displayId size=${widthPixels}x$heightPixels rotation=$rotation"
        )
        callbackOrientationChanged(landscape)
    }

    private fun callbackOrientationChanged(landscape: Boolean) {
        callbacks.onWindowOrientationChanged(landscape)
    }

    companion object {
        /**
         * 用户最近一次触摸的窗口虚拟屏 displayId。
         *
         * <p>由窗口板 / 窗口宿主在收到 DOWN 触摸时更新，虚拟屏释放时清理；
         * 语音“键盘输入”等全局能力据此定位用户当前正在操作的窗口。</p>
         */
        @Volatile
        var currentTouchDisplayId: Int = -1
            private set

        /** 记录一次真实触摸落在哪个窗口虚拟屏上。 */
        fun updateCurrentTouchDisplayId(displayId: Int) {
            if (displayId > 0) {
                currentTouchDisplayId = displayId
            }
        }

        /** 虚拟屏释放时清理与它绑定的当前触控 displayId。 */
        fun clearCurrentTouchDisplayId(displayId: Int) {
            if (displayId > 0 && currentTouchDisplayId == displayId) {
                currentTouchDisplayId = -1
            }
        }

        private const val TAG = "AppWindowHost"
        const val DISPLAY_ORIENTATION_DEBOUNCE_MS = 50L
        const val ORIENTATION_CHANGE_COOLDOWN_MS = 800L

        /** resize 虚拟屏后等待系统稳定逻辑尺寸 / rotation 的时间。 */
        const val RESIZE_SETTLE_MS = 250L

        /** 虚拟屏尺寸变化小于该像素数时视为取整抖动，不触发 VirtualDisplay.resize。 */
        const val DISPLAY_RESIZE_TOLERANCE_PX = 2

        /** 相对容差：高度调节时窗口比例取整可能漂移不到 1%，不触发虚拟屏 resize。 */
        const val DISPLAY_RESIZE_TOLERANCE_RATIO = 0.015f

        /** 应用启动中重试读取 displayInfo 的间隔。 */
        const val ORIENTATION_RETRY_MS = 300L

        /** 触摸速度补偿的目标密度：按主流手机（420dpi）的甩动手感对齐。 */
        const val REFERENCE_TOUCH_DENSITY_DPI = 420f

        /** 速度补偿上限，避免极小窗口被放大到失控。 */
        const val MAX_TOUCH_VELOCITY_GAIN = 2.0f

        /** 创建虚拟屏期间 TextureView Surface 被重建时，最多自动重建几次。 */
        const val MAX_SURFACE_RECREATE_RETRY = 2
    }

}
