package com.sven.cardesk.widget

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.core.display.SecondaryDisplayManager
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.databinding.ViewAppWindowContentBinding
import com.sven.cardesk.input.InputClient
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Hosts a third-party app inside one desktop window.
 *
 * The app is launched into an app-owned virtual display. The virtual display output is rendered
 * into the TextureView, and touch events are forwarded to the virtual display. This keeps every
 * Activity of the app inside this window.
 */
class AppWindowHostView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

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
    private var requestedPackage: String? = null
    private var requestedLabel: String? = null
    private var currentPackage: String? = null
    private var displayWidth = 0
    private var displayHeight = 0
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
    private val inputClient = InputClient(context)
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
                surfaceTexture.setDefaultBufferSize(width, height)
                outputSurface?.release()
                outputSurface = Surface(surfaceTexture)
                displayWidth = width
                displayHeight = height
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
                surfaceTexture.setDefaultBufferSize(width, height)
                if (!resizeDeferred) {
                    resizeVirtualDisplay(width, height)
                }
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
        requestedPackage = packageName
        requestedLabel = label ?: resolveLabel(packageName)
        // The TextureView must be visible to obtain a SurfaceTexture; the
        // virtual display is created from that surface in onSurfaceTextureAvailable.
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
        if (deferred) return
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

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        displayWidth = width
        displayHeight = height
        content.appTexture.surfaceTexture?.setDefaultBufferSize(width, height)
        if (resizeDeferred) {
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
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (content.appTexture.isAvailable && outputSurface == null && width > 0 && height > 0) {
            val surfaceTexture = content.appTexture.surfaceTexture ?: return
            surfaceTexture.setDefaultBufferSize(width, height)
            outputSurface = Surface(surfaceTexture)
            displayWidth = width
            displayHeight = height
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

    private fun createVirtualDisplay() {
        val surface = outputSurface ?: return
        if (displayWidth <= 0 || displayHeight <= 0) return
        val width = displayWidth
        val height = displayHeight
        val name = "${SecondaryDisplayManager.WINDOW_DISPLAY_PREFIX}${hashCode()}"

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
            showLaunchError(requestedPackage, R.string.window_display_failed)
        } else {
            ensureInputServer()
        }
    }

    private fun ensureInputServer() {
        if (directInjectionAvailable || inputClient.isConnected()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastInputServerStartAt < INPUT_SERVER_RETRY_MS) return
        lastInputServerStartAt = now
        inputServerExecutor.execute { inputClient.start() }
    }

    /**
     * Prefer the hidden DisplayManagerGlobal + VirtualDisplayConfig path so trusted/secure
     * system flags reach DisplayManagerService. Fall back to the public DisplayManager API
     * on images that restrict the hidden class.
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
                    displayDensityDpi(width),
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
            ).newInstance(name, width, height, displayDensityDpi(width))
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
            create.invoke(
                global,
                context,
                null,
                config,
                null,
                Handler(Looper.getMainLooper())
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
        var flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                FLAG_SUPPORTS_TOUCH or
                FLAG_DESTROY_CONTENT_ON_REMOVAL or
                FLAG_TRUSTED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            flags = flags or FLAG_ALWAYS_UNLOCKED
        }
        if (includeFocus && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            flags = flags or FLAG_OWN_FOCUS
        }
        return flags
    }

    private fun resizeVirtualDisplay(width: Int, height: Int) {
        if (resizeDeferred || width <= 0 || height <= 0) return
        val display = virtualDisplay ?: return
        runCatching { display.resize(width, height, displayDensityDpi(width)) }
            .onFailure { Log.d(TAG, "Unable to resize virtual display", it) }
    }

    private fun launchRequestedApp() {
        val packageName = requestedPackage ?: return
        val label = requestedLabel ?: resolveLabel(packageName)
        val display = virtualDisplay ?: return
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent == null) {
            showLaunchError(packageName, R.string.window_start_failed)
            onAppChanged?.invoke(null)
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val options = ActivityOptions.makeBasic()
            .setLaunchDisplayId(display.display.displayId)
            .setLaunchBounds(Rect(0, 0, displayWidth, displayHeight))
        try {
            context.startActivity(launchIntent, options.toBundle())
            currentPackage = packageName
            startTaskPinning(packageName, display.display.displayId)
            appLaunchFailed = false
            content.appTexture.visibility = VISIBLE
            content.appPlaceholder.visibility = GONE
            content.placeholderStatus.visibility = View.GONE
            content.placeholderAppIcon.visibility = View.GONE
            onAppChanged?.invoke(label)
        } catch (error: Exception) {
            stopTaskPinning()
            Log.w(TAG, "Unable to launch $packageName in window", error)
            showLaunchError(packageName, R.string.window_start_failed)
            onAppChanged?.invoke(null)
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
        stopTaskPinning()
        virtualDisplay?.display?.displayId?.let {
            SecondaryDisplayManager.finishTasksOnDisplay(it)
        }
        virtualDisplay?.release()
        virtualDisplay = null
        currentPackage = null
        inputServerExecutor.execute { inputClient.stop() }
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
            .coerceAtLeast(DisplayUtils.dip2px(40f))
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
                IconUtils.rounded(context, packageManager.getApplicationIcon(pkg))
            }.getOrNull()
        }
        content.placeholderAppIcon.setImageDrawable(icon)
        content.placeholderAppIcon.visibility = if (icon != null) View.VISIBLE else View.GONE
        content.placeholderStatus.text = context.getString(titleRes) + " · " + label
        content.placeholderStatus.visibility = View.VISIBLE
    }

    private fun forwardTouch(event: MotionEvent) {
        val display = virtualDisplay ?: return
        if (displayWidth <= 0 || displayHeight <= 0 || width <= 0 || height <= 0) return
        val scaleX = displayWidth.toFloat() / width.toFloat()
        val scaleY = displayHeight.toFloat() / height.toFloat()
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
            val copy = MotionEvent.obtain(event)
            if (scaleX != 1f || scaleY != 1f) {
                val matrix = Matrix().apply { setScale(scaleX, scaleY) }
                copy.transform(matrix)
            }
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
            val serverEvent = MotionEvent.obtain(event)
            if (scaleX != 1f || scaleY != 1f) {
                val matrix = Matrix().apply { setScale(scaleX, scaleY) }
                serverEvent.transform(matrix)
            }
            inputSendExecutor.execute {
                inputClient.send(serverEvent, displayId)
                serverEvent.recycle()
            }
            return
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_UP ->
                sendRootGesture(displayId, scaleX, scaleY, event.eventTime)

            MotionEvent.ACTION_CANCEL ->
                touchMaxDistance = 0f
        }
    }

    private fun sendRootGesture(displayId: Int, scaleX: Float, scaleY: Float, eventTime: Long) {
        val startX = (touchDownX * scaleX).roundToInt()
        val startY = (touchDownY * scaleY).roundToInt()
        val endX = (touchLastX * scaleX).roundToInt()
        val endY = (touchLastY * scaleY).roundToInt()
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
        const val TARGET_WINDOW_WIDTH_DP = 360f
        const val MIN_WINDOW_DENSITY_DPI = 160
        const val MAX_WINDOW_DENSITY_DPI = 420
        const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        const val FLAG_TRUSTED = 1 shl 10
        const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        const val FLAG_OWN_FOCUS = 1 shl 14
    }
}
