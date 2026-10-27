package com.sven.cardesk.orderassistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.order.AccessibilityServiceHelper
import com.sven.cardesk.order.MyRobotOrderBean
import com.sven.cardesk.order.RemoteAdbManager
import com.sven.cardesk.utils.ToastUtils
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Desktop-side order assistant.
 *
 * Design notes:
 * - OCR is the source of truth (many driver apps hide their bottom controls from accessibility).
 * - An accessibility snapshot, when available, is used only to accelerate and to improve accurate
 *   text/position for dialogs; both paths run through [OrderTextRules].
 * - Every window is monitored independently with frame-change gating, so a static page costs no
 *   OCR at all. This keeps CPU usage low even with three windows.
 * - Auto click only happens in the flows that the original assistant also automated: stopping other
 *   platforms on trip start, restarting them on trip end, second-confirmation dialogs, and the
 *   explicit "double press next track" order confirmation.
 */
object OrderAssistantEngine {

    private const val TAG = "OrderAssistant"

    // Detection/capture/OCR/decisions are driven by the copied CarPhoneExtention pipeline
    // (OpenGLRunner + RemoteRobotOrderHelper); the engine only keeps the window UI, media-key
    // confirm and voice input.
    private const val USE_COPIED_PIPELINE = false

    // AutoClickHelper.mainTextClickTimeMap dedupes by (pkg + mainTextStr) for 1000ms.
    private const val AUTO_CLICK_COOLDOWN_MS = 1_000L
    private const val MANAGE_COOLDOWN_MS = 10_000L
    private const val EXPECT_TIMEOUT_MS = 8_000L
    private const val EXPECTATION_OCR_INTERVAL_MS = 800L
    private const val MIN_CHANGE_OCR_INTERVAL_MS = 350L
    private const val VOICE_COOLDOWN_MS = 12_000L
    private const val NEW_ORDER_TTS_COOLDOWN_MS = 10_000L

    // Mirrors MyRobotOrderBean.isCaptureTimeOk(): result older than 3s is not actionable.
    private const val STALE_CLICK_INTERVAL_MS = 3_000L
    private const val END_CONFIRM_DELAY_MS = 700L
    private const val ROI_HASH_TOLERANCE = 0f
    private const val LISTENING_HASH_TOLERANCE = 0.0025f
    private const val ROI_HASH_CHANGE_TOLERANCE = 0.01f
    // CarPhoneExtention debounces bottom detection: every hash change re-arms a delayed detect,
    // and the detect window is capped so continuous animations still get one OCR.
    private const val BOTTOM_DETECT_DELAY_MS = 500L
    private const val BOTTOM_DETECT_ARRIVE_DELAY_MS = 1_200L
    private const val DETECT_WINDOW_MS = 2_000L
    private const val CACHE_SAFETY_OCR_MS = 8_000L
    private const val CACHE_SAFETY_OCR_ACTIVE_MS = 5_000L
    private const val MAX_CACHE_ENTRIES = 50

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windows = CopyOnWriteArrayList<OrderAssistantWindow>()
    private val states = HashMap<OrderAssistantWindow, OrderWindowState>()
    private val stateLock = Any()
    private val ocrExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OrderAssistant-OCR").apply { isDaemon = true }
    }

    @Volatile
    private var running = false
    private var appContext: Context? = null
    private var preferences: DesktopPreferences? = null
    private var voiceManager: OrderVoiceInputManager? = null

    private val activeTripPackage = AtomicReference<String?>(null)
    private var lastStopAllAt = 0L
    private var lastStartAllAt = 0L
    private var lastVoiceAt = 0L
    private var lastNewOrderTtsAt = 0L
    private var lastMediaNextAt = 0L
    private var mediaNextCount = 0
    private var lastAutoConfirmAt = 0L

    fun start(context: Context) {
        val application = context.applicationContext
        appContext = application
        if (preferences == null) preferences = DesktopPreferences(application)
        if (voiceManager == null) voiceManager = OrderVoiceInputManager(application)
        if (!isAssistantEnabled()) {
            running = false
            voiceManager?.stop()
            hideStatusBars()
            return
        }
        AccessibilityServiceHelper.getInstance().init()
        running = true
        if (USE_COPIED_PIPELINE) {
            RobotOrderBridge.syncSettings(
                enabled = true,
                disabledPackages = preferences?.orderAssistantDisabledPackages() ?: emptySet()
            )
            RemoteAdbManager.getInstance().setRobotOrderStatusListener { bean ->
                onCopiedRobotOrderStatus(bean)
            }
        } else {
            for (window in windows) {
                attachRoiHashListener(window)
            }
        }
        if (isAssistantEnabled()) {
            OrderAccessibilityHelper.ensureEnabled(application)
        }
        refreshStatusBars()
        AppLog.i("OrderAssistantEngine started")
    }

    /** Receives status from the copied pipeline (RemoteRobotOrderHelper -> RemoteAdbManager). */
    private fun onCopiedRobotOrderStatus(bean: MyRobotOrderBean) {
        if (!running || !isAssistantEnabled()) return
        val packageName = bean.packageName ?: return
        mainHandler.post {
            val window = findWindow(packageName) ?: return@post
            val state = synchronized(stateLock) { states[window] } ?: return@post
            synchronized(state) {
                state.type = bean.type
                state.fromType = bean.fromType
                state.mainText = bean.mainTextStr ?: ""
                state.mainRect = android.graphics.Rect(bean.mainTextRect)
                state.captureAt = System.currentTimeMillis()
            }
            updateStatusBar(window, state)
            when (bean.type) {
                OrderTypes.TYPE_PHONE_NUMBER ->
                    window.showOrderAssistantTip("接单助手 · 请报手机尾号", true)

                OrderTypes.TYPE_START_NEW_ORDER ->
                    window.showOrderAssistantTip("接单助手 · 行程中", false)

                OrderTypes.TYPE_ARRIVE_END ->
                    window.showOrderAssistantTip("接单助手 · 即将/已到达终点", false)
            }
        }
    }

    fun stop() {
        running = false
        val stateSnapshot = synchronized(stateLock) { states.values.toList() }
        stateSnapshot.forEach {
            resetRoiHashCalibration(it)
            cancelPendingDetect(it)
        }
        for (window in windows) {
            window.orderSetRoiHashListener(null)
        }
        if (USE_COPIED_PIPELINE) {
            RemoteAdbManager.getInstance().setRobotOrderStatusListener(null)
            RobotOrderBridge.syncSettings(enabled = false, disabledPackages = emptySet())
        }
        voiceManager?.stop()
        hideStatusBars()
        AppLog.i("OrderAssistantEngine stopped")
    }

    fun isRunning(): Boolean = running

    fun isAssistantEnabled(): Boolean = preferences?.orderAssistantEnabled == true

    fun refreshConfig() {
        val context = appContext ?: return
        if (isRunning() && isAssistantEnabled()) {
            OrderAccessibilityHelper.ensureEnabled(context)
            if (USE_COPIED_PIPELINE) {
                RobotOrderBridge.syncSettings(
                    enabled = true,
                    disabledPackages = preferences?.orderAssistantDisabledPackages() ?: emptySet()
                )
            }
        }
        refreshStatusBars()
    }

    /** Re-render the top status bars after the style or disabled-package list changes. */
    fun refreshTopTipStyle() {
        refreshStatusBars()
    }

    fun refreshStatusBars() {
        val enabled = running && isAssistantEnabled()
        for (window in windows) {
            val packageName = window.orderPackageName
            if (!enabled || packageName == null || !OrderTypes.isDriverApp(packageName)) {
                window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, false, false)
                continue
            }
            val state = synchronized(stateLock) { states[window] }
            window.showOrderAssistantStatus(
                state?.type ?: OrderTypes.TYPE_NONE,
                isDisabled(window),
                true
            )
        }
    }

    private fun hideStatusBars() {
        for (window in windows) {
            window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, false, false)
        }
    }

    fun onAssistantDisabled() {
        running = false
        val stateSnapshot = synchronized(stateLock) { states.values.toList() }
        stateSnapshot.forEach { resetRoiHashCalibration(it) }
        for (window in windows) {
            window.orderSetRoiHashListener(null)
        }
        activeTripPackage.set(null)
        lastStopAllAt = 0L
        lastStartAllAt = 0L
        if (USE_COPIED_PIPELINE) {
            RemoteAdbManager.getInstance().setRobotOrderStatusListener(null)
            RobotOrderBridge.syncSettings(enabled = false, disabledPackages = emptySet())
        }
        voiceManager?.stop()
        synchronized(stateLock) {
            states.values.forEach { state ->
                synchronized(state) {
                    state.expectType = OrderTypes.TYPE_NONE
                    state.expectClicked = false
                    state.fullPageRequested = false
                }
            }
        }
        hideStatusBars()
    }

    fun registerWindow(window: OrderAssistantWindow) {
        if (!windows.contains(window)) windows.add(window)
        synchronized(stateLock) {
            val packageName = window.orderPackageName
            if (packageName != null && OrderTypes.isDriverApp(packageName)) {
                states.getOrPut(window) { OrderWindowState(packageName) }
            } else {
                states.remove(window)
            }
        }
        attachRoiHashListener(window)
        if (running) refreshStatusBars()
    }

    private fun attachRoiHashListener(window: OrderAssistantWindow) {
        if (isAssistantEnabled() && OrderTypes.isDriverApp(window.orderPackageName)) {
            window.orderSetRoiHashListener { result -> onWindowRoiHash(window, result) }
            val state = synchronized(stateLock) { states[window] }
            window.orderSetRoiHashRegion(
                state?.hashLeft ?: 0f,
                state?.hashTop ?: 0.8f,
                state?.hashRight ?: 1f,
                state?.hashBottom ?: 1f
            )
        } else {
            window.orderSetRoiHashListener(null)
        }
    }

    fun unregisterWindow(window: OrderAssistantWindow) {
        window.orderSetRoiHashListener(null)
        windows.remove(window)
        val removed = synchronized(stateLock) { states.remove(window) }
        removed?.let { cancelPendingDetect(it) }
        if (removed != null && activeTripPackage.get() == removed.packageName) {
            activeTripPackage.compareAndSet(removed.packageName, null)
        }
        window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, false, false)
    }

    fun onWindowAppChanged(window: OrderAssistantWindow) {
        val previous = synchronized(stateLock) {
            val old = states.remove(window)
            val packageName = window.orderPackageName
            if (packageName != null && OrderTypes.isDriverApp(packageName)) {
                states[window] = OrderWindowState(packageName)
            }
            old
        }
        if (previous != null && activeTripPackage.get() == previous.packageName) {
            activeTripPackage.compareAndSet(previous.packageName, null)
        }
        previous?.let { cancelPendingDetect(it) }
        window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, false, false)
        attachRoiHashListener(window)
        if (running) refreshStatusBars()
    }

    fun onWindowRoiHash(
        window: OrderAssistantWindow,
        result: OrderOcrHelper.RoiHashResult
    ) {
        if (USE_COPIED_PIPELINE) return
        if (!running || !isAssistantEnabled()) return
        val state = synchronized(stateLock) { states[window] } ?: return
        if (!OrderTypes.isDriverApp(window.orderPackageName)) return
        handleWindowHash(window, state, result)
    }

    /** Called by the accessibility service with text nodes in display coordinates. */
    fun onAccessibilityLines(window: OrderAssistantWindow, lines: List<OrderTextGroup>) {
        if (USE_COPIED_PIPELINE) return
        if (!running || !isAssistantEnabled()) return
        val packageName = window.orderPackageName ?: return
        if (!OrderTypes.isDriverApp(packageName) || lines.isEmpty()) return
        val state = synchronized(stateLock) { states[window] } ?: return
        val width = window.orderWidth
        val height = window.orderHeight
        if (width <= 0 || height <= 0) return

        val result = synchronized(state) {
            val expect = activeExpect(state)
            val allowPhonePrompt = activeTripPackage.get() == packageName ||
                    state.type == OrderTypes.TYPE_START_NEW_ORDER ||
                    state.type == OrderTypes.TYPE_ARRIVE_END
            OrderTextRules.classify(
                packageName,
                lines,
                width,
                height,
                width,
                height,
                expect,
                allowPhonePrompt
            )
        }
        if (result != null) {
            // Text came from the platform, no OCR needed for this frame.
            synchronized(state) { state.lastOcrAt = System.currentTimeMillis() }
            handleClassification(window, state, result)
        } else if (System.currentTimeMillis() - state.lastOcrAt > 1_200L) {
            requestScan(window, fullPage = false)
        }
    }

    fun findWindow(packageName: String): OrderAssistantWindow? =
        windows.firstOrNull { it.orderPackageName == packageName }

    /**
     * Media key routing. Return true when the event was consumed by the assistant.
     * The compatibility switch restores the normal music behaviour.
     */
    fun handleMediaKeyEvent(keyCode: Int, action: Int): Boolean {
        if (!running || !isAssistantEnabled()) return false
        if (preferences?.orderAssistantMediaKeyCompat == true) return false
        if (driverWindows().isEmpty()) return false

        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                val window = activeTripWindow()
                if (window == null) return false
                if (action == KeyEvent.ACTION_DOWN) {
                    val now = System.currentTimeMillis()
                    if (now - lastMediaNextAt > 2_000L) {
                        mediaNextCount = 1
                        lastMediaNextAt = now
                        window.showOrderAssistantTip("接单助手 · 再按一次自动确认订单", true)
                    } else {
                        mediaNextCount++
                        lastMediaNextAt = now
                        if (mediaNextCount >= 2) {
                            mediaNextCount = 0
                            autoConfirmCurrentOrder()
                        }
                    }
                }
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                if (action == KeyEvent.ACTION_DOWN) {
                    triggerVoiceInput(manual = true)
                }
                return true
            }
        }
        return false
    }

    fun triggerVoiceInput(manual: Boolean = true) {
        if (!running || !isAssistantEnabled()) return
        val context = appContext ?: return
        if (preferences?.orderAssistantVoiceInput != true) {
            if (manual) ToastUtils.show(context, "请先在设置中开启语音识别自动输入")
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            if (manual) ToastUtils.show(context, "没有麦克风权限，请先在设置中授权")
            return
        }
        val window = activeTripWindow() ?: driverWindows().firstOrNull()
        if (window == null) {
            if (manual) ToastUtils.show(context, "当前没有正在运行的接单窗口")
            return
        }
        val manager = voiceManager ?: return
        if (manager.isListening()) {
            manager.stop()
            window.showOrderAssistantTip("接单助手 · 已取消语音输入", false)
            return
        }
        val now = System.currentTimeMillis()
        if (manual && now - lastVoiceAt < 1_500L) return
        lastVoiceAt = now
        window.showOrderAssistantTip("接单助手 · 请报手机尾号", true)
        manager.start(
            onPartial = { text ->
                window.showOrderAssistantTip("接单助手 · 正在识别：$text", false)
            },
            onResult = { text ->
                val digits = OrderVoiceInputManager.extractTailDigits(text)
                if (digits == null) {
                    window.showOrderAssistantTip("接单助手 · 未识别到 4 位尾号", true)
                } else {
                    injectDigits(window, digits)
                    window.showOrderAssistantTip("接单助手 · 已输入尾号 $digits", false)
                    val state = synchronized(stateLock) { states[window] }
                    if (state != null && preferences?.orderAssistantAutoConfirmPhone == true) {
                        synchronized(state) {
                            state.expectType = OrderTypes.TYPE_PHONE_NUMBER
                            state.expectAt = System.currentTimeMillis()
                            state.expectClicked = false
                        }
                        requestScan(window, fullPage = true, delayMs = 700L)
                    }
                }
            },
            onError = { message ->
                window.showOrderAssistantTip("接单助手 · $message", true)
            }
        )
    }

    private fun injectDigits(window: OrderAssistantWindow, digits: String) {
        val packageName = window.orderPackageName
        val accessibility = OrderAccessibilityService.instance
        if (packageName != null && accessibility != null &&
            accessibility.setTextForPackage(packageName, digits)
        ) {
            return
        }
        for (ch in digits) {
            val digit = ch - '0'
            if (digit in 0..9) {
                window.orderKeyTap(KeyEvent.KEYCODE_0 + digit)
            }
        }
    }

    /**
     * Called on the window's GL thread for every roiHash sample. State/cache decisions happen
     * synchronously here; when OCR is needed the GL thread captures the frame and its fresh
     * roiHash, then hands both to the single shared OCR thread.
     */
    private fun handleWindowHash(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        hashResult: OrderOcrHelper.RoiHashResult
    ) {
        if (!running || !isAssistantEnabled()) return
        val width = window.orderWidth
        val height = window.orderHeight
        if (width <= 0 || height <= 0) return
        if (synchronized(stateLock) { states[window] !== state }) return
        val now = System.currentTimeMillis()
        if (hashResult.isBlack) {
            cancelPendingDetect(state)
            synchronized(state) {
                state.lastRoiHash = -1f
                state.lastOcrAt = now
                state.fullPageRequested = false
            }
            return
        }
        val hashRoi = synchronized(state) {
            floatArrayOf(
                state.hashLeft,
                state.hashTop,
                state.hashRight,
                state.hashBottom
            )
        }
        val roiHash = hashResult.hash
        val expect = synchronized(state) { activeExpect(state) }
        val hasExpectation = expect != OrderTypes.TYPE_NONE
        val expectationOcr = hasExpectation && synchronized(state) {
            now - state.lastExpectationOcrAt >= EXPECTATION_OCR_INTERVAL_MS
        }
        val currentType = synchronized(state) { state.type }
        val safetyInterval = when (currentType) {
            OrderTypes.TYPE_START_NEW_ORDER,
            OrderTypes.TYPE_ARRIVE_END,
            OrderTypes.TYPE_PHONE_NUMBER -> CACHE_SAFETY_OCR_ACTIVE_MS

            else -> CACHE_SAFETY_OCR_MS
        }
        val safetyOcr = synchronized(state) {
            state.lastOcrAt != 0L && now - state.lastOcrAt >= safetyInterval
        }
        val fullPage = synchronized(state) { state.fullPageRequested }

        // Mirrors checkIsAlreadyRobotOrderStatus(): when the new hash already maps to a cached
        // result we consume it immediately and never schedule OCR.
        if (!fullPage && !safetyOcr) {
            val cached = applyCachedRoiState(
                window,
                state,
                roiHash,
                width,
                height,
                hashRoi
            )
            if (cached) {
                synchronized(state) { state.lastRoiHash = roiHash }
                return
            }
        }

        val changed = synchronized(state) {
            state.lastRoiHash < 0f ||
                    abs(state.lastRoiHash - roiHash) > ROI_HASH_CHANGE_TOLERANCE
        }
        val forced = fullPage || expectationOcr || safetyOcr
        if (changed) {
            AppLog.i(
                "OrderAssistant roiHash changed pkg=${window.orderPackageName} " +
                        "hash=$roiHash type=$currentType forced=$forced"
            )
        }

        if (forced) {
            startWindowScan(window, state, fullPage, now, hasExpectation, changeDriven = false)
            return
        }
        if (!changed) return

        // CarPhoneExtention: remember the hash, then (re)arm a delayed bottom detect. The detect
        // runs once after the ROI stops changing and is never rescheduled while the hash is stable.
        synchronized(state) { state.lastRoiHash = roiHash }
        scheduleBottomDetect(window, state)
    }

    /**
     * CarPhoneExtention's startCheckOrderBottomUtilStatusChanged(): debounce every page change
     * with postDelayed and remove the previous callback. `firstBottomStatusChangeTime` caps how
     * long the debounce may be extended so a long animation still gets one OCR.
     */
    private fun scheduleBottomDetect(window: OrderAssistantWindow, state: OrderWindowState) {
        if (!running || !isAssistantEnabled()) return
        val now = System.currentTimeMillis()
        synchronized(state) {
            if (state.firstBottomStatusChangeTime == 0L) {
                state.firstBottomStatusChangeTime = now
            } else if (now - state.firstBottomStatusChangeTime > DETECT_WINDOW_MS) {
                // Changing for too long: keep the already armed timer instead of extending it.
                return
            }
            state.detectRunnable?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable { runBottomDetect(window, state) }
            state.detectRunnable = runnable
            val delay = if (state.type == OrderTypes.TYPE_ARRIVE_END) {
                BOTTOM_DETECT_ARRIVE_DELAY_MS
            } else {
                BOTTOM_DETECT_DELAY_MS
            }
            mainHandler.postDelayed(runnable, delay)
        }
    }

    private fun runBottomDetect(window: OrderAssistantWindow, state: OrderWindowState) {
        synchronized(state) {
            state.firstBottomStatusChangeTime = 0L
            state.detectRunnable = null
        }
        if (!running || !isAssistantEnabled()) return
        if (synchronized(stateLock) { states[window] !== state }) return
        // Run off the main thread because captureOcrFrame blocks until GL produces a frame.
        runCatching {
            ocrExecutor.execute {
                startWindowScan(
                    window,
                    state,
                    fullPage = false,
                    now = System.currentTimeMillis(),
                    hasExpectation = false,
                    changeDriven = true
                )
            }
        }
    }

    private fun cancelPendingDetect(state: OrderWindowState) {
        synchronized(state) {
            state.detectRunnable?.let { mainHandler.removeCallbacks(it) }
            state.detectRunnable = null
            state.firstBottomStatusChangeTime = 0L
        }
    }

    /**
     * Captures a frame and hands it to the OCR thread. [changeDriven] applies the minimum OCR
     * interval used for hash-triggered scans; explicit/periodic scans bypass it.
     */
    private fun startWindowScan(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        fullPage: Boolean,
        now: Long,
        hasExpectation: Boolean,
        changeDriven: Boolean
    ) {
        if (!running || !isAssistantEnabled()) return
        if (synchronized(stateLock) { states[window] !== state }) return
        if (changeDriven &&
            now - synchronized(state) { state.lastOcrAt } < MIN_CHANGE_OCR_INTERVAL_MS
        ) {
            return
        }
        if (synchronized(state) { state.ocrPending }) return

        synchronized(state) {
            if (state.fullPageRequested == fullPage) {
                state.fullPageRequested = false
            }
            if (hasExpectation) {
                state.lastExpectationOcrAt = now
            }
            state.ocrPending = true
        }

        val frame = window.orderCaptureOcrFrame(fullPage)
        if (frame == null) {
            synchronized(state) {
                state.ocrPending = false
                state.lastRoiHash = -1f
                if (fullPage) state.fullPageRequested = true
            }
            return
        }
        if (frame.hash.isBlack) {
            // No OCR is run, so the lazy bitmap is never materialised.
            synchronized(state) {
                state.ocrPending = false
                state.lastOcrAt = now
                state.lastRoiHash = -1f
            }
            return
        }
        synchronized(state) {
            state.lastRoiHash = frame.hash.hash
        }
        val frameRoi = floatArrayOf(
            frame.roiLeft,
            frame.roiTop,
            frame.roiRight,
            frame.roiBottom
        )
        val widthAt = window.orderWidth
        val heightAt = window.orderHeight
        val expectedType = synchronized(state) { state.type }
        try {
            ocrExecutor.execute {
                try {
                    performOcr(
                        window,
                        state,
                        frame.bitmap,
                        frame.hash,
                        frameRoi,
                        fullPage,
                        widthAt,
                        heightAt,
                        expectedType
                    )
                } finally {
                    synchronized(state) { state.ocrPending = false }
                }
            }
        } catch (_: Throwable) {
            synchronized(state) { state.ocrPending = false }
        }
    }

    private fun performOcr(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        source: Bitmap,
        hashResult: OrderOcrHelper.RoiHashResult,
        hashRoi: FloatArray,
        fullPage: Boolean,
        width: Int,
        height: Int,
        expectedType: Int
    ) {
        var roi: Bitmap? = source
        try {
            if (!running || !isAssistantEnabled()) return
            if (hashResult.isBlack) return
            if (synchronized(stateLock) { states[window] !== state }) return
            val now = System.currentTimeMillis()

            if (roi == null || roi.isRecycled) return
            if (!window.orderHasGlHash() && OrderOcrHelper.isMostlyBlack(roi)) {
                synchronized(state) { state.lastOcrAt = now }
                return
            }

            synchronized(state) { state.lastOcrAt = System.currentTimeMillis() }
            val groups = OrderOcrHelper.recognize(roi) ?: return
            // source/roi is already the captured region (whole frame when fullPage, otherwise
            // roiLeft..roiBottom). Remap OCR coordinates from that cropped bitmap into full-frame
            // pixel space so classification/click mapping stays valid.
            val regionLeft = (hashRoi[0] * width).roundToInt()
            val regionTop = (hashRoi[1] * height).roundToInt()
            val regionRight = (hashRoi[2] * width).roundToInt()
            val regionBottom = (hashRoi[3] * height).roundToInt()
            val scaleX = if (source.width > 0) {
                (regionRight - regionLeft).toFloat() / source.width
            } else {
                1f
            }
            val scaleY = if (source.height > 0) {
                (regionBottom - regionTop).toFloat() / source.height
            } else {
                1f
            }
            val mapped = offsetGroups(groups, regionLeft, regionTop, scaleX, scaleY)
            if (!running || !isAssistantEnabled()) return
            if (synchronized(stateLock) { states[window] !== state }) return

            val confirmExpectation = synchronized(state) {
                state.expectType == OrderTypes.TYPE_PHONE_NUMBER &&
                        System.currentTimeMillis() - state.expectAt <= EXPECT_TIMEOUT_MS
            }
            if (confirmExpectation) {
                val confirm = OrderTextRules.classifyPhoneConfirm(
                    mapped,
                    width,
                    height,
                    width,
                    height
                )
                if (confirm != null) {
                    clickPoint(window, state, confirm.rect)
                    synchronized(state) {
                        state.expectType = OrderTypes.TYPE_NONE
                        state.expectClicked = false
                    }
                    window.showOrderAssistantTip("接单助手 · 已确认手机尾号", false)
                    requestScan(window, fullPage = false, delayMs = 900L)
                    return
                }
            }

            val allowPhonePrompt = synchronized(state) {
                activeTripPackage.get() == window.orderPackageName ||
                        state.type == OrderTypes.TYPE_START_NEW_ORDER ||
                        state.type == OrderTypes.TYPE_ARRIVE_END
            }
            val expect = synchronized(state) { activeExpect(state) }
            val result = OrderTextRules.classify(
                window.orderPackageName ?: return,
                mapped,
                width,
                height,
                width,
                height,
                expect,
                allowPhonePrompt
            )
            // A cache transition (or accessibility update) may have changed the state while OCR
            // was running; in that case the OCR result is stale.
            if (synchronized(state) { state.type } != expectedType) {
                return
            }
            if (result == null) {
                maybeHandleDidiIncomingOrder(
                    window,
                    state,
                    mapped.joinToString("") { it.text },
                    hashResult
                )
                return
            }
            val finalResult = result
            AppLog.i(
                "OrderAssistant OCR pkg=${window.orderPackageName} " +
                        "hash=${hashResult.hash} type=${finalResult.type} " +
                        "text=${finalResult.text} from=${finalResult.fromType}"
            )
            if (!fullPage &&
                finalResult.fromType != OrderTypes.FROM_CHECK_AGAIN &&
                (OrderTypes.isCaptureBottom(finalResult.fromType) ||
                        OrderTypes.isCaptureBottomRioHash(finalResult.fromType))
            ) {
                calibrateHashRoi(window, state, finalResult, height)
                updateRoiHashCache(
                    window,
                    state,
                    finalResult,
                    hashResult,
                    width,
                    height,
                    hashRoi
                )
            }
            if (!running || !isAssistantEnabled()) return
            if (synchronized(stateLock) { states[window] !== state }) return
            handleClassification(window, state, finalResult)
        } catch (t: Throwable) {
            AppLog.i("OrderAssistantEngine ocr error: $t")
        } finally {
            if (roi != null && roi !== source && !roi.isRecycled) roi.recycle()
            if (!source.isRecycled) source.recycle()
        }
    }

    /**
     * CarPhoneExtention's DIDI special case: a new-order popup can be detected from the dark
     * left/right border hash before the bottom status changes. Stop the other platforms early
     * to improve acceptance speed; if the user declines, resume them after a grace period.
     */
    private fun maybeHandleDidiIncomingOrder(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        text: String,
        hashResult: OrderOcrHelper.RoiHashResult
    ) {
        val packageName = window.orderPackageName ?: return
        if (!packageName.startsWith(OrderTypes.PACKAGE_DIDI)) return
        if (synchronized(state) { state.type } != OrderTypes.TYPE_LISTENING) return
        if (activeTripPackage.get() != null) return
        if (text.length <= 5 || text.contains("抢")) return
        if (hashResult.left > 0.2f) return
        if (abs(hashResult.left - hashResult.right) > 0.0001f) return
        AppLog.i(
            "OrderAssistant DIDI incoming popup pkg=$packageName " +
                    "left=${hashResult.left} right=${hashResult.right}"
        )
        stopOtherListeningInternal(packageName, requireActiveTrip = false)
    }

    /**
     * CarPhoneExtention-style state cache lookup. Only transitions that the original assistant
     * accepts are checked, so an unrelated page with a similar hash cannot change the state.
     */
    private fun applyCachedRoiState(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        roiHash: Float,
        width: Int,
        height: Int,
        hashRoi: FloatArray
    ): Boolean {
        val currentType = synchronized(state) { state.type }
        val targetTypes = when (currentType) {
            OrderTypes.TYPE_LISTENING -> intArrayOf(
                OrderTypes.TYPE_START_NEW_ORDER,
                OrderTypes.TYPE_NEED_START_LISTEN
            )

            OrderTypes.TYPE_START_NEW_ORDER -> intArrayOf(
                OrderTypes.TYPE_ARRIVE_END,
                OrderTypes.TYPE_NEED_START_LISTEN
            )

            OrderTypes.TYPE_ARRIVE_END -> intArrayOf(
                OrderTypes.TYPE_NEED_START_LISTEN
            )

            else -> intArrayOf()
        }

        for (type in targetTypes) {
            if (type == OrderTypes.TYPE_LISTENING) continue
            val entry = findCachedRoiHash(
                state,
                type,
                roiHash,
                width,
                height,
                hashRoi
            ) ?: continue
            AppLog.i(
                "OrderAssistant roiHash hit pkg=${window.orderPackageName} " +
                        "hash=$roiHash type=${entry.type} current=$currentType"
            )
            handleClassification(
                window,
                state,
                OrderClassification(
                    entry.type,
                    entry.text,
                    Rect(entry.rect),
                    OrderTypes.FROM_BOTTOM
                )
            )
            return true
        }

        if (currentType == OrderTypes.TYPE_LISTENING) {
            val own = findCachedRoiHash(
                state,
                OrderTypes.TYPE_LISTENING,
                roiHash,
                width,
                height,
                hashRoi
            )
            if (own != null) {
                synchronized(state) {
                    state.mainText = own.text
                    state.mainRect = Rect(own.rect)
                    state.captureAt = System.currentTimeMillis()
                    state.lastRoiHash = roiHash
                }
                return true
            }
            synchronized(state) { state.listeningRioHashSet.add(roiHash) }
        } else {
            synchronized(state) { state.listeningRioHashSet.clear() }
            val own = findCachedRoiHash(
                state,
                currentType,
                roiHash,
                width,
                height,
                hashRoi
            )
            if (own != null) {
                val pendingEnd = synchronized(state) { state.pendingEndType }
                val needHandle =
                    ((currentType == OrderTypes.TYPE_LISTENING ||
                            currentType == OrderTypes.TYPE_NEED_START_LISTEN) &&
                            activeTripPackage.get() == window.orderPackageName &&
                            pendingEnd == OrderTypes.TYPE_NONE) ||
                            ((currentType == OrderTypes.TYPE_START_NEW_ORDER ||
                                    currentType == OrderTypes.TYPE_ARRIVE_END) &&
                                    activeTripPackage.get() == null)
                if (needHandle) {
                    handleClassification(
                        window,
                        state,
                        OrderClassification(
                            currentType,
                            own.text,
                            Rect(own.rect),
                            OrderTypes.FROM_BOTTOM
                        )
                    )
                } else {
                    synchronized(state) {
                        state.mainText = own.text
                        state.mainRect = Rect(own.rect)
                        state.captureAt = System.currentTimeMillis()
                        state.lastRoiHash = roiHash
                    }
                }
                return true
            }
        }
        return false
    }

    private fun findCachedRoiHash(
        state: OrderWindowState,
        type: Int,
        roiHash: Float,
        width: Int,
        height: Int,
        hashRoi: FloatArray
    ): RioHashEntry? {
        synchronized(state) {
            val entries = state.rioHashCache[type] ?: return null
            val gap = hashGap(type)
            for (index in entries.indices.reversed()) {
                val entry = entries[index]
                if (entry.width != width || entry.height != height) continue
                if (!sameHashRoi(entry, hashRoi)) continue
                if (abs(entry.hash - roiHash) <= gap) return entry
            }
        }
        return null
    }

    private fun makeCacheEntry(
        result: OrderClassification,
        hash: Float,
        width: Int,
        height: Int,
        hashRoi: FloatArray
    ): RioHashEntry = RioHashEntry(
        result.type,
        hash,
        result.text,
        Rect(result.rect),
        result.fromType,
        width,
        height,
        hashRoi[0],
        hashRoi[1],
        hashRoi[2],
        hashRoi[3]
    )

    private fun sameCacheHash(entry: RioHashEntry, hash: Float, type: Int): Boolean =
        abs(entry.hash - hash) <= hashGap(type)

    private fun addOrUpdateCacheEntry(
        entries: MutableList<RioHashEntry>,
        result: OrderClassification,
        hash: Float,
        width: Int,
        height: Int,
        hashRoi: FloatArray
    ) {
        val existing = entries.firstOrNull { entry ->
            entry.width == width && entry.height == height &&
                    sameHashRoi(entry, hashRoi) &&
                    sameCacheHash(entry, hash, result.type)
        }
        if (existing != null) {
            existing.hash = hash
            existing.text = result.text
            existing.rect = Rect(result.rect)
            existing.fromType = result.fromType
            return
        }
        entries.add(makeCacheEntry(result, hash, width, height, hashRoi))
        AppLog.i(
            "OrderAssistant roiHash cache add type=${result.type} hash=$hash " +
                    "text=${result.text}"
        )
    }

    private fun addCacheEntry(entries: MutableList<RioHashEntry>, entry: RioHashEntry) {
        val exists = entries.any { item ->
            item.width == entry.width && item.height == entry.height &&
                    item.hashLeft == entry.hashLeft &&
                    item.hashTop == entry.hashTop &&
                    item.hashRight == entry.hashRight &&
                    item.hashBottom == entry.hashBottom &&
                    sameCacheHash(item, entry.hash, entry.type)
        }
        if (exists) return
        entries.add(entry)
        AppLog.i(
            "OrderAssistant roiHash cache add type=${entry.type} hash=${entry.hash} " +
                    "text=${entry.text}"
        )
    }

    private fun cacheHashRange(entries: List<RioHashEntry>): Pair<Float, Float> {
        if (entries.isEmpty()) return 0f to 0f
        var min = Float.MAX_VALUE
        var max = -Float.MAX_VALUE
        for (entry in entries) {
            if (entry.hash < min) min = entry.hash
            if (entry.hash > max) max = entry.hash
        }
        return min to max
    }

    /**
     * Port of OpenGLRunner.setCurRobotOrderBean. It learns the bottom ROI hash sets for every
     * order type, per window, so later hash frames can resolve the trip state without OCR.
     */
    private fun updateRoiHashCache(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        result: OrderClassification,
        hashResult: OrderOcrHelper.RoiHashResult,
        width: Int,
        height: Int,
        hashRoi: FloatArray
    ) {
        if (result.type <= 0) return
        val fromType = result.fromType
        if (!OrderTypes.isCaptureBottom(fromType) &&
            !OrderTypes.isCaptureBottomRioHash(fromType)
        ) {
            return
        }
        val pixRioHash = hashResult.hash
        if (pixRioHash < 0f) return

        var scheduleType = OrderTypes.TYPE_NONE
        synchronized(state) {
            val entries = state.rioHashCache.getOrPut(result.type) { ArrayList() }
            if (state.curCalType == OrderTypes.TYPE_NONE || state.curCalType != result.type) {
                if (state.curCalType != OrderTypes.TYPE_NONE) {
                    state.tempCacheEntry = null
                    state.curCalType = OrderTypes.TYPE_NONE
                    state.curCalCount = 0
                }
                if (result.type == OrderTypes.TYPE_LISTENING) {
                    val first = entries.firstOrNull()
                    if (first != null && first.text == result.text) {
                        state.curCalType = OrderTypes.TYPE_NONE
                        state.curCalCount = 0
                        cancelRoiHashRefresh(state)
                        addOrUpdateCacheEntry(
                            entries, result, pixRioHash, width, height, hashRoi
                        )
                        val range = cacheHashRange(entries)
                        val copyHashes = state.listeningRioHashSet.filter {
                            it > range.first - 0.02f && it < range.second + 0.02f
                        }
                        for (hash in copyHashes) {
                            addOrUpdateCacheEntry(
                                entries, result, hash, width, height, hashRoi
                            )
                        }
                        state.listeningRioHashSet.clear()
                        state.tempCacheEntry = null
                        return@synchronized
                    }
                    state.curCalType = result.type
                    state.curCalCount = 0
                    scheduleType = result.type
                    state.tempCacheEntry = makeCacheEntry(
                        result, pixRioHash, width, height, hashRoi
                    )
                } else {
                    val same = entries.firstOrNull { entry ->
                        entry.width == width && entry.height == height &&
                                sameHashRoi(entry, hashRoi) &&
                                sameCacheHash(entry, pixRioHash, result.type)
                    }
                    if (same == null) {
                        state.curCalType = result.type
                        state.curCalCount = 0
                        state.tempCacheEntry = makeCacheEntry(
                            result, pixRioHash, width, height, hashRoi
                        )
                        scheduleType = result.type
                    } else {
                        state.curCalType = OrderTypes.TYPE_NONE
                        state.curCalCount = 0
                        cancelRoiHashRefresh(state)
                    }
                }
            } else {
                if (result.type == OrderTypes.TYPE_LISTENING) {
                    if (OrderTypes.isCaptureBottomRioHash(fromType)) {
                        val temp = state.tempCacheEntry
                        val lastTempHash = temp?.hash ?: 0f
                        if (temp != null && temp.text == result.text) {
                            state.curCalType = OrderTypes.TYPE_NONE
                            state.curCalCount = 0
                            cancelRoiHashRefresh(state)
                            if (lastTempHash != 0f) {
                                addCacheEntry(entries, temp)
                            }
                            addOrUpdateCacheEntry(
                                entries, result, pixRioHash, width, height, hashRoi
                            )
                            state.tempCacheEntry = null
                        } else {
                            state.tempCacheEntry = makeCacheEntry(
                                result, pixRioHash, width, height, hashRoi
                            )
                        }
                    }
                } else {
                    val same = entries.firstOrNull { entry ->
                        entry.width == width && entry.height == height &&
                                sameHashRoi(entry, hashRoi) &&
                                sameCacheHash(entry, pixRioHash, result.type)
                    }
                    if (same != null) {
                        state.curCalType = OrderTypes.TYPE_NONE
                        state.curCalCount = 0
                        cancelRoiHashRefresh(state)
                    } else if (OrderTypes.isCaptureBottomRioHash(fromType)) {
                        val temp = state.tempCacheEntry ?: return@synchronized
                        val ocrHash = temp.hash
                        if (result.type == OrderTypes.TYPE_ARRIVE_END ||
                            result.type == OrderTypes.TYPE_START_NEW_ORDER ||
                            result.type == OrderTypes.TYPE_NEED_START_LISTEN
                        ) {
                            if (pixRioHash == ocrHash) {
                                state.curCalCount++
                                if (state.curCalCount >= 3) {
                                    addOrUpdateCacheEntry(
                                        entries,
                                        result,
                                        pixRioHash,
                                        width,
                                        height,
                                        hashRoi
                                    )
                                    cancelRoiHashRefresh(state)
                                    state.curCalType = OrderTypes.TYPE_NONE
                                    state.curCalCount = 0
                                }
                            } else {
                                state.curCalCount = 0
                                state.tempCacheEntry = makeCacheEntry(
                                    result, pixRioHash, width, height, hashRoi
                                )
                            }
                        }
                    }
                }
            }
        }
        if (scheduleType != OrderTypes.TYPE_NONE) {
            scheduleRoiHashRefresh(window, state, scheduleType)
        }
    }

    private fun scheduleRoiHashRefresh(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        type: Int
    ) {
        cancelRoiHashRefresh(state)
        val runnable = object : Runnable {
            override fun run() {
                if (!running || !isAssistantEnabled()) return
                val active = synchronized(state) {
                    state.type == type && state.curCalType == type &&
                            state.roiRefreshRunnable === this
                }
                if (!active) return
                val count = synchronized(state) { ++state.roiRefreshCount }
                if (count > 10) {
                    synchronized(state) {
                        state.roiRefreshRunnable = null
                        state.curCalType = OrderTypes.TYPE_NONE
                        state.curCalCount = 0
                        state.tempCacheEntry = null
                    }
                    return
                }
                if (window.orderHasGlHash()) {
                    val hash = synchronized(state) { state.lastRoiHash }
                    if (hash >= 0f) {
                        val text: String
                        val rect: Rect
                        val roi: FloatArray
                        synchronized(state) {
                            text = state.mainText
                            rect = Rect(state.mainRect)
                            roi = floatArrayOf(
                                state.hashLeft,
                                state.hashTop,
                                state.hashRight,
                                state.hashBottom
                            )
                        }
                        updateRoiHashCache(
                            window,
                            state,
                            OrderClassification(
                                type,
                                text,
                                rect,
                                OrderTypes.FROM_BOTTOM_FOR_RIO_HASH
                            ),
                            OrderOcrHelper.RoiHashResult(hash, 0f, 0f, 0f, false),
                            window.orderWidth,
                            window.orderHeight,
                            roi
                        )
                    }
                }
                synchronized(state) {
                    if (state.type == type && state.curCalType == type &&
                        state.roiRefreshRunnable === this &&
                        state.roiRefreshCount <= 10
                    ) {
                        mainHandler.postDelayed(this, 1500L)
                    }
                }
            }
        }
        synchronized(state) {
            state.roiRefreshRunnable = runnable
            state.roiRefreshCount = 0
        }
        mainHandler.postDelayed(runnable, 1500L)
    }

    private fun cancelRoiHashRefresh(state: OrderWindowState) {
        val runnable = synchronized(state) {
            val current = state.roiRefreshRunnable
            state.roiRefreshRunnable = null
            state.roiRefreshCount = 0
            current
        }
        if (runnable != null) {
            mainHandler.removeCallbacks(runnable)
        }
    }

    private fun resetRoiHashCalibration(state: OrderWindowState) {
        synchronized(state) {
            cancelRoiHashRefresh(state)
            state.curCalType = OrderTypes.TYPE_NONE
            state.curCalCount = 0
            state.tempCacheEntry = null
            state.bottomCaptureCenterY = 0
            state.bottomCalibrationCount = 0
            state.ocrPending = false
        }
    }

    private fun calibrateHashRoi(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        result: OrderClassification,
        height: Int
    ) {
        val rect = result.rect
        if (height <= 0 || rect.height() <= 0) return
        if (rect.top <= height * 0.8f) return
        val centerY = rect.centerY()
        synchronized(state) {
            if (state.hashTop != 0.8f || state.hashBottom != 1f) return
            if (state.bottomCaptureCenterY == 0) {
                state.bottomCaptureCenterY = centerY
                state.bottomCalibrationCount = 0
                return
            }
            if (abs(state.bottomCaptureCenterY - centerY) < 40) {
                state.bottomCaptureCenterY = centerY
                state.bottomCalibrationCount++
                if (state.bottomCalibrationCount >= 2) {
                    updateHashRoi(window, state, rect, height)
                    state.bottomCalibrationCount = 0
                }
            } else {
                state.bottomCaptureCenterY = centerY
                state.bottomCalibrationCount = 0
            }
        }
    }

    private fun sameHashRoi(entry: RioHashEntry, hashRoi: FloatArray): Boolean {
        return abs(entry.hashLeft - hashRoi[0]) <= 0.0001f &&
                abs(entry.hashTop - hashRoi[1]) <= 0.0001f &&
                abs(entry.hashRight - hashRoi[2]) <= 0.0001f &&
                abs(entry.hashBottom - hashRoi[3]) <= 0.0001f
    }

    /**
     * Port of OpenGLRunner.resetBottomHeightScale: once the real button rect is known, focus the
     * hash ROI tightly around it so surrounding map/animation pixels cannot make the hash noisy.
     */
    private fun updateHashRoi(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        rect: Rect,
        height: Int
    ) {
        if (height <= 0 || rect.height() <= 0) return
        if (rect.top <= height * 0.8f) return
        val scale = maxOf(rect.height() * 3f / height, 0.07f)
        val posY = rect.centerY() * 1f / height - scale / 2f
        if (posY <= 0.8f || scale >= 0.2f) return
        val bottom = minOf(1f, posY + scale)
        val changed = synchronized(state) {
            if (abs(state.hashLeft - 0.02f) <= 0.0001f &&
                abs(state.hashTop - posY) <= 0.01f &&
                abs(state.hashRight - 0.98f) <= 0.0001f &&
                abs(state.hashBottom - bottom) <= 0.01f
            ) {
                false
            } else {
                state.hashLeft = 0.02f
                state.hashTop = posY
                state.hashRight = 0.98f
                state.hashBottom = bottom
                true
            }
        }
        if (changed) {
            window.orderSetRoiHashRegion(0.02f, posY, 0.98f, bottom)
        }
    }

    private fun scheduleEndConfirm(
        state: OrderWindowState,
        expectedType: Int,
        delayMs: Long
    ) {
        mainHandler.postDelayed({
            if (!running || !isAssistantEnabled()) return@postDelayed
            val stillPending = synchronized(state) {
                state.pendingEndType == expectedType &&
                        System.currentTimeMillis() - state.pendingEndAt >= delayMs
            }
            if (!stillPending) return@postDelayed
            synchronized(state) {
                state.fullPageRequested = true
                state.scanRequestedAt = System.currentTimeMillis()
            }
        }, delayMs)
    }

    private fun hashGap(type: Int): Float =
        if (type == OrderTypes.TYPE_LISTENING) {
            LISTENING_HASH_TOLERANCE
        } else {
            ROI_HASH_TOLERANCE
        }

    /**
     * Maps OCR rects from a cropped capture bitmap into full-frame pixel space.
     *
     * Mirrors CarPhoneExtention's mapping: `(coord / croppedSize * regionSize + regionOrigin)`
     * where the region is the normalized [hashRoi] origin/size of the captured area.
     */
    private fun offsetGroups(
        groups: List<OrderTextGroup>,
        offsetX: Int,
        offsetY: Int,
        scaleX: Float,
        scaleY: Float
    ): List<OrderTextGroup> {
        return groups.map { group ->
            OrderTextGroup(
                group.text,
                group.lines.map { line ->
                    val rect = Rect(line.rect)
                    val left = offsetX + (rect.left * scaleX).roundToInt()
                    val top = offsetY + (rect.top * scaleY).roundToInt()
                    val right = offsetX + (rect.right * scaleX).roundToInt()
                    val bottom = offsetY + (rect.bottom * scaleY).roundToInt()
                    rect.set(left, top, right, bottom)
                    OrderTextLine(line.text, rect, line.confidence)
                }
            )
        }
    }

    private fun handleClassification(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        result: OrderClassification
    ) {
        val packageName = window.orderPackageName ?: return
        var typeChanged = false
        var newOrder = false
        var phonePrompt = false
        var tripEnded = false
        var shouldStopOthers = false
        var welcomeText: String? = null

        synchronized(state) {
            val now = System.currentTimeMillis()
            if (result.fromType == OrderTypes.FROM_CHECK_AGAIN) {
                if (result.type == state.expectType &&
                    now - state.expectAt <= EXPECT_TIMEOUT_MS
                ) {
                    clickPoint(
                        window,
                        state,
                        result.rect,
                        textOverride = result.text,
                        typeOverride = result.type
                    )
                    state.expectType = OrderTypes.TYPE_NONE
                    state.expectClicked = false
                }
                return
            }

            // RemoteRobotOrderHelper.dealWithMyRobotOrderBean: while listening, a bottom result that
            // contains a confirmation word is a second-confirm dialog; click it right away using the
            // latest recognised rect (fromType becomes CHECK_AGAIN in the original).
            if (result.type == OrderTypes.TYPE_LISTENING &&
                result.fromType != OrderTypes.FROM_CHECK_AGAIN
            ) {
                val confirmText = result.text
                if (confirmText.contains("确认") || confirmText.contains("确定") ||
                    confirmText.contains("仍要") || confirmText.contains("继续")
                ) {
                    clickPoint(
                        window,
                        state,
                        result.rect,
                        textOverride = result.text,
                        typeOverride = OrderTypes.TYPE_LISTENING
                    )
                    return
                }
            }

            val previousType = state.type
            val expectType = activeExpect(state)
            val actionableExpectation = expectType == OrderTypes.TYPE_LISTENING ||
                    expectType == OrderTypes.TYPE_NEED_START_LISTEN
            if (actionableExpectation && result.type == expectType) {
                val shouldClick = !state.expectClicked && (
                        previousType == expectType ||
                                previousType == OrderTypes.TYPE_NONE
                        )
                if (shouldClick) {
                    clickPoint(window, state, result.rect)
                    state.expectClicked = true
                } else if (previousType != OrderTypes.TYPE_NONE &&
                    previousType != expectType
                ) {
                    // The window already reached the desired status.
                    state.expectType = OrderTypes.TYPE_NONE
                    state.expectClicked = false
                }
            }

            typeChanged = result.type != previousType
            if (typeChanged) {
                AppLog.i(
                    "OrderAssistant $packageName -> ${result.type} " +
                            "text=${result.text} rect=${result.rect}"
                )
                state.lastTypeChangeAt = now
                state.type = result.type
                state.fromType = result.fromType
                state.mainText = result.text
                state.mainRect = Rect(result.rect)
                state.captureAt = now
            } else {
                state.mainText = result.text
                state.mainRect = Rect(result.rect)
                state.captureAt = now
            }

            when (result.type) {
                OrderTypes.TYPE_PHONE_NUMBER -> {
                    state.pendingEndType = OrderTypes.TYPE_NONE
                    state.pendingEndAt = 0L
                    if (typeChanged || now - state.phonePromptAt > 15_000L) {
                        state.phonePromptAt = now
                        state.welcomePending = true
                        phonePrompt = true
                    }
                }

                OrderTypes.TYPE_START_NEW_ORDER,
                OrderTypes.TYPE_ARRIVE_END -> {
                    state.pendingEndType = OrderTypes.TYPE_NONE
                    state.pendingEndAt = 0L
                    val previousActive = activeTripPackage.get()
                    activeTripPackage.set(packageName)
                    if (previousActive != packageName) {
                        if (previousActive == null &&
                            result.type == OrderTypes.TYPE_START_NEW_ORDER
                        ) {
                            newOrder = true
                        }
                        if (state.welcomePending) {
                            state.welcomePending = false
                            welcomeText = preferences?.orderAssistantWelcomeText
                        }
                        if (previousActive == null) {
                            shouldStopOthers = true
                        }
                    } else if (state.welcomePending) {
                        state.welcomePending = false
                        welcomeText = preferences?.orderAssistantWelcomeText
                    }
                }

                OrderTypes.TYPE_LISTENING,
                OrderTypes.TYPE_NEED_START_LISTEN -> {
                    if (activeTripPackage.get() == packageName) {
                        // RemoteRobotOrderHelper.dealWithMyRobotOrderBean: the trip is only considered
                        // finished (and other platforms resumed) on a LISTENING result. A NEED_START
                        // result merely resets the throttle timers and keeps the trip reference.
                        lastStartAllAt = 0L
                        lastStopAllAt = 0L
                        if (result.type == OrderTypes.TYPE_LISTENING) {
                            // A trip-end OCR result is confirmed by a second scan ~0.7s later. This
                            // avoids resuming other platforms because of a transient misread.
                            if (state.pendingEndType == result.type &&
                                now - state.pendingEndAt >= END_CONFIRM_DELAY_MS
                            ) {
                                activeTripPackage.compareAndSet(packageName, null)
                                state.pendingEndType = OrderTypes.TYPE_NONE
                                state.pendingEndAt = 0L
                                tripEnded = true
                            } else if (state.pendingEndType != result.type) {
                                state.pendingEndType = result.type
                                state.pendingEndAt = now
                                scheduleEndConfirm(state, result.type, END_CONFIRM_DELAY_MS)
                            }
                        } else {
                            state.pendingEndType = OrderTypes.TYPE_NONE
                            state.pendingEndAt = 0L
                        }
                    }
                }
            }

            if (typeChanged || now - state.lastTipAt > 6_000L) {
                state.lastTipAt = now
            }
        }

        if (phonePrompt) {
            window.showOrderAssistantTip("接单助手 · 请报手机尾号", true)
            maybeStartVoiceForPhonePrompt(window, state)
        }
        if (shouldStopOthers) {
            stopOtherListening(packageName)
        }
        if (typeChanged) {
            updateStatusBar(window, state)
        }
        if (newOrder) {
            window.showOrderAssistantTip("接单助手 · 新订单，已暂停其他平台听单", true)
            playNewOrderTtsIfNeeded()
        }
        if (welcomeText != null && welcomeText.isNotBlank()) {
            appContext?.let { OrderTtsHelper.speak(it, welcomeText) }
        }
        if (tripEnded) {
            window.showOrderAssistantTip("接单助手 · 行程结束，恢复其他平台听单", false)
            mainHandler.postDelayed({ startOtherListening(packageName) }, 1_000L)
        }
    }

    private fun updateStatusBar(
        window: OrderAssistantWindow,
        state: OrderWindowState
    ) {
        val packageName = window.orderPackageName ?: return
        if (!OrderTypes.isDriverApp(packageName)) {
            window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, false, false)
            return
        }
        window.showOrderAssistantStatus(
            state.type,
            isDisabled(window),
            running && isAssistantEnabled()
        )
    }

    private fun maybeStartVoiceForPhonePrompt(
        window: OrderAssistantWindow,
        state: OrderWindowState
    ) {
        val prefs = preferences ?: return
        if (!prefs.orderAssistantVoiceInput) return
        val now = System.currentTimeMillis()
        if (now - lastVoiceAt < VOICE_COOLDOWN_MS) return
        val context = appContext ?: return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = voiceManager ?: return
        if (manager.isListening()) return
        lastVoiceAt = now
        window.showOrderAssistantTip("接单助手 · 请报手机尾号", true)
        manager.start(
            onPartial = { text ->
                window.showOrderAssistantTip("接单助手 · 正在识别：$text", false)
            },
            onResult = { text ->
                val digits = OrderVoiceInputManager.extractTailDigits(text)
                if (digits == null) {
                    window.showOrderAssistantTip("接单助手 · 未识别到 4 位尾号", true)
                } else {
                    injectDigits(window, digits)
                    window.showOrderAssistantTip("接单助手 · 已输入尾号 $digits", false)
                    if (prefs.orderAssistantAutoConfirmPhone) {
                        synchronized(state) {
                            state.expectType = OrderTypes.TYPE_PHONE_NUMBER
                            state.expectAt = System.currentTimeMillis()
                            state.expectClicked = false
                        }
                        requestScan(window, fullPage = true, delayMs = 700L)
                    }
                }
            },
            onError = { message ->
                window.showOrderAssistantTip("接单助手 · $message", true)
            }
        )
    }

    private fun playNewOrderTtsIfNeeded() {
        val context = appContext ?: return
        if (preferences?.orderAssistantNewOrderTts != true) return
        val now = System.currentTimeMillis()
        if (now - lastNewOrderTtsAt < NEW_ORDER_TTS_COOLDOWN_MS) return
        lastNewOrderTtsAt = now
        OrderTtsHelper.speak(context, "老板老板！快醒醒！您有新订单来了！")
    }

    // ---------------------------------------------------------------- auto manage

    private fun stopOtherListening(activePackage: String) {
        stopOtherListeningInternal(activePackage, requireActiveTrip = true)
    }

    private fun stopOtherListeningInternal(
        sourcePackage: String,
        requireActiveTrip: Boolean
    ) {
        if (preferences?.orderAssistantAutoManage != true) return
        if (requireActiveTrip && activeTripPackage.get() != sourcePackage) return
        val now = System.currentTimeMillis()
        if (now - lastStopAllAt < MANAGE_COOLDOWN_MS) return
        lastStopAllAt = now
        val others = driverWindows()
            .filter { it.orderPackageName != sourcePackage }
            .filter { !isDisabled(it) }
        for (window in others) {
            val state = synchronized(stateLock) { states[window] } ?: continue
            var clicked = false
            synchronized(state) {
                if (state.type == OrderTypes.TYPE_LISTENING &&
                    state.mainRect.width() > 0 && state.mainRect.height() > 0 &&
                    now - state.captureAt < STALE_CLICK_INTERVAL_MS
                ) {
                    clickPoint(window, state, state.mainRect)
                    clicked = true
                }
            }
            requestManageExpectation(
                window,
                state,
                OrderTypes.TYPE_LISTENING,
                alreadyClicked = clicked
            )
        }
        scheduleManageRetries(sourcePackage, OrderTypes.TYPE_LISTENING, stop = true)
        if (!requireActiveTrip) {
            // If the incoming order was declined, do not leave every other platform offline.
            mainHandler.postDelayed({
                if (running && isAssistantEnabled() && activeTripPackage.get() == null) {
                    lastStartAllAt = 0L
                    startOtherListening(sourcePackage)
                }
            }, 30_000L)
        }
        AppLog.i("OrderAssistant stop other listening count=${others.size}")
    }

    private fun startOtherListening(endedPackage: String) {
        if (preferences?.orderAssistantAutoManage != true) return
        if (activeTripPackage.get() != null) return
        val now = System.currentTimeMillis()
        if (now - lastStartAllAt < MANAGE_COOLDOWN_MS) return
        lastStartAllAt = now
        val others = driverWindows()
            .filter { it.orderPackageName != endedPackage }
            .filter { !isDisabled(it) }
        for (window in others) {
            val state = synchronized(stateLock) { states[window] } ?: continue
            var clicked = false
            synchronized(state) {
                if (state.type == OrderTypes.TYPE_NEED_START_LISTEN &&
                    state.mainRect.width() > 0 && state.mainRect.height() > 0 &&
                    now - state.captureAt < STALE_CLICK_INTERVAL_MS
                ) {
                    clickPoint(window, state, state.mainRect)
                    clicked = true
                }
            }
            requestManageExpectation(
                window,
                state,
                OrderTypes.TYPE_NEED_START_LISTEN,
                alreadyClicked = clicked
            )
        }
        scheduleManageRetries(endedPackage, OrderTypes.TYPE_NEED_START_LISTEN, stop = false)
        AppLog.i("OrderAssistant start other listening count=${others.size}")
    }

    private fun requestManageExpectation(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        expectType: Int,
        alreadyClicked: Boolean = false
    ) {
        synchronized(state) {
            state.expectType = expectType
            state.expectAt = System.currentTimeMillis()
            state.expectClicked = alreadyClicked
        }
        markScan(state, fullPage = true)
    }

    private fun scheduleManageRetries(packageName: String, expectType: Int, stop: Boolean) {
        // RemoteRobotOrderHelper.stopAllWindowToListeningOrder posts the re-check at 1s/2.5s and the
        // final check at 5s; startAllWindowToListeningOrder posts the re-check at 2.5s and check at 5s.
        val recheckDelays = if (stop) longArrayOf(1_000L, 2_500L) else longArrayOf(2_500L)
        for (delay in recheckDelays) {
            mainHandler.postDelayed({
                if (!running || !isAssistantEnabled()) return@postDelayed
                checkAndChangeAgainOrderStatus(packageName, stop)
            }, delay)
        }
        mainHandler.postDelayed({
            if (!running || !isAssistantEnabled()) return@postDelayed
            checkManageResult(packageName, expectType, stop)
        }, 5_000L)
    }

    // Mirrors RemoteRobotOrderHelper.checkAndChangeAgainOrderStatus.
    private fun checkAndChangeAgainOrderStatus(sourcePackage: String, stop: Boolean) {
        val others = driverWindows()
            .filter { it.orderPackageName != sourcePackage }
            .filter { !isDisabled(it) }
        for (window in others) {
            val state = synchronized(stateLock) { states[window] } ?: continue
            val type = synchronized(state) { state.type }
            if (stop) {
                // Some apps show a second-confirm dialog; anything that is not already off needs the
                // CHECK_AGAIN capture + click.
                if (type != OrderTypes.TYPE_NEED_START_LISTEN) {
                    requestManageExpectation(window, state, OrderTypes.TYPE_LISTENING)
                }
            } else {
                // Only 神州出行 is re-checked on the "start listening" side in the original.
                val pkg = window.orderPackageName ?: continue
                if (pkg.startsWith(OrderTypes.PACKAGE_UCAR) &&
                    type == OrderTypes.TYPE_NEED_START_LISTEN
                ) {
                    requestManageExpectation(window, state, OrderTypes.TYPE_NEED_START_LISTEN)
                }
            }
        }
    }

    private fun checkManageResult(packageName: String, expectType: Int, stop: Boolean) {
        val others = driverWindows()
            .filter { it.orderPackageName != packageName }
            .filter { !isDisabled(it) }
        var failed = false
        for (window in others) {
            val state = synchronized(stateLock) { states[window] } ?: continue
            val type = synchronized(state) { state.type }
            if (stop && type == OrderTypes.TYPE_LISTENING) failed = true
            if (!stop && type == OrderTypes.TYPE_NEED_START_LISTEN) failed = true
        }
        if (!failed) return
        val context = appContext ?: return
        val message = if (stop) {
            "自动收车失败，请前往手动收车"
        } else {
            "自动出车失败，请前往手动出车"
        }
        ToastUtils.show(context, message)
        AppLog.i("OrderAssistant manage failed expect=$expectType stop=$stop")
    }

    private fun clickPoint(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        rect: Rect,
        textOverride: String? = null,
        typeOverride: Int? = null
    ) {
        val targetRect = Rect(rect)
        if (targetRect.width() <= 0 || targetRect.height() <= 0) return
        val now = System.currentTimeMillis()

        val width = window.orderWidth.toFloat().coerceAtLeast(1f)
        val height = window.orderHeight.toFloat().coerceAtLeast(1f)
        val centerX = targetRect.centerX().toFloat().coerceIn(1f, width - 1f)
        val centerY = targetRect.centerY().toFloat().coerceIn(1f, height - 1f)

        val text: String
        val doubleClick: Boolean
        synchronized(state) {
            val key = "${window.orderPackageName}:${state.mainText}"
            if (key == state.lastAutoClickKey &&
                now - state.lastAutoClickAt < AUTO_CLICK_COOLDOWN_MS
            ) {
                return
            }
            state.lastAutoClickKey = key
            state.lastAutoClickAt = now
            text = textOverride ?: state.mainText
            val clickType = typeOverride ?: state.type
            doubleClick = clickType == OrderTypes.TYPE_LISTENING &&
                    (window.orderPackageName == OrderTypes.PACKAGE_WANSHUN ||
                            window.orderPackageName == OrderTypes.PACKAGE_WANSHUN_2)
        }

        AppLog.i(
            "OrderAssistant click pkg=${window.orderPackageName} " +
                    "type=${typeOverride ?: state.type} text=$text rect=$targetRect"
        )
        if (text.contains("滑动")) {
            var start = 0.10f
            var end = 0.90f
            val xRatio = centerX / width
            if (abs(0.5f - xRatio) < 0.05f) {
                start = 0.14f
                end = 0.86f
            } else if (xRatio > 0.5f) {
                start = (0.98f - 2 * (0.95f - xRatio)).coerceIn(0.06f, 0.9f)
                end = 0.95f
            } else {
                start = 0.09f
                end = (xRatio * 2 - 0.02f).coerceIn(0.1f, 0.9f)
            }
            window.orderSwipe(
                start * width,
                centerY,
                end * width,
                centerY,
                420L
            )
        } else {
            window.orderTap(centerX, centerY)
            if (doubleClick) {
                mainHandler.postDelayed({
                    window.orderTap(centerX, centerY)
                }, 160L)
            }
        }
        // AutoClickHelper.checkAndAutoClick ends with startCheckOrderBottomUtilStatusChanged(500).
        markScan(state, fullPage = false, delayMs = 500L)
    }

    private fun autoConfirmCurrentOrder() {
        if (!running || !isAssistantEnabled()) return
        val now = System.currentTimeMillis()
        if (now - lastAutoConfirmAt < 2_000L) return
        lastAutoConfirmAt = now
        val window = activeTripWindow()
        if (window == null) {
            appContext?.let { ToastUtils.show(it, "当前没有可确认的订单") }
            return
        }
        val state = synchronized(stateLock) { states[window] } ?: return
        val type = synchronized(state) { state.type }
        if (type != OrderTypes.TYPE_START_NEW_ORDER &&
            type != OrderTypes.TYPE_ARRIVE_END
        ) {
            requestScan(window, fullPage = true)
            appContext?.let { ToastUtils.show(it, "订单状态识别中，请稍后重试") }
            return
        }
        val rect = synchronized(state) { Rect(state.mainRect) }
        if (rect.width() <= 0 || rect.height() <= 0) {
            appContext?.let { ToastUtils.show(it, "订单位置尚未识别，请稍后重试") }
            return
        }
        val width = window.orderWidth.toFloat().coerceAtLeast(1f)
        val height = window.orderHeight.toFloat().coerceAtLeast(1f)
        val centerY = rect.centerY().toFloat().coerceIn(1f, height - 1f)
        val xRatio = (rect.centerX().toFloat() / width).coerceIn(0.1f, 0.9f)
        val clickX = max(xRatio, 0.7f) * width
        window.orderTap(clickX, centerY)
        val start = if (abs(0.5f - xRatio) < 0.05f) 0.12f else {
            if (xRatio > 0.5f) {
                (0.98f - 2 * (0.95f - xRatio)).coerceIn(0.06f, 0.9f)
            } else {
                0.09f
            }
        }
        val end = if (abs(0.5f - xRatio) < 0.05f) 0.89f else {
            if (xRatio > 0.5f) 0.95f else (xRatio * 2 - 0.02f).coerceIn(0.1f, 0.9f)
        }
        mainHandler.postDelayed({
            window.orderSwipe(
                start * width,
                centerY,
                end * width,
                centerY,
                420L
            )
        }, 120L)
        window.showOrderAssistantTip("接单助手 · 正在自动确认订单", true)
        requestScan(window, fullPage = false, delayMs = 1_200L)
    }

    // ---------------------------------------------------------------- helpers

    private fun requestScan(
        window: OrderAssistantWindow,
        fullPage: Boolean,
        delayMs: Long = 0L
    ) {
        val state = synchronized(stateLock) { states[window] } ?: return
        markScan(state, fullPage, delayMs)
    }

    /** Never acquires [stateLock], so it is safe to call while holding a window state lock. */
    private fun markScan(
        state: OrderWindowState,
        fullPage: Boolean,
        delayMs: Long = 0L
    ) {
        synchronized(state) {
            state.scanRequestedAt = System.currentTimeMillis()
            state.fullPageRequested = state.fullPageRequested || fullPage
        }
        if (delayMs > 0L) {
            mainHandler.postDelayed({
                synchronized(state) {
                    state.scanRequestedAt = System.currentTimeMillis()
                    state.fullPageRequested = state.fullPageRequested || fullPage
                }
            }, delayMs)
        }
    }

    private fun activeExpect(state: OrderWindowState): Int {
        val expect = state.expectType
        if (expect == OrderTypes.TYPE_NONE) return OrderTypes.TYPE_NONE
        if (System.currentTimeMillis() - state.expectAt > EXPECT_TIMEOUT_MS) {
            state.expectType = OrderTypes.TYPE_NONE
            state.expectClicked = false
            return OrderTypes.TYPE_NONE
        }
        return expect
    }

    private fun driverWindows(): List<OrderAssistantWindow> {
        return windows.filter { window ->
            val name = window.orderPackageName
            name != null && OrderTypes.isDriverApp(name) &&
                    window.orderWidth > 0 && window.orderHeight > 0
        }
    }

    private fun isDisabled(window: OrderAssistantWindow): Boolean {
        val packageName = window.orderPackageName ?: return true
        return preferences?.orderAssistantDisabledPackages()?.contains(packageName) == true
    }

    private fun activeTripWindow(): OrderAssistantWindow? {
        val packageName = activeTripPackage.get() ?: return null
        return windows.firstOrNull { it.orderPackageName == packageName }
    }

}
