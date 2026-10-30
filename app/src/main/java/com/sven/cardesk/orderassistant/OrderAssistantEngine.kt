package com.sven.cardesk.orderassistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
import com.sven.cardesk.orderassistant.OrderAssistantEngine.stateLock
import com.sven.cardesk.utils.ToastUtils
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 桌面端接单助手。
 *
 * 设计说明：
 * - OCR 是唯一的事实来源（许多司机 App 的底部控件不会暴露给无障碍服务）。
 * - 无障碍快照可用时，仅用于加速，并为弹窗提供更精确的文本/位置；两条路径最终都会经过
 *   [OrderTextRules]。
 * - 每个窗口独立监控并做帧变化门控，因此静态页面完全不产生 OCR 开销。即使同时存在三个窗口，
 *   CPU 占用也能保持较低。
 * - 自动点击只出现在原助手同样自动化的流程中：行程开始时停止其他平台、行程结束时恢复它们、
 *   二次确认弹窗，以及显式“双击下一曲”的订单确认。
 */
object OrderAssistantEngine {

    private const val TAG = "OrderAssistant"

    // 检测/截帧/OCR/决策都由复制过来的 CarPhoneExtention 管线驱动
    // （OpenGLRunner + RemoteRobotOrderHelper）；引擎只保留窗口 UI、媒体键确认和语音输入。
    private const val USE_COPIED_PIPELINE = false

    // AutoClickHelper.mainTextClickTimeMap 会按（包名 + mainTextStr）在 1000ms 内去重。
    private const val AUTO_CLICK_COOLDOWN_MS = 1_000L
    private const val MANAGE_COOLDOWN_MS = 10_000L
    private const val EXPECT_TIMEOUT_MS = 8_000L
    private const val MIN_CHANGE_OCR_INTERVAL_MS = 350L
    private const val VOICE_COOLDOWN_MS = 12_000L
    private const val NEW_ORDER_TTS_COOLDOWN_MS = 10_000L

    // 与 MyRobotOrderBean.isCaptureTimeOk() 一致：超过 3s 的识别结果不再可操作。
    private const val STALE_CLICK_INTERVAL_MS = 3_000L
    private const val END_CONFIRM_DELAY_MS = 700L
    private const val ROI_HASH_TOLERANCE = 0f
    private const val LISTENING_HASH_TOLERANCE = 0.0025f
    private const val ROI_HASH_CHANGE_TOLERANCE = 0.01f

    // CarPhoneExtention 会对底部检测做防抖：每次 hash 变化都重新挂一个延迟检测，
    // 同时限制检测窗口，让持续动画也至少得到一次 OCR。
    private const val BOTTOM_DETECT_DELAY_MS = 500L
    private const val BOTTOM_DETECT_ARRIVE_DELAY_MS = 1_200L
    private const val DETECT_WINDOW_MS = 2_000L
    private const val CACHE_SAFETY_OCR_MS = 8_000L
    private const val CACHE_SAFETY_OCR_ACTIVE_MS = 5_000L
    private const val MAX_CACHE_ENTRIES = 50

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windows = CopyOnWriteArrayList<OrderAssistantWindow>()
    private val states = ConcurrentHashMap<OrderAssistantWindow, OrderWindowState>()
    private val stateLock = Any()

    // 所有窗口共用一个 OCR 队列 + 一个 OCR 线程（参考 PhoneRobotOrderHelper）：
    // 入队只记录要识别哪个窗口，出队后先截图再 OCR，最后按 type 分发处理结果。
    private val ocrEventQueue: LinkedBlockingDeque<OcrEventEntry> = LinkedBlockingDeque()
    private var ocrThread: Thread? = null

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
            AppLog.w("OrderAssistantEngine 助手未启用，跳过启动")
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

    /** 接收复制管线（RemoteRobotOrderHelper -> RemoteAdbManager）上报的状态。 */
    private fun onCopiedRobotOrderStatus(bean: MyRobotOrderBean) {
        if (!running || !isAssistantEnabled()) return
        val packageName = bean.packageName ?: return
        AppLog.i("OrderAssistantEngine 收到复制管线状态 pkg=$packageName type=${bean.type}")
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
        stopOcrThread()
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

    /** 样式或禁用包列表变化后重新渲染顶部状态条。 */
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
        AppLog.i("OrderAssistantEngine 助手已关闭，清理窗口状态")
        if (USE_COPIED_PIPELINE) {
            RemoteAdbManager.getInstance().setRobotOrderStatusListener(null)
            RobotOrderBridge.syncSettings(enabled = false, disabledPackages = emptySet())
        }
        stopOcrThread()
        voiceManager?.stop()
        synchronized(stateLock) {
            states.values.forEach { state ->
                synchronized(state) {
                    state.expectType = OrderTypes.TYPE_NONE
                    state.expectClicked = false
                }
            }
        }
        hideStatusBars()
    }

    fun registerWindow(window: OrderAssistantWindow) {
        if (!windows.contains(window)) windows.add(window)
        AppLog.i("OrderAssistantEngine 注册窗口 pkg=${window.orderPackageName}")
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
        AppLog.i("OrderAssistantEngine 注销窗口 pkg=${window.orderPackageName}")
        val removed = synchronized(stateLock) { states.remove(window) }
        removed?.let { cancelPendingDetect(it) }
        if (removed != null && activeTripPackage.get() == removed.packageName) {
            activeTripPackage.compareAndSet(removed.packageName, null)
        }
        window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, disabled = false, enabled = false)
    }

    fun onWindowAppChanged(window: OrderAssistantWindow) {
        AppLog.i("OrderAssistantEngine 窗口应用切换 pkg=${window.orderPackageName}")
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
        window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, disabled = false, enabled = false)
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
        if (!state.isDriverApp) {
            return
        }
        handleWindowHash(window, state, result)
    }

//    /** 由无障碍服务调用，传入使用显示坐标系（屏幕坐标）的文本节点。 */
//    fun onAccessibilityLines(window: OrderAssistantWindow, lines: List<OrderTextGroup>) {
//        if (USE_COPIED_PIPELINE) return
//        if (!running || !isAssistantEnabled()) return
//        val packageName = window.orderPackageName ?: return
//        if (!OrderTypes.isDriverApp(packageName) || lines.isEmpty()) return
//        val state = synchronized(stateLock) { states[window] } ?: return
//        val width = window.orderWidth
//        val height = window.orderHeight
//        if (width <= 0 || height <= 0) return
//
//        val result = synchronized(state) {
//            val expect = activeExpect(state)
//            val allowPhonePrompt = activeTripPackage.get() == packageName ||
//                    state.type == OrderTypes.TYPE_START_NEW_ORDER ||
//                    state.type == OrderTypes.TYPE_ARRIVE_END
//            OrderTextRules.classify(
//                packageName,
//                lines,
//                width,
//                height,
//                width,
//                height,
//                expect,
//                allowPhonePrompt
//            )
//        }
//        if (result != null) {
//            // 文本来自平台本身，本帧无需再执行 OCR。
//            AppLog.i(
//                "OrderAssistantEngine 无障碍快照命中 pkg=$packageName " +
//                        "type=${result.type} textGroups=${lines.size}"
//            )
//            synchronized(state) { state.lastOcrAt = System.currentTimeMillis() }
//            handleClassification(window, state, result)
//        } else if (System.currentTimeMillis() - state.lastOcrAt > 1_200L) {
//            requestScan(window, fullPage = false)
//        }
//    }

    fun findWindow(packageName: String): OrderAssistantWindow? =
        windows.firstOrNull { it.orderPackageName == packageName }

    /**
     * 媒体键路由。事件被助手消费时返回 true。
     * 兼容开关可恢复成普通音乐控制行为。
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
                            AppLog.i("OrderAssistantEngine 媒体键双击，自动确认当前订单")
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
                    AppLog.i("OrderAssistantEngine 媒体键 $keyCode 触发语音输入")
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
            AppLog.i("OrderAssistantEngine 取消当前语音输入")
            window.showOrderAssistantTip("接单助手 · 已取消语音输入", false)
            return
        }
        val now = System.currentTimeMillis()
        if (manual && now - lastVoiceAt < 1_500L) return
        lastVoiceAt = now
        AppLog.i("OrderAssistantEngine 启动语音输入 manual=$manual")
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
            AppLog.i("OrderAssistantEngine 已通过无障碍直接写入尾号")
            return
        }
        AppLog.i("OrderAssistantEngine 无障碍写入不可用，降级为按键注入尾号")
        for (ch in digits) {
            val digit = ch - '0'
            if (digit in 0..9) {
                window.orderKeyTap(KeyEvent.KEYCODE_0 + digit)
            }
        }
    }

    /**
     * 在窗口的 GL 线程上针对每个 roiHash 采样调用。状态/缓存判断在这里同步完成；
     * 需要 OCR 时只把请求放进共享队列，由唯一的 OCR 线程完成截图和识别。
     */
    private fun handleWindowHash(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        hashResult: OrderOcrHelper.RoiHashResult
    ) {
        val width = window.orderWidth
        val height = window.orderHeight
        if (width <= 0 || height <= 0) return
        val now = System.currentTimeMillis()

        // 隐私Secure_Flag的页面处理
        if (hashResult.isBlack) {
            cancelPendingDetect(state)
            synchronized(state) {
                state.lastRoiHash = -1f
                state.lastOcrAt = now
            }
            return
        }

        val roiHash = hashResult.hash
        val currentType = synchronized(state) { state.type }

        val changed = synchronized(state) {
            state.lastRoiHash < 0f ||
                    abs(state.lastRoiHash - roiHash) > state.rioHashChangeValue
        }

        if (!changed) {
            // 微小变化，没有变化就直接返回，不做处理；
            return
        }

        AppLog.i(
            "OrderAssistant roiHash changed pkg=${window.orderPackageName} " +
                    "hash=$roiHash type=$currentType"
        )

        // 新 hash 已命中缓存结果时立即采用， 不再调度 OCR。
        val cached = applyCachedRoiState(
            window,
            state,
            roiHash,
        )
        if (cached) {
            synchronized(state) { state.lastRoiHash = roiHash }
            return
        }

        // 先记住该 hash，再重新挂起一次延迟底部检测。检测在 ROI
        // 停止变化后只执行一次，hash 稳定期间不会重复调度。
        synchronized(state) { state.lastRoiHash = roiHash }
        scheduleBottomDetect(window, state, BOTTOM_DETECT_DELAY_MS)
    }

    /**
     *  startCheckOrderBottomUtilStatusChanged()：用 postDelayed 对
     * 每次页面变化做防抖，并移除上一个回调。`firstBottomStatusChangeTime` 限制防抖可被延长的
     * 时长，保证长时间动画也至少有一次 OCR。
     */
    fun scheduleBottomDetect(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        delayTime: Long
    ) {
        if (!running || !isAssistantEnabled()) return
        val now = System.currentTimeMillis()
        synchronized(state) {
            if (state.firstBottomStatusChangeTime == 0L) {
                state.firstBottomStatusChangeTime = now
            } else if (now - state.firstBottomStatusChangeTime > DETECT_WINDOW_MS) {
                // 变化持续时间过长：保留已经挂起的定时器，不再继续延长。
                return
            }
            val detectHandler = state.detectHandler
            var detectRunnable = state.detectRunnable
            if (detectRunnable == null) {
                detectRunnable = Runnable { runBottomDetect(window, state) }
                state.detectRunnable = detectRunnable
            }

            val finalDelayTime = if (state.type == OrderTypes.TYPE_ARRIVE_END) {
                // 已经在行程中，检测是否需要出车，要求速度不要太快，但是为了连环单时候，会短暂出现听单按钮，所以这个时候需要延迟稍微久一点，防止误判；
                max(1200, delayTime)
            } else {
                delayTime
            }
            detectHandler.removeCallbacks(detectRunnable)
            detectHandler.postDelayed(detectRunnable, finalDelayTime)
            AppLog.i(
                "OrderAssistant scheduleBottomDetect " +
                        "hash=${state.lastRoiHash} type=${state.type}"
            )
        }
    }

    private fun runBottomDetect(window: OrderAssistantWindow, state: OrderWindowState) {
        synchronized(state) {
            state.firstBottomStatusChangeTime = 0L
        }
        if (!running || !isAssistantEnabled()) return
        if (synchronized(stateLock) { states[window] !== state }) return
        enqueueOcrEvent(window, state, OrderTypes.FROM_BOTTOM, changeDriven = true)
    }

    private fun cancelPendingDetect(state: OrderWindowState) {
        synchronized(state) {
            val detectRunnable = state.detectRunnable
            val detectHandler = state.detectHandler
            detectRunnable?.let { detectHandler.removeCallbacks(it) }
            state.detectRunnable = null
            state.firstBottomStatusChangeTime = 0L
        }
    }

    /**
     * 所有窗口共享一个 OCR 队列（参考 PhoneRobotOrderHelper.recognizer）：
     * 这里只负责把识别请求放进 [ocrEventQueue]，真正的截图 + OCR 由唯一的 OCR 线程串行执行。
     *
     * [type] 使用 fromType 常量：
     * - [OrderTypes.FROM_BOTTOM]：底部状态 ROI；
     * - [OrderTypes.FROM_WHOLE_PAGE]：整页识别；
     * - [OrderTypes.FROM_PHONE_NUMBER]：手机尾号；
     * - [OrderTypes.FROM_CHECK_AGAIN]：点击后的二次确认。
     */
    private fun enqueueOcrEvent(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        type: Int,
        delayMs: Long = 0L,
        changeDriven: Boolean = false
    ) {
        if (!running || !isAssistantEnabled()) return
        if (synchronized(stateLock) { states[window] !== state }) return
        val packageName = window.orderPackageName ?: return
        if (delayMs > 0L) {
            mainHandler.postDelayed({
                enqueueOcrEventNow(window, state, packageName, type, changeDriven)
            }, delayMs)
        } else {
            enqueueOcrEventNow(window, state, packageName, type, changeDriven)
        }
    }

    private fun enqueueOcrEventNow(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        packageName: String,
        type: Int,
        changeDriven: Boolean
    ) {
        if (!running || !isAssistantEnabled()) return
        if (synchronized(stateLock) { states[window] !== state }) return
        val now = System.currentTimeMillis()
        if (changeDriven &&
            now - synchronized(state) { state.lastOcrAt } < MIN_CHANGE_OCR_INTERVAL_MS
        ) {
            return
        }
        val expectType = synchronized(state) { activeExpect(state) }
        val scanType = resolveScanType(type, expectType)

        // 同一窗口同一类型只保留最新一次请求：截图在出队时才执行，旧请求已经没有意义。
        ocrEventQueue.removeAll {
            it.packageName == packageName && it.type == scanType
        }
        val entry = OcrEventEntry(packageName, scanType, window, state, expectType)
        if (OrderTypes.isCaptureBottom(scanType)) {
            // 底部状态轮询优先级最低，排队等待。
            ocrEventQueue.offerLast(entry)
        } else {
            // 整页 / 手机尾号 / 二次确认由用户动作触发，优先处理。
            ocrEventQueue.offerFirst(entry)
        }
        AppLog.i(
            "OrderAssistantEngine enqueueOcrEvent pkg=$packageName " +
                    "type=$scanType expect=$expectType size=${ocrEventQueue.size}"
        )
        startOcrThread()
    }

    /** 有明确的点击期望时，下一帧按二次确认处理（与参考实现的 CHECK_AGAIN 一致）。 */
    private fun resolveScanType(type: Int, expectType: Int): Int {
        if (!OrderTypes.isCaptureBottom(type) && !OrderTypes.isCaptureWhole(type)) {
            return type
        }
        return when (expectType) {
            OrderTypes.TYPE_LISTENING,
            OrderTypes.TYPE_NEED_START_LISTEN -> OrderTypes.FROM_CHECK_AGAIN

            else -> type
        }
    }

    /** 唯一的 OCR 线程：出队 -> 截图 -> OCR -> 按 type 处理结果。 */
    private fun startOcrThread() {
        if (ocrThread != null) return
        val thread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                val entry = try {
                    ocrEventQueue.take()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (t: Throwable) {
                    AppLog.w("OrderAssistantEngine OCR 队列读取失败：$t")
                    continue
                }
                try {
                    handleOcrEvent(entry)
                } catch (t: Throwable) {
                    AppLog.e("OrderAssistantEngine OCR 处理失败", t)
                }
            }
        }, "OrderAssistant-OCR")
        thread.isDaemon = true
        ocrThread = thread
        thread.start()
    }

    private fun stopOcrThread() {
        ocrEventQueue.clear()
        val thread = ocrThread
        ocrThread = null
        thread?.interrupt()
    }

    private fun handleOcrEvent(entry: OcrEventEntry) {
        if (!running || !isAssistantEnabled()) return
        val window = entry.window ?: findWindow(entry.packageName) ?: return
        val state = entry.state ?: synchronized(stateLock) { states[window] } ?: return
        if (synchronized(stateLock) { states[window] !== state }) return
        if (window.orderWidth <= 0 || window.orderHeight <= 0) return
        AppLog.i(
            "OrderAssistantEngine OCR start pkg=${entry.packageName} type=${entry.type} " +
                    "fullPage=${entry.fullPage} waitMs=${System.currentTimeMillis() - entry.requestAt}"
        )

        // 1. 先截图：与参考实现一致，出队之后才截取当前帧。
        val frame = window.orderCaptureOcrFrame(entry.fullPage)
        if (frame == null) {
            AppLog.w("OrderAssistantEngine 截帧失败 pkg=${entry.packageName} type=${entry.type}")
            synchronized(state) { state.lastRoiHash = -1f }
            return
        }
        val curRoiHash = frame.hash.hash
        val curType = state.type
        if (curType != OrderTypes.TYPE_LISTENING) {
            // 如果前面已经更新了curType和curRoiHash；的情况下；已经判断好了，就不再需要去OCR；
            val entry = state.findCachedRoiHash(state, curType, curRoiHash)
            if (entry != null) {
                synchronized(state) { state.lastRoiHash = curRoiHash }
                return
            }
        }

        if (frame.hash.isBlack) {
            // FLAG_SECURE / 黑屏页面不做识别。
            synchronized(state) {
                state.lastRoiHash = -1f
                state.lastOcrAt = System.currentTimeMillis()
            }
            return
        }

        val bitmap = frame.bitmap
        try {
            AppLog.w("OrderAssistantEngine handleOcrEvent pkg=${entry.packageName} curRoiHash=${curRoiHash}")
            val width = window.orderWidth
            val height = window.orderHeight
            synchronized(state) {
                val now = System.currentTimeMillis()
                state.lastRoiHash = curRoiHash
                state.lastOcrAt = now
                state.lastScanAt = now
            }
            // 2. OCR 识别。
            val groups = OrderOcrHelper.recognize(bitmap) ?: return

            // 把 OCR 坐标从裁剪后的位图映射回整帧像素空间，保证点击坐标仍然有效。
            val regionLeft = (frame.roiLeft * width).roundToInt()
            val regionTop = (frame.roiTop * height).roundToInt()
            val regionRight = (frame.roiRight * width).roundToInt()
            val regionBottom = (frame.roiBottom * height).roundToInt()
            val scaleX = if (frame.width > 0) {
                (regionRight - regionLeft).toFloat() / frame.width
            } else {
                1f
            }
            val scaleY = if (frame.height > 0) {
                (regionBottom - regionTop).toFloat() / frame.height
            } else {
                1f
            }
            val hashRoi = floatArrayOf(
                frame.roiLeft,
                frame.roiTop,
                frame.roiRight,
                frame.roiBottom
            )
            val mapped = offsetGroups(groups, regionLeft, regionTop, scaleX, scaleY)

            if (!running || !isAssistantEnabled()) return

            if (synchronized(stateLock) { states[window] !== state }) return

            AppLog.i("OrderAssistantEngine OCR result mapped=$mapped")
            // 3. 按 type 分别处理识别结果（参考 PhoneRobotOrderHelper.dealWithOcrText）。
            dealWithOcrText(entry, window, state, mapped, frame.hash, hashRoi, width, height)
        } catch (t: Throwable) {
            AppLog.e("OrderAssistantEngine OCR 处理异常 pkg=${entry.packageName}", t)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /**
     * 参考 PhoneRobotOrderHelper.dealWithOcrText：按 fromType 分成三条处理路径。
     * - 手机尾号：只处理手机尾号提示；
     * - 二次确认：按期望类型查找确认按钮并点击；
     * - 底部 / 整页：走底部行程状态规则。
     */
    private fun dealWithOcrText(
        entry: OcrEventEntry,
        window: OrderAssistantWindow,
        state: OrderWindowState,
        groups: List<OrderTextGroup>,
        hashResult: OrderOcrHelper.RoiHashResult,
        hashRoi: FloatArray,
        width: Int,
        height: Int
    ) {
        if (groups.isEmpty()) return
        val packageName = window.orderPackageName ?: return
        val expectedType = synchronized(state) { state.type }
        AppLog.i(
            "OrderAssistantEngine dealWithOcrText pkg=$packageName " +
                    "type=${entry.type} groups=${groups.size}"
        )
        when {
            OrderTypes.isCapturePhoneNum(entry.type) -> dealWithPhoneNumberOcr(
                packageName, window, state, groups, width, height
            )

            OrderTypes.isAgainCheck(entry.type) -> dealWithAgainCheckOcr(
                packageName, window, state, groups, width, height,
                entry.expectType, expectedType
            )

            else -> dealWithBottomOcr(
                packageName, window, state, groups, hashResult, hashRoi,
                width, height, entry.type, expectedType
            )
        }
    }

    private fun dealWithPhoneNumberOcr(
        packageName: String,
        window: OrderAssistantWindow,
        state: OrderWindowState,
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int
    ) {
        val result = OrderTextRules.classifyPhonePrompt(groups, width, height) ?: return
        AppLog.i(
            "OrderAssistant OCR phone pkg=$packageName type=${result.type} " +
                    "textLength=${result.text.length}"
        )
        handleClassification(window, state, result)
    }

    private fun dealWithAgainCheckOcr(
        packageName: String,
        window: OrderAssistantWindow,
        state: OrderWindowState,
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int,
        expectType: Int,
        expectedType: Int
    ) {
        val expect = if (expectType != OrderTypes.TYPE_NONE) {
            expectType
        } else {
            synchronized(state) { activeExpect(state) }
        }
        if (expect == OrderTypes.TYPE_NONE) return
        val result =
            OrderTextRules.classifyAgain(packageName, groups, width, height, expect) ?: return
        // OCR 期间状态可能已经变化，本次结果作废。
        if (synchronized(state) { state.type } != expectedType) return
        AppLog.i(
            "OrderAssistant OCR checkAgain pkg=$packageName expect=$expect " +
                    "type=${result.type} textLength=${result.text.length}"
        )
        handleClassification(window, state, result)
    }

    private fun dealWithBottomOcr(
        packageName: String,
        window: OrderAssistantWindow,
        state: OrderWindowState,
        groups: List<OrderTextGroup>,
        hashResult: OrderOcrHelper.RoiHashResult,
        hashRoi: FloatArray,
        width: Int,
        height: Int,
        fromType: Int,
        expectedType: Int
    ) {
        val allowPhonePrompt = synchronized(state) {
            activeTripPackage.get() == packageName ||
                    state.type == OrderTypes.TYPE_START_NEW_ORDER ||
                    state.type == OrderTypes.TYPE_ARRIVE_END
        }
        val expect = synchronized(state) { activeExpect(state) }
        val result = OrderTextRules.classify(
            packageName,
            groups,
            width,
            height,
            width,
            height,
            expect,
            allowPhonePrompt
        )
        // OCR 执行期间，缓存状态迁移（或无障碍更新）可能已改变状态；
        // 这种情况下本次 OCR 结果已经过期。
        if (synchronized(state) { state.type } != expectedType) {
            return
        }
        if (result == null) {
            maybeHandleDidiIncomingOrder(
                window,
                state,
                groups.joinToString("") { it.text },
                hashResult
            )
            return
        }
        val fullPage = OrderTypes.isCaptureWhole(fromType)
        AppLog.i(
            "OrderAssistant OCR pkg=$packageName " +
                    "hash=${hashResult.hash} type=${result.type} " +
                    "textLength=${result.text.length} from=${result.fromType}"
        )
        if (!fullPage &&
            result.fromType != OrderTypes.FROM_CHECK_AGAIN &&
            (OrderTypes.isCaptureBottom(result.fromType) ||
                    OrderTypes.isCaptureBottomRioHash(result.fromType))
        ) {
            calibrateHashRoi(window, state, result, height)
            updateRoiHashCache(
                window,
                state,
                result,
                hashResult,
                width,
                height,
                hashRoi
            )
        }
        handleClassification(window, state, result)
    }

    /**
     * CarPhoneExtention 的 DIDI 特例：新订单弹窗可以在底部状态变化之前，通过左右两侧的
     * 深色边框 hash 判定出来。提前停止其他平台的听单以提高接单速度；如果用户拒单，
     * 再在宽限期后恢复它们。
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
     * 移植自 CarPhoneExtention 的 checkIsAlreadyRobotOrderStatus(curRioHash, isCheckListening=true)。
     *
     * 原实现只探测当前类型的迁移目标（外加听单动画的快捷判断）。其他页面在这里不会被当作
     * 已知状态，因此会继续走一次全新的 OCR。
     */
    private fun applyCachedRoiState(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        roiHash: Float,
        isCheckListening: Boolean = true,
    ): Boolean {
        val currentType = synchronized(state) { state.type }
        if (currentType <= 0) return false

        val targetTypes = when (currentType) {
            OrderTypes.TYPE_LISTENING -> intArrayOf(
                OrderTypes.TYPE_START_NEW_ORDER,
                OrderTypes.TYPE_NEED_START_LISTEN
            )

            OrderTypes.TYPE_ARRIVE_END -> intArrayOf(
                OrderTypes.TYPE_NEED_START_LISTEN
            )

            OrderTypes.TYPE_START_NEW_ORDER -> intArrayOf(
                OrderTypes.TYPE_ARRIVE_END,
                OrderTypes.TYPE_NEED_START_LISTEN
            )

            OrderTypes.TYPE_NEED_START_LISTEN -> intArrayOf()

            else -> intArrayOf()
        }

        for (type in targetTypes) {
            if (type == OrderTypes.TYPE_LISTENING) {
                continue
            }
            val entry = state.findCachedRoiHash(state, type, roiHash) ?: continue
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

        if (isCheckListening) {
            if (currentType == OrderTypes.TYPE_LISTENING) {
                val own = state.findCachedRoiHash(
                    state,
                    OrderTypes.TYPE_LISTENING,
                    roiHash,
                )
                if (own != null) {
                    AppLog.i(
                        "OrderAssistant listening animation hit pkg=${window.orderPackageName} " +
                                "hash=$roiHash"
                    )
                    return true
                }
                synchronized(state) { state.listeningRioHashSet.add(roiHash) }
            } else {
                synchronized(state) { state.listeningRioHashSet.clear() }
            }
        }
        return false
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
                    "textLength=${result.text.length}"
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
                    "textLength=${entry.text.length}"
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
     * 移植自 OpenGLRunner.setCurRobotOrderBean。按窗口学习每种订单类型的底部 ROI hash 集合，
     * 之后只需 hash 帧即可解析行程状态，无需 OCR。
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
     * 移植自 OpenGLRunner.resetBottomHeightScale：一旦确认真实按钮矩形，就把 hash ROI 收紧到
     * 其周围，避免周边地图/动画像素让 hash 抖动。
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
            AppLog.i("OrderAssistantEngine ROI hash 区域校准 top=$posY bottom=$bottom")
            window.orderSetRoiHashRegion(0.02f, posY, 0.98f, bottom)
        }
    }

    private fun scheduleEndConfirm(
        window: OrderAssistantWindow,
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
            // 约 0.7s 后再次识别底部状态，确认行程确实结束，避免瞬时误识别。
            enqueueOcrEvent(window, state, OrderTypes.FROM_BOTTOM)
        }, delayMs)
    }

    private fun hashGap(type: Int): Float =
        if (type == OrderTypes.TYPE_LISTENING) {
            LISTENING_HASH_TOLERANCE
        } else {
            ROI_HASH_TOLERANCE
        }

    /**
     * 把 OCR 矩形从裁剪后的截图位图映射回整帧像素空间。
     *
     * 与 CarPhoneExtention 的映射方式一致：`(coord / croppedSize * regionSize + regionOrigin)`，
     * 其中 region 是被截取区域按归一化的 [hashRoi] 计算出的原点/尺寸。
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
                    val rect = line.rect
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

            // RemoteRobotOrderHelper.dealWithMyRobotOrderBean：听单中若底部结果包含确认类词条，
            // 说明出现了二次确认弹窗；直接用最近一次识别到的矩形点击它
            // （原实现会把 fromType 置为 CHECK_AGAIN）。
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
                    // 窗口已经到达期望状态。
                    state.expectType = OrderTypes.TYPE_NONE
                    state.expectClicked = false
                }
            }

            typeChanged = result.type != previousType
            if (typeChanged) {
                AppLog.i(
                    "OrderAssistant $packageName -> ${result.type} " +
                            "textLength=${result.text.length} rect=${result.rect}"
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
                        // RemoteRobotOrderHelper.dealWithMyRobotOrderBean：只有 LISTENING 结果才视为
                        // 行程结束（并恢复其他平台）。NEED_START 结果仅重置节流计时器，并保留行程引用。
                        lastStartAllAt = 0L
                        lastStopAllAt = 0L
                        if (result.type == OrderTypes.TYPE_LISTENING) {
                            // 行程结束的 OCR 结果需要约 0.7s 后的第二次扫描确认，
                            // 避免因为瞬时误识别而恢复其他平台。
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
                                scheduleEndConfirm(window, state, result.type, END_CONFIRM_DELAY_MS)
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
            AppLog.i("OrderAssistantEngine 检测到新订单 pkg=$packageName，暂停其他平台听单")
            window.showOrderAssistantTip("接单助手 · 新订单，已暂停其他平台听单", true)
            playNewOrderTtsIfNeeded()
        }
        if (welcomeText != null && welcomeText.isNotBlank()) {
            appContext?.let { OrderTtsHelper.speak(it, welcomeText) }
        }
        if (tripEnded) {
            AppLog.i("OrderAssistantEngine 行程结束确认 pkg=$packageName，恢复其他平台听单")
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
        AppLog.i("OrderAssistantEngine 手机尾号提示触发自动语音输入")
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

    // ---------------------------------------------------------------- 自动管理平台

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
            // 如果来单被拒，不要让其他所有平台一直处于收车状态。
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
        // 期望类型是听单/出车时，入队的事件会自动升级为二次确认（整页识别）。
        enqueueOcrEvent(window, state, OrderTypes.FROM_WHOLE_PAGE)
    }

    private fun scheduleManageRetries(packageName: String, expectType: Int, stop: Boolean) {
        // RemoteRobotOrderHelper.stopAllWindowToListeningOrder 会在 1s/2.5s 时发起复检，
        // 并在 5s 时做最终检查；startAllWindowToListeningOrder 在 2.5s 复检、5s 检查。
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

    // 与 RemoteRobotOrderHelper.checkAndChangeAgainOrderStatus 保持一致。
    private fun checkAndChangeAgainOrderStatus(sourcePackage: String, stop: Boolean) {
        val others = driverWindows()
            .filter { it.orderPackageName != sourcePackage }
            .filter { !isDisabled(it) }
        for (window in others) {
            val state = synchronized(stateLock) { states[window] } ?: continue
            val type = synchronized(state) { state.type }
            if (stop) {
                // 部分 App 会弹出二次确认弹窗；任何尚未收车的窗口都需要
                // CHECK_AGAIN 截帧并点击。
                if (type != OrderTypes.TYPE_NEED_START_LISTEN) {
                    requestManageExpectation(window, state, OrderTypes.TYPE_LISTENING)
                }
            } else {
                // 原实现只在“开始听单”方向对神州出行做复检。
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
                    "type=${typeOverride ?: state.type} textLength=${text.length} rect=$targetRect"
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
        // AutoClickHelper.checkAndAutoClick 结束时同样会调用 startCheckOrderBottomUtilStatusChanged(500)。
        enqueueOcrEvent(window, state, OrderTypes.FROM_BOTTOM, delayMs = 500L)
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
            AppLog.w("OrderAssistantEngine 媒体键确认失败，当前状态不可确认 type=$type")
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

    // ---------------------------------------------------------------- 辅助方法

    private fun requestScan(
        window: OrderAssistantWindow,
        fullPage: Boolean,
        delayMs: Long = 0L
    ) {
        val state = synchronized(stateLock) { states[window] } ?: return
        val type = if (fullPage) OrderTypes.FROM_WHOLE_PAGE else OrderTypes.FROM_BOTTOM
        enqueueOcrEvent(window, state, type, delayMs)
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
