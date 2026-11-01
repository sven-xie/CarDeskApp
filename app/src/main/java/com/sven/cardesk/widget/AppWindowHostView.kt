package com.sven.cardesk.widget

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.Display
import android.view.InputEvent
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.SettingsActivity
import com.sven.cardesk.core.display.ScrcpyAppLauncher
import com.sven.cardesk.core.display.SecondaryDisplayManager
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ViewAppWindowContentBinding
import com.sven.cardesk.input.InputClient
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.orderassistant.OrderAssistantWindow
import com.sven.cardesk.orderassistant.OcrFrame
import com.sven.cardesk.orderassistant.OrderOcrHelper
import com.sven.cardesk.orderassistant.RobotOrderBridge
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils
import androidx.core.content.ContextCompat
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.order.RemoteAdbManager
import com.sven.cardesk.orderassistant.MyMediaTTSHelper
import com.sven.cardesk.orderassistant.OrderTtsTexts
import com.sven.cardesk.orderassistant.OrderTypes
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * 在桌面的单个窗口中承载第三方应用。
 *
 * 应用会被启动到应用自有的虚拟屏中。虚拟屏输出渲染到
 * TextureView，触摸事件则转发给虚拟屏。这样该应用的每个
 * Activity 都被限制在此窗口内。
 */
class AppWindowHostView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), OrderAssistantWindow {

    var onQuickLaunchApp: ((AppInfo) -> Unit)? = null
    var onAllAppsClick: (() -> Unit)? = null
    var onAppChanged: ((String?) -> Unit)? = null

    private val content = ViewAppWindowContentBinding.inflate(
        LayoutInflater.from(context),
        this,
        true
    )
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val packageManager = context.packageManager

    private var virtualDisplay: VirtualDisplay? = null
    private var outputSurface: Surface? = null
    private var glRenderer: OrderWindowRenderer? = null
    private var virtualDisplaySurface: Surface? = null

    @Volatile
    private var orderHashListener: ((OrderOcrHelper.RoiHashResult) -> Unit)? = null

    @Volatile
    private var hashRoiLeft = 0f

    @Volatile
    private var hashRoiTop = 0.8f

    @Volatile
    private var hashRoiRight = 1f

    @Volatile
    private var hashRoiBottom = 1f
    private var requestedPackage: String? = null
    private var requestedLabel: String? = null
    private var currentPackage: String? = null
    private var displayWidth = 0
    private var displayHeight = 0
    private var hostWidth = 0
    private var hostHeight = 0
    private var textureScale = 1f
    private var textureOffsetX = 0f
    private var textureOffsetY = 0f
    private var virtualDisplayDensity = 0
    private var currentAppResizeable = true
    private var resizeDeferred = false
    private var quickLaunchApps: List<AppInfo> = emptyList()
    private var appLaunchFailed = false
    private var pendingWindowRestore: String? = null
    private val quickLaunchAdapter = QuickLaunchAdapter { app ->
        onQuickLaunchApp?.invoke(app)
    }
    private val taskPinHandler = Handler(Looper.getMainLooper())
    private var taskPinRunnable: Runnable? = null

    val currentPackageName: String?
        get() = currentPackage ?: requestedPackage

    val currentLabel: String?
        get() = requestedLabel

    private val inputManager: Any? = context.getSystemService(Context.INPUT_SERVICE)
    private val injectInputMethod = runCatching {
        inputManager?.javaClass?.methods?.firstOrNull {
            it.name == "injectInputEvent" && it.parameterTypes.size == 2
        }
    }.getOrNull()
    private val setDisplayIdMethod = runCatching {
        MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }.getOrNull() ?: runCatching {
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }.getOrNull()
    private val directInjectionAvailable: Boolean by lazy {
        injectInputMethod != null &&
                setDisplayIdMethod != null &&
                context.checkSelfPermission("android.permission.INJECT_EVENTS") ==
                PackageManager.PERMISSION_GRANTED
    }
    private val rootInputExecutor = Executors.newSingleThreadExecutor()
    private val inputServerExecutor = Executors.newSingleThreadExecutor()
    private val inputSendExecutor = Executors.newSingleThreadExecutor()
    private val resizeTaskHandler = Handler(Looper.getMainLooper())
    private var pendingTaskResize: Runnable? = null
    private var lastTaskResizeAt = 0L
    private var latestResizeDisplayId = -1
    private var latestResizeWidth = 0
    private var latestResizeHeight = 0
    private val inputClient = InputClient(context)
    private val launchCompatExecutor = Executors.newSingleThreadExecutor()
    private var pendingLaunchVerify: Runnable? = null
    private val orderGestureExecutor = Executors.newSingleThreadExecutor()
    private val tipHandler = Handler(Looper.getMainLooper())
    private val launchTaskHandler = Handler(Looper.getMainLooper())
    private var tipHideRunnable: Runnable? = null
    private val desktopPreferences by lazy { DesktopPreferences(context) }
    private var lastInputServerStartAt = 0L
    private var rootInjectionFallback = false
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchLastX = 0f
    private var touchLastY = 0f
    private var touchDownAt = 0L
    private var touchMaxDistance = 0f

    init {
        isClickable = true
        isFocusable = true
        defaultFocusHighlightEnabled = false
        content.allAppsRow.defaultFocusHighlightEnabled = false
        content.quickLaunchList.defaultFocusHighlightEnabled = false
        content.appPlaceholder.defaultFocusHighlightEnabled = false
        content.allAppsRow.setOnClickListener { onAllAppsClick?.invoke() }
        content.orderAssistantStatusBar.setOnClickListener {
            runCatching {
                context.startActivity(
                    Intent(context, SettingsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        content.quickLaunchList.layoutManager = LinearLayoutManager(
            context,
            RecyclerView.HORIZONTAL,
            false
        )
        content.quickLaunchList.adapter = quickLaunchAdapter
        content.quickLaunchList.itemAnimator = null
        content.quickLaunchList.isNestedScrollingEnabled = false
        content.appTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surfaceTexture: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                hostWidth = width
                hostHeight = height
                updateSurfaceBufferSize()
                glRenderer?.stop()
                glRenderer = null
                virtualDisplaySurface = null
                outputSurface?.release()
                outputSurface = Surface(surfaceTexture)
                if (requestedPackage != null && !resizeDeferred) {
                    createVirtualDisplay()
                    launchRequestedApp()
                }
            }

            override fun onSurfaceTextureSizeChanged(
                surfaceTexture: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                hostWidth = width
                hostHeight = height
                if (resizeDeferred) {
                    return
                }
                updateSurfaceBufferSize()
                resizeVirtualDisplay(width, height)
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                releaseVirtualDisplay()
                outputSurface?.release()
                outputSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
        }
    }

    fun launchApp(packageName: String, label: String? = null) {
        cancelLaunchVerification()
        requestedPackage = packageName
        requestedLabel = label ?: resolveLabel(packageName)
        AppLog.i("AppWindowHostView 绑定应用 $packageName label=$requestedLabel")
        // TextureView 必须可见才能获取 SurfaceTexture；
        // 虚拟屏会在 onSurfaceTextureAvailable 中基于该 surface 创建。
        content.appTexture.visibility = View.VISIBLE
        onAppChanged?.invoke(requestedLabel)
        if (currentPackage == packageName && virtualDisplay != null) {
            launchRequestedApp()
            return
        }
        if (virtualDisplay != null) {
            stopCurrentApp()
            releaseVirtualDisplay()
        }
        if (virtualDisplay == null && outputSurface != null) {
            createVirtualDisplay()
        }
        launchRequestedApp()
    }

    fun clearApp() {
        cancelLaunchVerification()
        AppLog.i("AppWindowHostView 解绑应用 ${currentPackageName}")
        stopCurrentApp()
        requestedPackage = null
        requestedLabel = null
        pendingWindowRestore = null
        releaseVirtualDisplay()
        showQuickLaunch()
        onAppChanged?.invoke(null)
    }

    fun openOnDefaultDisplay(): Boolean {
        val packageName = currentPackage ?: requestedPackage ?: return false
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        stopTaskPinning()
        releaseVirtualDisplay()
        pendingWindowRestore = packageName
        val options = ActivityOptions.makeBasic()
            .setLaunchDisplayId(Display.DEFAULT_DISPLAY)
        return runCatching {
            context.startActivity(launchIntent, options.toBundle())
            true
        }.getOrElse {
            Log.w(TAG, "Unable to open $packageName on the default display", it)
            pendingWindowRestore = null
            launchApp(packageName)
            false
        }
    }

    fun restoreInWindowIfNeeded() {
        val packageName = pendingWindowRestore ?: return
        pendingWindowRestore = null
        launchApp(packageName)
    }

    fun setResizeDeferred(deferred: Boolean) {
        resizeDeferred = deferred
        if (deferred) {
            if (virtualDisplay != null) {
                content.appTexture.visibility = View.INVISIBLE
            }
            return
        }
        content.quickLaunchList.post {
            updateQuickLaunchLayout()
            if (virtualDisplay == null &&
                outputSurface != null &&
                requestedPackage != null &&
                width > 0 &&
                height > 0
            ) {
                createVirtualDisplay()
                launchRequestedApp()
            } else {
                resizeVirtualDisplay(width, height)
                if (virtualDisplay != null && currentPackage != null) {
                    content.appTexture.visibility = View.VISIBLE
                }
                AppLog.i(
                    "AppWindowHostView resize 完成 ${width}x$height 包名=$currentPackage"
                )
            }
        }
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        hostWidth = width
        hostHeight = height
        if (resizeDeferred) {
            return
        }
        updateSurfaceBufferSize()
        content.quickLaunchList.post {
            updateQuickLaunchLayout()
            if (virtualDisplay == null &&
                outputSurface != null &&
                requestedPackage != null &&
                width > 0 &&
                height > 0
            ) {
                createVirtualDisplay()
                launchRequestedApp()
            } else {
                resizeVirtualDisplay(width, height)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (content.appTexture.isAvailable && outputSurface == null && width > 0 && height > 0) {
            val surfaceTexture = content.appTexture.surfaceTexture ?: return
            hostWidth = width
            hostHeight = height
            updateSurfaceBufferSize()
            glRenderer?.stop()
            glRenderer = null
            virtualDisplaySurface = null
            outputSurface = Surface(surfaceTexture)
            if (requestedPackage != null && !resizeDeferred) {
                createVirtualDisplay()
                launchRequestedApp()
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        releaseVirtualDisplay()
        outputSurface?.release()
        outputSurface = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (currentPackage == null || virtualDisplay == null) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        forwardTouch(event)
        return true
    }

    private fun createRenderer(): OrderWindowRenderer {
        if (!desktopPreferences.orderAssistantEnabled) {
            return WindowGlRenderer()
        }
        // 使用复制而来的 CarPhoneExtention 管线（OpenGLRunner + RemoteRobotOrderHelper）。
        RobotOrderBridge.syncSettings(
            enabled = true,
            disabledPackages = desktopPreferences.orderAssistantDisabledPackages()
        )
        return WindowGlRenderer()
    }

    private fun createVirtualDisplay() {
        val displaySurface = outputSurface ?: return
        val targetWidth = if (hostWidth > 0) hostWidth else width
        val targetHeight = if (hostHeight > 0) hostHeight else height
        if (targetWidth <= 0 || targetHeight <= 0) return
        val oldWidth = displayWidth
        val oldHeight = displayHeight
        displayWidth = targetWidth
        displayHeight = targetHeight
        updateSurfaceBufferSize()
        virtualDisplayDensity = displayDensityDpi(targetWidth)
        val width = targetWidth
        val height = targetHeight
        val name = "${SecondaryDisplayManager.WINDOW_DISPLAY_PREFIX}${hashCode()}"

        // 每个窗口一个 GL 渲染器：虚拟屏写入渲染器的
        // SurfaceTexture，GL 线程将其渲染到 TextureView 并计算 roiHash。
        val renderer = glRenderer ?: createRenderer().also { glRenderer = it }
        renderer.setRoi(hashRoiLeft, hashRoiTop, hashRoiRight, hashRoiBottom)
        val currentListener = orderHashListener
        val glInputSurface = renderer.start(
            displaySurface,
            width,
            height,
            currentListener?.let { callback ->
                WindowGlRenderer.Listener { hash, left, right, center, isBlack ->
                    callback(
                        OrderOcrHelper.RoiHashResult(hash, left, right, center, isBlack)
                    )
                }
            }
        )
        val surface: Surface
        if (glInputSurface != null) {
            virtualDisplaySurface = glInputSurface
            surface = glInputSurface
        } else {
            // 该 ROM 上 GL 不可用；保留旧的直接 TextureView 路径。
            glRenderer = null
            virtualDisplaySurface = null
            surface = displaySurface
        }

        val secureTrustedFlags = systemDisplayFlags(includeFocus = true)
        val secureFlags = systemDisplayFlags(includeFocus = false)
        val secureNoTrustFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                FLAG_SUPPORTS_TOUCH or
                FLAG_DESTROY_CONTENT_ON_REMOVAL
        val compatibleFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                FLAG_SUPPORTS_TOUCH or
                FLAG_DESTROY_CONTENT_ON_REMOVAL
        val privateFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                FLAG_SUPPORTS_TOUCH or
                FLAG_DESTROY_CONTENT_ON_REMOVAL

        val attempts = linkedSetOf(
            secureTrustedFlags,
            secureFlags,
            secureNoTrustFlags,
            compatibleFlags,
            privateFlags
        )
        attempts.forEach { flags ->
            if (virtualDisplay != null) return@forEach
            virtualDisplay = createVirtualDisplay(name, width, height, surface, flags)
            if (virtualDisplay != null) {
                Log.i(TAG, "Created virtual display with flags=0x${flags.toString(16)}")
            }
        }

        if (virtualDisplay == null) {
            glRenderer?.stop()
            glRenderer = null
            virtualDisplaySurface = null
            AppLog.w("AppWindowHostView 创建虚拟屏失败 name=$name ${width}x${height}")
            showLaunchError(requestedPackage, R.string.window_display_failed)
        } else {
            ensureInputServer()
            AppLog.i(
                "AppWindowHostView 创建虚拟屏成功 name=$name ${width}x$height " +
                        "displayId=${virtualDisplay?.display?.displayId}"
            )
            notifyOrderAssistantSizeChanged(oldWidth, oldHeight, width, height)
        }

        val phonePushVideoInfo =
            RemoteAdbManager.getInstance().getPhonePushVideoInfo(currentPackageName)
        phonePushVideoInfo?.displayId = virtualDisplay?.display?.displayId ?: -1
    }

    private fun ensureInputServer() {
        if (directInjectionAvailable || inputClient.isConnected()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastInputServerStartAt < INPUT_SERVER_RETRY_MS) return
        lastInputServerStartAt = now
        inputServerExecutor.execute { inputClient.start() }
    }

    /**
     * 优先使用隐藏的 DisplayManagerGlobal + VirtualDisplayConfig 路径，
     * 使 trusted/secure 系统标记能够传递到 DisplayManagerService。
     * 在限制该隐藏类的系统镜像上回退到公开的 DisplayManager API。
     */
    private fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        surface: Surface,
        flags: Int
    ): VirtualDisplay? {
        return createSystemVirtualDisplay(name, width, height, surface, flags)
            ?: runCatching {
                displayManager?.createVirtualDisplay(
                    name,
                    width,
                    height,
                    virtualDisplayDensity,
                    surface,
                    flags
                )
            }.onFailure {
                Log.w(TAG, "Unable to create virtual display with flags $flags", it)
            }.getOrNull()
    }

    private fun createSystemVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        surface: Surface,
        flags: Int
    ): VirtualDisplay? {
        return runCatching {
            val builderClass =
                Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
            val builder = builderClass.getConstructor(
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).newInstance(name, width, height, virtualDisplayDensity)
            builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
            builderClass.getMethod("setFlags", Int::class.javaPrimitiveType)
                .invoke(builder, flags)
            val config = builderClass.getMethod("build").invoke(builder)
            val configClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
            val callbackClass =
                Class.forName("android.hardware.display.VirtualDisplay\$Callback")
            val globalClass =
                Class.forName("android.hardware.display.DisplayManagerGlobal")
            val global = globalClass.getMethod("getInstance").invoke(null)
            val create = globalClass.methods.firstOrNull { method ->
                method.name == "createVirtualDisplay" &&
                        method.parameterTypes.size == 5 &&
                        method.parameterTypes[2] == configClass &&
                        method.parameterTypes[3] == callbackClass
            } ?: return null
            val lastType = create.parameterTypes.lastOrNull()
            val mainHandler = Handler(Looper.getMainLooper())
            val callbackTarget: Any = when {
                lastType == java.util.concurrent.Executor::class.java ->
                    java.util.concurrent.Executor { command -> mainHandler.post(command) }

                lastType == Handler::class.java -> mainHandler
                else -> return null
            }
            create.invoke(
                global,
                context,
                null,
                config,
                null,
                callbackTarget
            ) as? VirtualDisplay
        }.onFailure {
            Log.d(TAG, "DisplayManagerGlobal path unavailable", it)
        }.getOrNull()
    }

    private fun displayDensityDpi(widthPx: Int): Int {
        if (widthPx <= 0) return resources.displayMetrics.densityDpi
        return (widthPx * 160f / TARGET_WINDOW_WIDTH_DP)
            .roundToInt()
            .coerceIn(MIN_WINDOW_DENSITY_DPI, MAX_WINDOW_DENSITY_DPI)
    }

    private fun systemDisplayFlags(includeFocus: Boolean): Int {
        // 与 CarPhoneExtention 的 flag 组合/版本守卫保持一致。在旧 ROM 上
        // 传入特定版本才有的 flag（尤其是 OWN_FOCUS / DEVICE_DISPLAY_GROUP / TRUSTED）
        // 会被 DisplayManager 拒绝，并导致虚拟屏创建失败。
        var flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                FLAG_SUPPORTS_TOUCH or
                FLAG_DESTROY_CONTENT_ON_REMOVAL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            flags = flags or
                    FLAG_TRUSTED or
                    FLAG_OWN_DISPLAY_GROUP or
                    FLAG_ALWAYS_UNLOCKED or
                    FLAG_TOUCH_FEEDBACK_DISABLED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                flags = flags or FLAG_DEVICE_DISPLAY_GROUP
                if (includeFocus) {
                    flags = flags or FLAG_OWN_FOCUS
                }
            }
        }
        return flags
    }

    private fun resizeVirtualDisplay(width: Int, height: Int) {
        if (resizeDeferred || width <= 0 || height <= 0) return
        val display = virtualDisplay ?: return
        val oldWidth = displayWidth
        val oldHeight = displayHeight
        displayWidth = width
        displayHeight = height
        updateSurfaceBufferSize()
        glRenderer?.resize(width, height)
        if (virtualDisplayDensity <= 0) virtualDisplayDensity = displayDensityDpi(width)
        runCatching { display.resize(width, height, virtualDisplayDensity) }
            .onFailure { Log.d(TAG, "Unable to resize virtual display", it) }
        if (currentAppResizeable) {
            scheduleTaskResize(display.display.displayId, width, height)
        }
        notifyOrderAssistantSizeChanged(oldWidth, oldHeight, width, height)
    }

    /** 虚拟屏尺寸真正变化后，通知接单助手重置该窗口的识别逻辑。 */
    private fun notifyOrderAssistantSizeChanged(
        oldWidth: Int,
        oldHeight: Int,
        width: Int,
        height: Int
    ) {
        if (oldWidth <= 0 || oldHeight <= 0) return
        if (oldWidth == width && oldHeight == height) return
        OrderAssistantEngine.onWindowSizeChanged(this)
    }

    private fun updateSurfaceBufferSize() {
        val width = if (virtualDisplay != null) displayWidth else hostWidth
        val height = if (virtualDisplay != null) displayHeight else hostHeight
        if (width > 0 && height > 0) {
            content.appTexture.surfaceTexture?.setDefaultBufferSize(width, height)
        }
        updateTextureTransform()
    }

    private fun updateTextureTransform() {
        if (displayWidth <= 0 || displayHeight <= 0 || hostWidth <= 0 || hostHeight <= 0) {
            textureScale = 1f
            textureOffsetX = 0f
            textureOffsetY = 0f
            content.appTexture.setTransform(Matrix())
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
        content.appTexture.setTransform(
            Matrix().apply {
                setScale(xScale, yScale)
                postTranslate(dx, dy)
            }
        )
    }

    private fun toDisplayX(x: Float): Float = (x - textureOffsetX) / textureScale

    private fun toDisplayY(y: Float): Float = (y - textureOffsetY) / textureScale

    private fun transformToDisplay(event: MotionEvent): MotionEvent {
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

    private fun scheduleTaskResize(displayId: Int, width: Int, height: Int) {
        latestResizeDisplayId = displayId
        latestResizeWidth = width
        latestResizeHeight = height
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastTaskResizeAt
        if (elapsed >= TASK_RESIZE_INTERVAL_MS) {
            lastTaskResizeAt = now
            performTaskResize(displayId, width, height)
        }
        if (pendingTaskResize != null) return
        val delay = if (elapsed >= TASK_RESIZE_INTERVAL_MS) {
            TASK_RESIZE_INTERVAL_MS
        } else {
            TASK_RESIZE_INTERVAL_MS - elapsed
        }
        val runnable = Runnable {
            pendingTaskResize = null
            lastTaskResizeAt = SystemClock.elapsedRealtime()
            performTaskResize(
                latestResizeDisplayId,
                latestResizeWidth,
                latestResizeHeight
            )
        }
        pendingTaskResize = runnable
        resizeTaskHandler.postDelayed(runnable, delay)
    }

    private fun performTaskResize(displayId: Int, width: Int, height: Int) {
        if (context.checkSelfPermission("android.permission.MANAGE_ACTIVITY_TASKS") ==
            PackageManager.PERMISSION_GRANTED
        ) {
            SecondaryDisplayManager.resizeTaskOnDisplay(displayId, width, height)
        }
        if (inputClient.isConnected()) {
            inputSendExecutor.execute {
                inputClient.sendResize(displayId, width, height)
            }
        }
    }

    private fun launchRequestedApp() {
        val packageName = requestedPackage ?: return
        val label = requestedLabel ?: resolveLabel(packageName)
        val display = virtualDisplay ?: return
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent == null) {
            Log.w(TAG, "No launch intent for $packageName; trying scrcpy-style fallback")
            launchWithCompatibility(packageName, label, display.display.displayId)
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = packageManager.resolveActivity(launchIntent, 0)
        val activityInfo = resolved?.activityInfo
        val resizeableField = runCatching {
            ActivityInfo::class.java.getField("resizeableActivity")
        }.getOrNull()
        val declaresResizeable = resizeableField != null && activityInfo != null &&
                runCatching { resizeableField.getBoolean(activityInfo) }.getOrDefault(false)
        currentAppResizeable = activityInfo != null &&
                (declaresResizeable || (activityInfo.flags and FLAG_RESIZEABLE_FOR_SCREENS) != 0)
        val options = ActivityOptions.makeBasic()
            .setLaunchDisplayId(display.display.displayId)
            .setLaunchBounds(Rect(0, 0, displayWidth, displayHeight))
        try {
            context.startActivity(launchIntent, options.toBundle())
            markLaunchSuccess(packageName, label, display.display.displayId)
            scheduleLaunchVerification(packageName, label, display.display.displayId)
        } catch (error: Exception) {
            Log.w(
                TAG,
                "Unable to launch $packageName in window; trying scrcpy-style fallback",
                error
            )
            launchWithCompatibility(packageName, label, display.display.displayId)
        }
    }

    private fun markLaunchSuccess(packageName: String, label: String, displayId: Int) {
        currentPackage = packageName
        startTaskPinning(packageName, displayId)
        appLaunchFailed = false
        content.appTexture.visibility = VISIBLE
        content.appPlaceholder.visibility = GONE
        content.placeholderStatus.visibility = View.GONE
        content.placeholderAppIcon.visibility = View.GONE
        onAppChanged?.invoke(label)
        AppLog.i("AppWindowHostView 显示应用 $packageName 于虚拟屏 displayId=$displayId")
    }

    /**
     * 部分应用会静默忽略 launchDisplayId。如果没有任何任务出现（且任务固定
     * 看门狗也无法迁移已有任务），则改用 scrcpy 的 `am start --display` 机制。
     */
    private fun scheduleLaunchVerification(packageName: String, label: String, displayId: Int) {
        cancelLaunchVerification()
        val runnable = Runnable {
            if (requestedPackage != packageName ||
                virtualDisplay?.display?.displayId != displayId
            ) {
                return@Runnable
            }
            // 出现可见画面即说明常规启动成功，即使在该 ROM 上
            // 无法枚举到任务。
            if (!isWindowContentBlank()) return@Runnable
            launchCompatExecutor.execute {
                if (requestedPackage != packageName) return@execute
                if (SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)) {
                    if (glRenderer != null) {
                        launchTaskHandler.post { fallbackToDirectDisplay() }
                    }
                    return@execute
                }
                if (SecondaryDisplayManager.hasTaskForPackage(packageName)) {
                    SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId)
                    return@execute
                }
                val outcome = ScrcpyAppLauncher.launch(context, packageName, displayId, inputClient)
                launchTaskHandler.post {
                    if (requestedPackage != packageName ||
                        virtualDisplay?.display?.displayId != displayId
                    ) {
                        return@post
                    }
                    if (outcome.success) {
                        markLaunchSuccess(packageName, label, displayId)
                    } else {
                        stopTaskPinning()
                        showLaunchError(packageName, R.string.window_start_failed)
                        onAppChanged?.invoke(null)
                    }
                }
            }
        }
        pendingLaunchVerify = runnable
        launchTaskHandler.postDelayed(runnable, LAUNCH_VERIFY_DELAY_MS)
    }

    private fun launchWithCompatibility(packageName: String, label: String, displayId: Int) {
        cancelLaunchVerification()
        content.placeholderStatus.text =
            context.getString(R.string.window_launch_compat, label)
        content.placeholderStatus.visibility = View.VISIBLE
        launchCompatExecutor.execute {
            if (requestedPackage != packageName) return@execute
            val outcome = ScrcpyAppLauncher.launch(context, packageName, displayId, inputClient)
            launchTaskHandler.post {
                if (requestedPackage != packageName ||
                    virtualDisplay?.display?.displayId != displayId
                ) {
                    return@post
                }
                if (outcome.success) {
                    markLaunchSuccess(packageName, label, displayId)
                } else {
                    Log.w(TAG, "Compatibility launch failed for $packageName: ${outcome.message}")
                    stopTaskPinning()
                    showLaunchError(packageName, R.string.window_start_failed)
                    onAppChanged?.invoke(null)
                }
            }
        }
    }

    /**
     * 如果 GL 输出持续为黑屏（例如受保护内容无法被该
     * EGL 上下文采样），则把虚拟屏切回直接的 TextureView surface。
     */
    private fun fallbackToDirectDisplay() {
        val display = virtualDisplay ?: return
        val direct = outputSurface ?: return
        if (virtualDisplaySurface == null) return
        runCatching {
            glRenderer?.stop()
            glRenderer = null
            virtualDisplaySurface = null
            display.surface = direct
            updateSurfaceBufferSize()
            Log.i(TAG, "Fell back to direct TextureView display output")
        }.onFailure {
            Log.w(TAG, "Unable to fall back to direct display output", it)
        }
    }

    private fun cancelLaunchVerification() {
        pendingLaunchVerify?.let { launchTaskHandler.removeCallbacks(it) }
        pendingLaunchVerify = null
    }

    private fun isWindowContentBlank(): Boolean {
        val bitmap = orderCaptureBitmap() ?: return true
        return try {
            val stepX = maxOf(1, bitmap.width / BLANK_CHECK_SAMPLE)
            val stepY = maxOf(1, bitmap.height / BLANK_CHECK_SAMPLE)
            var bright = 0
            var total = 0
            var y = stepY / 2
            while (y < bitmap.height) {
                var x = stepX / 2
                while (x < bitmap.width) {
                    val pixel = bitmap.getPixel(x, y)
                    val r = pixel shr 16 and 0xFF
                    val g = pixel shr 8 and 0xFF
                    val b = pixel and 0xFF
                    if (r + g + b > 36) bright++
                    total++
                    x += stepX
                }
                y += stepY
            }
            total == 0 || bright.toFloat() / total < 0.01f
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun stopCurrentApp() {
        val packageName = currentPackage ?: requestedPackage ?: return
        val manager = context.getSystemService(ActivityManager::class.java) ?: return
        runCatching {
            manager.javaClass.methods.firstOrNull { method ->
                method.name == "forceStopPackage" &&
                        method.parameterTypes.size == 1 &&
                        method.parameterTypes[0] == String::class.java
            }?.invoke(manager, packageName)
        }
    }

    private fun releaseVirtualDisplay() {
        cancelLaunchVerification()
        stopTaskPinning()
        val releaseDisplayId = virtualDisplay?.display?.displayId
        virtualDisplay?.display?.displayId?.let {
            SecondaryDisplayManager.finishTasksOnDisplay(it)
        }
        pendingTaskResize?.let { resizeTaskHandler.removeCallbacks(it) }
        pendingTaskResize = null
        virtualDisplay?.release()
        virtualDisplay = null
        glRenderer?.stop()
        glRenderer = null
        virtualDisplaySurface = null
        virtualDisplayDensity = 0
        displayWidth = 0
        displayHeight = 0
        updateSurfaceBufferSize()
        currentPackage = null
        inputServerExecutor.execute { inputClient.stop() }
        AppLog.i("AppWindowHostView 释放虚拟屏 displayId=$releaseDisplayId")
    }

    private fun startTaskPinning(packageName: String, displayId: Int) {
        stopTaskPinning()
        val runnable = object : Runnable {
            override fun run() {
                if (taskPinRunnable !== this) return
                SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId)
                taskPinHandler.postDelayed(this, TASK_PIN_INTERVAL_MS)
            }
        }
        taskPinRunnable = runnable
        taskPinHandler.post(runnable)
    }

    private fun stopTaskPinning() {
        taskPinRunnable?.let { taskPinHandler.removeCallbacks(it) }
        taskPinRunnable = null
    }

    fun setQuickLaunchApps(apps: List<AppInfo>) {
        content.quickLaunchList.post {
            quickLaunchApps = apps.take(3)
            quickLaunchAdapter.submit(quickLaunchApps)
            updateQuickLaunchLayout()
        }
    }

    private fun updateQuickLaunchLayout() {
        val compact = height < DisplayUtils.dip2px(210f) ||
                width < DisplayUtils.dip2px(260f)
        val horizontalPadding = DisplayUtils.dip2px(if (compact) 8f else 24f)
        content.appPlaceholder.setPadding(
            horizontalPadding,
            DisplayUtils.dip2px(if (compact) 6f else 24f),
            horizontalPadding,
            DisplayUtils.dip2px(if (compact) 6f else 24f)
        )
//        content.quickLaunchTitle.visibility = if (compact) View.GONE else View.VISIBLE
        (content.quickLaunchList.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            params.topMargin = DisplayUtils.dip2px(if (compact) 4f else 14f)
            content.quickLaunchList.layoutParams = params
        }
        (content.allAppsRow.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            params.topMargin = DisplayUtils.dip2px(if (compact) 16f else 30f)
            params.height = DisplayUtils.dip2px(if (compact) 38f else 44f)
            content.allAppsRow.setPadding(
                DisplayUtils.dip2px(if (compact) 16f else 26f),
                0,
                DisplayUtils.dip2px(if (compact) 16f else 26f),
                0
            )
            content.allAppsRow.layoutParams = params
        }

        if (appLaunchFailed) {
            content.quickLaunchTitle.visibility = View.GONE
            content.quickLaunchList.visibility = View.GONE
            content.quickLaunchEmpty.visibility = View.GONE
            content.allAppsRow.visibility = View.GONE
            return
        }
        content.allAppsRow.visibility = View.VISIBLE
        content.placeholderAppIcon.visibility = View.GONE
        val empty = quickLaunchApps.isEmpty()
        if (empty) {
            content.quickLaunchTitle.visibility = View.GONE
            content.quickLaunchList.visibility = View.GONE
        } else {
            content.quickLaunchTitle.visibility = View.VISIBLE
            content.quickLaunchList.visibility = View.VISIBLE
        }
        if (empty) return

        val availableWidth = (measuredWidth - DisplayUtils.dip2px(if (compact) 16f else 48f))
            .coerceAtLeast(DisplayUtils.dip2px(20f))
        val count = quickLaunchApps.size.coerceAtLeast(1)
        val gap = DisplayUtils.dip2px(if (compact) 6f else 10f)
        val itemPadding = DisplayUtils.dip2px(if (compact) 4f else 6f)
        val maxItemWidth = ((availableWidth - gap * (count - 1)) / count)
            .coerceAtLeast(DisplayUtils.dip2px(20f))
        val heightCap = (height * 0.28f).toInt()
            .coerceIn(DisplayUtils.dip2px(26f), DisplayUtils.dip2px(50f))
        val iconSize = (maxItemWidth - itemPadding * 2)
            .coerceIn(DisplayUtils.dip2px(26f), heightCap)
        val itemWidth = iconSize + itemPadding * 2
        quickLaunchAdapter.updateMetrics(iconSize, itemWidth, itemPadding, gap)
    }

    private fun showQuickLaunch() {
        appLaunchFailed = false
        content.appTexture.visibility = View.GONE
        content.appPlaceholder.visibility = View.VISIBLE
        content.placeholderStatus.visibility = View.GONE
        content.placeholderAppIcon.visibility = View.GONE
        content.allAppsRow.visibility = View.VISIBLE
        updateQuickLaunchLayout()
    }

    private fun showLaunchError(packageName: String?, titleRes: Int) {
        appLaunchFailed = true
        content.appTexture.visibility = View.GONE
        content.appPlaceholder.visibility = View.VISIBLE
        content.quickLaunchTitle.visibility = View.GONE
        content.quickLaunchList.visibility = View.GONE
        content.quickLaunchEmpty.visibility = View.GONE
        content.allAppsRow.visibility = View.GONE
        val label = requestedLabel ?: packageName?.let { resolveLabel(it) }
        ?: context.getString(R.string.window_empty_title)
        val icon = packageName?.let { pkg ->
            runCatching {
                IconUtils.roundedForDisplay(
                    context,
                    packageManager.getApplicationIcon(pkg)
                )
            }.getOrNull()
        }
        content.placeholderAppIcon.setImageDrawable(icon)
        content.placeholderAppIcon.visibility = if (icon != null) View.VISIBLE else View.GONE
        content.placeholderStatus.text = context.getString(titleRes) + " · " + label
        content.placeholderStatus.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------------ 接单助手

    override val orderPackageName: String?
        get() = currentPackageName

    override val orderDisplayId: Int
        get() = virtualDisplay?.display?.displayId ?: -1

    override val orderWidth: Int
        get() = displayWidth

    override val orderHeight: Int
        get() = displayHeight

    override fun orderSetRoiHashListener(
        listener: ((OrderOcrHelper.RoiHashResult) -> Unit)?
    ) {
        orderHashListener = listener
        glRenderer?.setListener(
            listener?.let { callback ->
                WindowGlRenderer.Listener { hash, left, right, center, isBlack ->
                    callback(
                        OrderOcrHelper.RoiHashResult(hash, left, right, center, isBlack)
                    )
                }
            }
        )
    }

    override fun orderSetRoiHashRegion(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        hashRoiLeft = left
        hashRoiTop = top
        hashRoiRight = right
        hashRoiBottom = bottom
        glRenderer?.setRoi(left, top, right, bottom)
    }

    override fun orderHasGlHash(): Boolean = glRenderer?.isRunning() == true

    override fun orderCaptureOcrFrame(fullPage: Boolean): OcrFrame? {
        val renderer = glRenderer
        if (renderer != null && renderer.isRunning()) {
            return renderer.captureOcrFrame(fullPage)
        }
        return null
    }

    override fun orderCaptureBitmap(targetWidth: Int, targetHeight: Int): Bitmap? {
        if (!isAttachedToWindow) return null
        if (virtualDisplay == null) return null
        if (currentPackage == null) return null
        val texture = content.appTexture
        if (!texture.isAvailable || texture.visibility != View.VISIBLE) return null
        val width = if (targetWidth > 0) targetWidth else {
            displayWidth.takeIf { it > 0 } ?: texture.width
        }
        val height = if (targetHeight > 0) targetHeight else {
            displayHeight.takeIf { it > 0 } ?: texture.height
        }
        if (width <= 0 || height <= 0) return null
        return runCatching { texture.getBitmap(width, height) }.getOrNull()
    }

    override fun orderTap(x: Float, y: Float): Boolean {
        val displayId = orderDisplayId
        if (displayId < 0 || displayWidth <= 0 || displayHeight <= 0) return false
        orderGestureExecutor.execute {
            if (!waitInputReady()) {
                return@execute
            }
            if (!directInjectionAvailable && !inputClient.isConnected()) {
                runRootInputSync("-d $displayId tap ${x.toInt()} ${y.toInt()}")
                return@execute
            }
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(now, now + TAP_DURATION_MS, MotionEvent.ACTION_UP, x, y, 0)
            try {
                injectSyntheticMotion(down, displayId)
                Thread.sleep(TAP_DURATION_MS)
                injectSyntheticMotion(up, displayId)
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                down.recycle()
                up.recycle()
            }
        }
        return true
    }

    override fun orderSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val displayId = orderDisplayId
        if (displayId < 0 || displayWidth <= 0 || displayHeight <= 0) return false
        val duration = durationMs.coerceIn(120L, 1_500L)
        val canInjectDirectly = directInjectionAvailable && !rootInjectionFallback
        orderGestureExecutor.execute {
            if (!waitInputReady()) {
                return@execute
            }
            if (!canInjectDirectly && !inputClient.isConnected()) {
                runRootInputSync(
                    "-d $displayId swipe ${startX.toInt()} ${startY.toInt()} " +
                            "${endX.toInt()} ${endY.toInt()} $duration"
                )
                return@execute
            }
            val steps = 10
            val gap = (duration / steps).coerceAtLeast(16L)
            val downTime = SystemClock.uptimeMillis()
            try {
                for (index in 0 until steps) {
                    val fraction = index / (steps - 1f)
                    val x = startX + (endX - startX) * fraction
                    val y = startY + (endY - startY) * fraction
                    val action = when (index) {
                        0 -> MotionEvent.ACTION_DOWN
                        steps - 1 -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    val event = MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        action,
                        x,
                        y,
                        0
                    )
                    try {
                        injectSyntheticMotion(event, displayId)
                    } finally {
                        event.recycle()
                    }
                    if (index < steps - 1) Thread.sleep(gap)
                }
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    override fun orderKeyTap(keyCode: Int): Boolean {
        val displayId = orderDisplayId
        if (displayId < 0) return false
        orderGestureExecutor.execute {
            if (!waitInputReady()) {
                return@execute
            }
            if (!directInjectionAvailable && !inputClient.isConnected()) {
                runRootInputSync("-d $displayId keyevent $keyCode")
                return@execute
            }
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
            val up = KeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0)
            try {
                injectSyntheticKey(down, displayId)
                Thread.sleep(20)
                injectSyntheticKey(up, displayId)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                // KeyEvent 未提供 recycle()；由平台负责回收。
            }
        }
        return true
    }

    override fun showOrderAssistantStatus(type: Int, disabled: Boolean, enabled: Boolean) {
        tipHandler.post {
            val style = desktopPreferences.orderAssistantTopTipStyle
            val bar = content.orderAssistantStatusBar
            val icon = content.orderAssistantStatusIcon
            val textView = content.orderAssistantStatusText
            val label: String
            val background: Int
            when {
                !enabled -> {
                    bar.visibility = View.GONE
                    return@post
                }

                disabled -> {
                    label = "接单助手-已暂停，手动管理中"
                    background = R.drawable.bg_order_status_black
                }

                type == OrderTypes.TYPE_START_NEW_ORDER -> {
                    label = "接单助手-开始新的行程"
                    background = R.drawable.bg_order_status_green
                }

                type == OrderTypes.TYPE_PHONE_NUMBER ||
                        type == OrderTypes.TYPE_ARRIVE_END -> {
                    label = "接单助手-行程进行中"
                    background = R.drawable.bg_order_status_green
                }

                type == OrderTypes.TYPE_LISTENING -> {
                    label = "接单助手-正在听单中"
                    background = R.drawable.bg_order_status_blue
                }

                type == OrderTypes.TYPE_NEED_START_LISTEN -> {
                    label = "接单助手-未开启听单"
                    background = R.drawable.bg_order_status_red
                }

                else -> {
                    return@post
                }
            }

            if (style == 2) {
                bar.visibility = View.GONE
                return@post
            }
            val detailed = style == 0
            val params = bar.layoutParams
            params.height = DisplayUtils.dip2px(if (detailed) 22f else 8f)
            bar.layoutParams = params
            bar.setBackgroundResource(background)
            icon.visibility = if (detailed) View.VISIBLE else View.GONE
            textView.visibility = if (detailed) View.VISIBLE else View.GONE
            textView.text = label
            bar.visibility = View.VISIBLE
        }
    }

    override fun showOrderAssistantTip(text: String?, highlight: Boolean) {
        tipHandler.post {
            val view = content.orderAssistantTip
            tipHideRunnable?.let { tipHandler.removeCallbacks(it) }
            tipHideRunnable = null
            if (text.isNullOrBlank()) {
                view.visibility = View.GONE
                view.alpha = 1f
                return@post
            }
            view.animate().cancel()
            view.alpha = 1f
            view.text = text
            view.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    context,
                    if (highlight) R.color.accent_red else R.color.accent_black
                )
            )
            view.visibility = View.VISIBLE
            val hide = Runnable {
                view.animate().alpha(0f).setDuration(220L).withEndAction {
                    view.visibility = View.GONE
                    view.alpha = 1f
                }.start()
            }
            tipHideRunnable = hide
            tipHandler.postDelayed(hide, if (highlight) 6_500L else 4_500L)
        }
    }

    override fun showNewOrderWalkingTip() {
        AppDialogManager.showConfirm(
            AppDialogConfig(
                title = context.getString(R.string.order_assistant_new_order_dialog_title),
                message = OrderTtsTexts.NEW_ORDER,
                confirmText = context.getString(R.string.common_dialog_confirm_text)
            ),
            onConfirm = {
                MyMediaTTSHelper.stop()
            }
        )
    }

    private fun waitInputReady(): Boolean {
        if (directInjectionAvailable && !rootInjectionFallback) return true
        if (inputClient.isConnected()) return true
        ensureInputServer()
        val deadline = SystemClock.elapsedRealtime() + 800L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (inputClient.isConnected()) return true
            try {
                Thread.sleep(30L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return true
    }

    private fun injectSyntheticMotion(event: MotionEvent, displayId: Int): Boolean {
        val setDisplayId = setDisplayIdMethod
        val injectInput = injectInputMethod
        if (!rootInjectionFallback && directInjectionAvailable &&
            setDisplayId != null && injectInput != null
        ) {
            val injected = runCatching {
                setDisplayId.invoke(event, displayId)
                injectInput.invoke(inputManager, event, 0)
            }.isSuccess
            if (injected) return true
            rootInjectionFallback = true
        }
        if (inputClient.isConnected()) {
            return inputClient.send(event, displayId)
        }
        runRootInputSync(
            "-d $displayId tap ${event.x.toInt()} ${event.y.toInt()}"
        )
        return true
    }

    private fun injectSyntheticKey(event: KeyEvent, displayId: Int): Boolean {
        val setDisplayId = setDisplayIdMethod
        val injectInput = injectInputMethod
        if (!rootInjectionFallback && directInjectionAvailable &&
            setDisplayId != null && injectInput != null
        ) {
            val injected = runCatching {
                setDisplayId.invoke(event, displayId)
                injectInput.invoke(inputManager, event, 0)
            }.isSuccess
            if (injected) return true
            rootInjectionFallback = true
        }
        if (inputClient.isConnected()) {
            return inputClient.sendKey(event, displayId)
        }
        runRootInputSync("-d $displayId keyevent ${event.keyCode}")
        return true
    }

    private fun runRootInputSync(arguments: String) {
        runCatching {
            ProcessBuilder("su", "-c", "/system/bin/input $arguments")
                .redirectErrorStream(true)
                .start()
                .waitFor()
        }
    }

    private fun forwardTouch(event: MotionEvent) {
        val display = virtualDisplay ?: return
        if (displayWidth <= 0 || displayHeight <= 0 || width <= 0 || height <= 0) return
        val displayId = display.display.displayId

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                touchDownAt = event.eventTime
                touchMaxDistance = 0f
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - touchDownX
                val dy = event.y - touchDownY
                touchMaxDistance = maxOf(touchMaxDistance, dx * dx + dy * dy)
            }
        }
        touchLastX = event.x
        touchLastY = event.y

        val setDisplayId = setDisplayIdMethod
        val injectInput = injectInputMethod
        if (!rootInjectionFallback && directInjectionAvailable &&
            setDisplayId != null && injectInput != null
        ) {
            val copy = transformToDisplay(event)
            val injected = runCatching {
                setDisplayId.invoke(copy, displayId)
                injectInput.invoke(inputManager, copy, 0)
            }.onFailure {
                Log.d(TAG, "Direct input injection failed; using root fallback", it)
                rootInjectionFallback = true
            }.isSuccess
            copy.recycle()
            if (injected) return
        }

        if (!inputClient.isConnected()) ensureInputServer()
        if (inputClient.isConnected()) {
            val serverEvent = transformToDisplay(event)
            inputSendExecutor.execute {
                inputClient.send(serverEvent, displayId)
                serverEvent.recycle()
            }
            return
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_UP ->
                sendRootGesture(displayId, event.eventTime)

            MotionEvent.ACTION_CANCEL ->
                touchMaxDistance = 0f
        }
    }

    private fun sendRootGesture(displayId: Int, eventTime: Long) {
        val startX = toDisplayX(touchDownX).roundToInt()
        val startY = toDisplayY(touchDownY).roundToInt()
        val endX = toDisplayX(touchLastX).roundToInt()
        val endY = toDisplayY(touchLastY).roundToInt()
        val duration = (eventTime - touchDownAt).coerceAtLeast(0L)
        val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        val command = when {
            touchMaxDistance > slop * slop ->
                "swipe $startX $startY $endX $endY ${duration.coerceIn(100L, 1000L)}"

            duration >= LONG_PRESS_MS ->
                "motionevent DOWN $startX $startY; sleep 0.6; " +
                        "/system/bin/input -d $displayId motionevent UP $startX $startY"

            else -> "tap $startX $startY"
        }
        runRootInput("-d $displayId $command")
    }

    private fun runRootInput(arguments: String) {
        rootInputExecutor.execute {
            runCatching {
                ProcessBuilder("su", "-c", "/system/bin/input $arguments")
                    .redirectErrorStream(true)
                    .start()
                    .waitFor()
            }.onFailure { Log.d(TAG, "Root input fallback failed", it) }
        }
    }

    private fun resolveLabel(packageName: String): String = runCatching {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)

    private companion object {
        const val TAG = "AppWindowHost"
        const val TASK_PIN_INTERVAL_MS = 700L
        const val LONG_PRESS_MS = 500L
        const val INPUT_SERVER_RETRY_MS = 2000L
        const val TAP_DURATION_MS = 35L
        const val TASK_RESIZE_INTERVAL_MS = 50L
        const val LAUNCH_VERIFY_DELAY_MS = 4_000L
        const val BLANK_CHECK_SAMPLE = 20
        const val FLAG_RESIZEABLE_FOR_SCREENS = 0x00001000
        const val TARGET_WINDOW_WIDTH_DP = 360f
        const val MIN_WINDOW_DENSITY_DPI = 160
        const val MAX_WINDOW_DENSITY_DPI = 420
        const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        const val FLAG_TRUSTED = 1 shl 10
        const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        const val FLAG_OWN_FOCUS = 1 shl 14
        const val FLAG_DEVICE_DISPLAY_GROUP = 1 shl 15
    }
}
