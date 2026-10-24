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
import com.sven.cardesk.utils.ToastUtils
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max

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
    private const val MONITOR_INTERVAL_MS = 150L
    private const val NORMAL_SCAN_INTERVAL_MS = 900L
    private const val REQUESTED_SCAN_INTERVAL_MS = 260L
    private const val FORCE_OCR_INTERVAL_MS = 6_500L
    private const val AUTO_CLICK_COOLDOWN_MS = 1_200L
    private const val MANAGE_COOLDOWN_MS = 10_000L
    private const val EXPECT_TIMEOUT_MS = 8_000L
    private const val VOICE_COOLDOWN_MS = 12_000L
    private const val NEW_ORDER_TTS_COOLDOWN_MS = 10_000L
    private const val STALE_CLICK_INTERVAL_MS = 5_000L
    private const val END_CONFIRM_DELAY_MS = 700L
    private const val ROI_TOP_FRACTION = 0.32f

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windows = CopyOnWriteArrayList<OrderAssistantWindow>()
    private val states = HashMap<OrderAssistantWindow, OrderWindowState>()
    private val stateLock = Any()

    @Volatile
    private var running = false
    @Volatile
    private var generation = 0
    private var monitorThread: Thread? = null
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
        running = true
        if (monitorThread?.isAlive == true) return
        val token = ++generation
        monitorThread = Thread({ monitorLoop(token) }, "OrderAssistantMonitor").apply {
            isDaemon = true
            start()
        }
        if (isAssistantEnabled()) {
            OrderAccessibilityHelper.ensureEnabled(application)
        }
        refreshStatusBars()
        AppLog.i("OrderAssistantEngine started")
    }

    fun stop() {
        running = false
        generation++
        monitorThread?.interrupt()
        monitorThread = null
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
        activeTripPackage.set(null)
        lastStopAllAt = 0L
        lastStartAllAt = 0L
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
        if (running) refreshStatusBars()
    }

    fun unregisterWindow(window: OrderAssistantWindow) {
        windows.remove(window)
        val removed = synchronized(stateLock) { states.remove(window) }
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
        window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, false, false)
        if (running) refreshStatusBars()
    }

    /** Called by the accessibility service with text nodes in display coordinates. */
    fun onAccessibilityLines(window: OrderAssistantWindow, lines: List<OrderTextGroup>) {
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

    private fun monitorLoop(token: Int) {
        while (running && generation == token) {
            try {
                if (!isAssistantEnabled()) {
                    sleep(MONITOR_INTERVAL_MS)
                    continue
                }
                val now = System.currentTimeMillis()
                val driverWindows = driverWindows()
                for (window in driverWindows) {
                    if (!running || generation != token) break
                    val state = synchronized(stateLock) { states[window] } ?: continue
                    synchronized(state) {
                        if (state.expectType != OrderTypes.TYPE_NONE &&
                            now - state.expectAt > EXPECT_TIMEOUT_MS
                        ) {
                            state.expectType = OrderTypes.TYPE_NONE
                            state.expectClicked = false
                        }
                        state.fullPageRequested = state.fullPageRequested &&
                                now - state.scanRequestedAt < 2_000L
                    }
                    val requested = state.scanRequestedAt > 0L &&
                            now - state.scanRequestedAt < 2_000L
                    val interval = if (requested) {
                        REQUESTED_SCAN_INTERVAL_MS
                    } else {
                        NORMAL_SCAN_INTERVAL_MS
                    }
                    if (now - state.lastOcrAt < interval) continue
                    scanWindow(window, state)
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                AppLog.i("OrderAssistantEngine monitor error: $t")
            }
            sleep(MONITOR_INTERVAL_MS)
        }
    }

    private fun scanWindow(window: OrderAssistantWindow, state: OrderWindowState) {
        val packageName = window.orderPackageName ?: return
        if (!OrderTypes.isDriverApp(packageName)) return
        val width = window.orderWidth
        val height = window.orderHeight
        if (width <= 0 || height <= 0) return

        val fullPage = synchronized(state) {
            val value = state.fullPageRequested
            state.fullPageRequested = false
            value
        }
        val source = captureOnMain(window) ?: return
        var roi: Bitmap? = null
        try {
            val topOffset = if (fullPage) {
                0
            } else {
                (source.height * ROI_TOP_FRACTION).toInt()
            }
            roi = if (fullPage) {
                source
            } else {
                OrderOcrHelper.cropBottom(source, ROI_TOP_FRACTION)
            }
            if (roi == null || roi.isRecycled) return
            val signature = OrderOcrHelper.quickSignature(roi)
            if (OrderOcrHelper.isMostlyBlack(roi)) {
                // Secure/black pages cannot be recognised. Do not retry on every frame; only a
                // real content change (different signature) or the force interval should retry.
                synchronized(state) {
                    state.lastSignature = signature
                    state.lastOcrAt = System.currentTimeMillis()
                }
                return
            }

            val changed = OrderOcrHelper.signatureChanged(state.lastSignature, signature)
            val forced = fullPage || System.currentTimeMillis() - state.lastOcrAt >
                    FORCE_OCR_INTERVAL_MS
            if (!changed && !forced) {
                synchronized(state) { state.lastSignature = signature }
                return
            }
            synchronized(state) { state.lastSignature = signature }

            synchronized(state) { state.lastOcrAt = System.currentTimeMillis() }
            val groups = OrderOcrHelper.recognize(roi) ?: return
            val mapped = if (topOffset > 0) offsetGroups(groups, topOffset) else groups

            val now = System.currentTimeMillis()
            val confirmExpectation = synchronized(state) {
                state.expectType == OrderTypes.TYPE_PHONE_NUMBER &&
                        now - state.expectAt <= EXPECT_TIMEOUT_MS
            }
            if (confirmExpectation) {
                val confirm = OrderTextRules.classifyPhoneConfirm(
                    mapped,
                    source.width,
                    source.height,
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
                activeTripPackage.get() == packageName ||
                        state.type == OrderTypes.TYPE_START_NEW_ORDER ||
                        state.type == OrderTypes.TYPE_ARRIVE_END
            }
            val expect = synchronized(state) { activeExpect(state) }
            val result = OrderTextRules.classify(
                packageName,
                mapped,
                source.width,
                source.height,
                width,
                height,
                expect,
                allowPhonePrompt
            ) ?: return
            handleClassification(window, state, result)
        } catch (t: Throwable) {
            AppLog.i("OrderAssistantEngine scan error: $t")
        } finally {
            if (roi != null && roi !== source && !roi.isRecycled) roi.recycle()
            if (!source.isRecycled) source.recycle()
        }
    }

    private fun offsetGroups(groups: List<OrderTextGroup>, topOffset: Int): List<OrderTextGroup> {
        return groups.map { group ->
            OrderTextGroup(
                group.text,
                group.lines.map { line ->
                    val rect = Rect(line.rect)
                    rect.offset(0, topOffset)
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
                        // A trip-end OCR result is confirmed by a second scan ~0.7s later. This
                        // avoids resuming other platforms because of a transient misread.
                        if (state.pendingEndType == result.type &&
                            now - state.pendingEndAt >= END_CONFIRM_DELAY_MS
                        ) {
                            activeTripPackage.compareAndSet(packageName, null)
                            lastStartAllAt = 0L
                            lastStopAllAt = 0L
                            state.pendingEndType = OrderTypes.TYPE_NONE
                            state.pendingEndAt = 0L
                            tripEnded = true
                        } else {
                            if (state.pendingEndType != result.type) {
                                state.pendingEndType = result.type
                                state.pendingEndAt = now
                            }
                            markScan(state, fullPage = true, delayMs = END_CONFIRM_DELAY_MS)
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
        if (preferences?.orderAssistantAutoManage != true) return
        if (activeTripPackage.get() != activePackage) return
        val now = System.currentTimeMillis()
        if (now - lastStopAllAt < MANAGE_COOLDOWN_MS) return
        lastStopAllAt = now
        val others = driverWindows()
            .filter { it.orderPackageName != activePackage }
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
        scheduleManageRetries(activePackage, OrderTypes.TYPE_LISTENING, stop = true)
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
        val delays = longArrayOf(800L, 2_000L, 4_000L)
        for (delay in delays) {
            mainHandler.postDelayed({
                if (!running || !isAssistantEnabled()) return@postDelayed
                val others = driverWindows()
                    .filter { it.orderPackageName != packageName }
                    .filter { !isDisabled(it) }
                for (window in others) {
                    val state = synchronized(stateLock) { states[window] } ?: continue
                    val type = synchronized(state) { state.type }
                    val shouldExpect = when (expectType) {
                        OrderTypes.TYPE_LISTENING ->
                            type == OrderTypes.TYPE_LISTENING ||
                                    type == OrderTypes.TYPE_NONE

                        else -> type == OrderTypes.TYPE_NEED_START_LISTEN ||
                                type == OrderTypes.TYPE_NONE
                    }
                    if (shouldExpect) {
                        requestManageExpectation(window, state, expectType)
                    }
                }
            }, delay)
        }
        mainHandler.postDelayed({
            if (!running || !isAssistantEnabled()) return@postDelayed
            checkManageResult(packageName, expectType, stop)
        }, 7_000L)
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
            val key = "${window.orderPackageName}:${state.type}:${state.mainText}"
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
        markScan(state, fullPage = false, delayMs = 900L)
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

    private fun captureOnMain(window: OrderAssistantWindow): Bitmap? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return window.orderCaptureBitmap()
        }
        val result = AtomicReference<Bitmap?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            result.set(runCatching { window.orderCaptureBitmap() }.getOrNull())
            latch.countDown()
        }
        return try {
            if (!latch.await(800L, TimeUnit.MILLISECONDS)) null else result.get()
        } catch (_: InterruptedException) {
            null
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // Exit promptly on stop().
            Thread.currentThread().interrupt()
        }
    }
}
