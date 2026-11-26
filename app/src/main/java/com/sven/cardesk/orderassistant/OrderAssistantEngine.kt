package com.sven.cardesk.orderassistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.privacy.PrivacyConsent
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.order.MyRobotOrderBean
import com.sven.cardesk.order.RemoteAdbManager
import com.sven.cardesk.utils.ToastUtils
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingDeque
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
 * - 识别结果处理、自动收车 / 出车统一交给 [OrderResultManager]；
 *   ROI hash 缓存与校准交给 [OrderRoiHashManager]。
 * - 自动点击只出现在原助手同样自动化的流程中：行程开始时停止其他平台、行程结束时恢复它们、
 *   二次确认弹窗，以及显式“双击下一曲”的订单确认。
 */
object OrderAssistantEngine : OrderAssistantHost {

    private const val TAG = "OrderAssistant"

    // 检测/截帧/OCR/决策都由复制过来的 CarPhoneExtention 管线驱动
    // （OpenGLRunner + RemoteRobotOrderHelper）；引擎只保留窗口 UI、媒体键确认和语音输入。
    private const val USE_COPIED_PIPELINE = false

    private const val MIN_CHANGE_OCR_INTERVAL_MS = 500L
    private const val VOICE_COOLDOWN_MS = 12_000L

    // CarPhoneExtention 会对底部检测做防抖：每次 hash 变化都重新挂一个延迟检测，
    // 同时限制检测窗口，让持续动画也至少得到一次 OCR。
    private const val BOTTOM_DETECT_DELAY_MS = 500L
    private const val DETECT_WINDOW_MS = 2_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windows = CopyOnWriteArrayList<OrderAssistantWindow>()
    private val states = ConcurrentHashMap<OrderAssistantWindow, OrderWindowState>()
    private val stateLock = Any()

    /** driverWindows 过滤原因记录，只在原因变化时打日志，便于定位“窗口明明打开了却为 0”。 */
    private val driverWindowFilterReasons = ConcurrentHashMap<OrderAssistantWindow, String>()

    // 所有窗口共用一个 OCR 队列 + 一个 OCR 线程（参考 PhoneRobotOrderHelper）：
    // 入队只记录要识别哪个窗口，出队后先截图再 OCR，最后按 type 分发处理结果。
    private val ocrEventQueue: LinkedBlockingDeque<OcrEventEntry> = LinkedBlockingDeque()
    private var ocrThread: Thread? = null

    /** ROI hash 缓存、校准和刷新等基础能力统一交给管理器。 */
    private val roiHashManager = OrderRoiHashManager(
        isActive = { isAssistantActive() },
        onClassification = { window, state, result ->
            onRoiHashClassification(window, state, result)
        }
    )

    /** 识别结果处理与订单自动化（自动收车 / 自动出车）。 */
    private val resultManager = OrderResultManager(
        host = this,
        roiHashManager = roiHashManager
    )

    @Volatile
    private var running = false
    private var appContext: Context? = null
    private var preferences: DesktopPreferences? = null
    private var voiceManager: OrderVoiceInputManager? = null

    private var lastVoiceAt = 0L
    private var lastMediaNextAt = 0L
    private var mediaNextCount = 0

    // ---------------------------------------------------------------- OrderAssistantHost

    override val assistantContext: Context?
        get() = appContext

    override val assistantPreferences: DesktopPreferences?
        get() = preferences

    override fun isAssistantActive(): Boolean = running && isAssistantEnabled()

    override fun allWindows(): List<OrderAssistantWindow> = windows

    override fun stateOf(window: OrderAssistantWindow): OrderWindowState? =
        synchronized(stateLock) { states[window] }

    private fun onRoiHashClassification(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        result: OrderClassification
    ) {
        resultManager.handleClassification(window, state, result)
    }

    fun start(context: Context) {
        val application = context.applicationContext
        // 全局准则：隐私协议同意前，不初始化无障碍、TTS、OCR 等接单助手能力。
        if (!PrivacyConsent.canInitialize(application, "OrderAssistantEngine")) return
        appContext = application
        if (preferences == null) preferences = DesktopPreferences(application)
        if (voiceManager == null) voiceManager = OrderVoiceInputManager(application)
        if (!isAssistantEnabled()) {
            running = false
            voiceManager?.stop()
            hideStatusBars()
            AppLog.logW("OrderAssistantEngine 助手未启用，跳过启动")
            return
        }
        MyMediaTTSHelper.init(application)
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
        AppLog.logI("OrderAssistantEngine started")
    }

    /** 接收复制管线（RemoteRobotOrderHelper -> RemoteAdbManager）上报的状态。 */
    private fun onCopiedRobotOrderStatus(bean: MyRobotOrderBean) {
        if (!running || !isAssistantEnabled()) return
        val packageName = bean.packageName ?: return
        AppLog.logI("OrderAssistantEngine 收到复制管线状态 pkg=$packageName type=${bean.type}")
        mainHandler.post {
            val window = findWindow(packageName) ?: return@post
            val state = synchronized(stateLock) { states[window] } ?: return@post
            synchronized(state) {
                state.type = bean.type
                state.fromType = bean.fromType
                state.mainText = bean.mainTextStr ?: ""
                state.mainRect = Rect(bean.mainTextRect)
                state.captureAt = System.currentTimeMillis()
            }
            resultManager.updateStatusBar(window, state)
            when (bean.type) {
                OrderTypes.TYPE_PHONE_NUMBER ->
                    window.showOrderAssistantTip("接单助手 · 请报手机尾号", true)

                OrderTypes.TYPE_START_NEW_ORDER ->
                    window.showOrderAssistantTip("接单助手 · 新订单来了", false)

                OrderTypes.TYPE_ARRIVE_END ->
                    window.showOrderAssistantTip("接单助手 · 开始行程", false)
            }
        }
    }

    fun stop() {
        running = false
        val stateSnapshot = synchronized(stateLock) { states.values.toList() }
        stateSnapshot.forEach { state ->
            roiHashManager.reset(state)
            cancelPendingDetect(state)
        }
        for (window in windows) {
            window.orderSetRoiHashListener(null)
        }
        if (USE_COPIED_PIPELINE) {
            RemoteAdbManager.getInstance().setRobotOrderStatusListener(null)
            RobotOrderBridge.syncSettings(enabled = false, disabledPackages = emptySet())
        }
        stopOcrThread()
        resultManager.reset()
        MyMediaTTSHelper.stop()
        voiceManager?.stop()
        hideStatusBars()
        AppLog.logI("OrderAssistantEngine stopped")
    }

    fun isRunning(): Boolean = running

    fun isAssistantEnabled(): Boolean = preferences?.orderAssistantEnabled == true

    /**
     * 语音快捷指令：直接执行接单助手动作，不经过大模型。
     *
     * 停止听单 / 开始听单 按当前窗口状态点击主按钮；确认行程复用媒体键确认逻辑；
     * 结束行程点击行程中 / 到达终点页面的主按钮。
     */
    fun executeVoiceCommand(command: String): String {
        if (!isAssistantActive()) {
            return "接单助手未开启"
        }
        return when (command) {
            "开始听单" -> {
                val count = resultManager.clickMainButtonForTypes(
                    setOf(OrderTypes.TYPE_NEED_START_LISTEN)
                )
                if (count > 0) "正在开始听单" else "当前没有可以听单的平台"
            }

            "停止听单" -> {
                val count = resultManager.clickMainButtonForTypes(
                    setOf(OrderTypes.TYPE_LISTENING)
                )
                if (count > 0) "正在停止听单" else "当前没有正在听单的平台"
            }

            "确认行程", "确认订单" -> {
                val count = resultManager.clickMainButtonForTypes(
                    setOf(OrderTypes.TYPE_START_NEW_ORDER, OrderTypes.TYPE_ARRIVE_END)
                )
                if (count > 0) "正在确认当前行程" else "当前没有可确认的行程"
            }

            "结束行程", "完成行程", "结束订单", "完成订单" -> {
                val count = resultManager.endTripAndResumeListening()
                if (count > 0) "正在结束当前行程" else "当前没有可结束的行程"
            }

            else -> "暂不支持该接单助手指令"
        }
    }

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
                window.showOrderAssistantStatus(
                    OrderTypes.TYPE_NONE,
                    disabled = false,
                    enabled = false
                )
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
        roiHashManager.resetAll(stateSnapshot)
        for (window in windows) {
            window.orderSetRoiHashListener(null)
        }
        resultManager.reset()
        AppLog.logI("OrderAssistantEngine 助手已关闭，清理窗口状态")
        if (USE_COPIED_PIPELINE) {
            RemoteAdbManager.getInstance().setRobotOrderStatusListener(null)
            RobotOrderBridge.syncSettings(enabled = false, disabledPackages = emptySet())
        }
        stopOcrThread()
        MyMediaTTSHelper.stop()
        voiceManager?.stop()
        synchronized(stateLock) {
            states.values.forEach { state ->
                synchronized(state) {
                    state.expectClickType = OrderTypes.TYPE_NONE
                    state.expectClicked = false
                }
            }
        }
        hideStatusBars()
    }

    fun registerWindow(window: OrderAssistantWindow) {
        ensureWindowRegistered(window)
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

    /**
     * 把窗口加入接单助手的窗口列表。
     *
     * [registerWindow] 只在 Activity 初始化 / onResume 时批量调用；运行期间新增的窗口
     * （例如关闭旧窗口后重新添加、快捷启动窗口）只会触发 [onWindowAppChanged]。
     * 如果这里不补充注册，它的 state 会存在且 isDriverApp=true，但 windows 列表里没有它，
     * 导致 driverWindows() 返回 0。
     */
    private fun ensureWindowRegistered(window: OrderAssistantWindow) {
        if (windows.addIfAbsent(window)) {
            AppLog.logI("OrderAssistantEngine 补充注册窗口 pkg=${window.orderPackageName}")
        }
    }

    private fun attachRoiHashListener(window: OrderAssistantWindow) {
        if (isAssistantEnabled() && OrderTypes.isDriverApp(window.orderPackageName)) {
            window.orderSetRoiHashListener { result -> onWindowRoiHash(window, result) }
            val state = synchronized(stateLock) { states[window] }
            roiHashManager.applyRoiHashRegion(window, state)
        } else {
            window.orderSetRoiHashListener(null)
        }
    }

    fun unregisterWindow(window: OrderAssistantWindow) {
        window.orderSetRoiHashListener(null)
        windows.remove(window)
        driverWindowFilterReasons.remove(window)
        AppLog.logI("OrderAssistantEngine 注销窗口 pkg=${window.orderPackageName}")
        val removed = synchronized(stateLock) { states.remove(window) }
        removed?.let {
            roiHashManager.reset(it)
            cancelPendingDetect(it)
        }
        if (removed != null) {
            resultManager.onWindowRemoved(removed.packageName)
        }
        window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, disabled = false, enabled = false)
    }

    /**
     * 用当前窗口板上的宿主列表同步接单助手窗口集合：新增宿主立即注册，
     * 已从窗口板移除的宿主立即注销，避免窗口增减后 driverWindows() 使用旧列表。
     */
    fun syncWindows(current: List<OrderAssistantWindow>) {
        val currentSet = HashSet(current)
        windows.filter { it !in currentSet }.forEach { unregisterWindow(it) }
        current.forEach { registerWindow(it) }
    }

    fun onWindowAppChanged(window: OrderAssistantWindow) {
        ensureWindowRegistered(window)
        AppLog.logI("OrderAssistantEngine 窗口应用切换 pkg=${window.orderPackageName}")
        val previous = synchronized(stateLock) {
            val old = states.remove(window)
            val packageName = window.orderPackageName
            if (packageName != null && OrderTypes.isDriverApp(packageName)) {
                states[window] = OrderWindowState(packageName)
            }
            old
        }
        if (previous != null) {
            resultManager.onWindowRemoved(previous.packageName)
        }
        previous?.let {
            roiHashManager.reset(it)
            cancelPendingDetect(it)
        }
        window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, disabled = false, enabled = false)
        attachRoiHashListener(window)
        if (running) refreshStatusBars()
    }

    /**
     * 窗口尺寸变化（拖动调整宽度 / 全屏切换）后，重置该窗口的接单助手逻辑并重新走一遍：
     * - 丢弃旧尺寸下排队中的截图 / OCR 任务；
     * - 清空 ROI hash 学习结果与校准区域；
     * - 重置订单状态、二次确认、手机尾号等流程状态；
     * - 立即安排一次底部识别，同时下一帧 hash 也会重新触发检测。
     */
    fun onWindowSizeChanged(window: OrderAssistantWindow) {
        if (USE_COPIED_PIPELINE) return
        ensureWindowRegistered(window)
        val state = stateOf(window) ?: return
        if (!state.isDriverApp) return
        AppLog.logI(
            "OrderAssistantEngine 窗口尺寸变化，重置接单助手 pkg=${window.orderPackageName} " +
                    "size=${window.orderWidth}x${window.orderHeight}"
        )
        cancelPendingDetect(state)
        synchronized(state) {
            // 让旧尺寸下已经入队 / 正在识别的结果失效。
            state.layoutGeneration++
            state.lastRoiHash = -1f
            state.lastOcrAt = 0L
            state.lastScanAt = 0L
        }
        ocrEventQueue.removeAll { it.window === window }
        roiHashManager.reset(state, resetRoiRegion = true)
        resultManager.onWindowSizeChanged(window, state)
        roiHashManager.applyRoiHashRegion(window, state)
        enqueueOcrEvent(window, state, OrderTypes.FROM_BOTTOM, delayMs = 300L)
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
     */
    fun handleMediaKeyEvent(keyCode: Int, action: Int): Boolean {
        if (!running || !isAssistantEnabled()) return false
        if (driverWindows().isEmpty()) return false

        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                val window = resultManager.activeTripWindow() ?: return false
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
                            AppLog.logI("OrderAssistantEngine 媒体键双击，自动确认当前订单")
                            resultManager.autoConfirmCurrentOrder()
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
                    AppLog.logI("OrderAssistantEngine 媒体键 $keyCode 触发语音输入")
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
        val window = resultManager.activeTripWindow() ?: driverWindows().firstOrNull()
        if (window == null) {
            if (manual) ToastUtils.show(context, "当前没有正在运行的接单窗口")
            return
        }
        val manager = voiceManager ?: return
        if (manager.isListening()) {
            manager.stop()
            AppLog.logI("OrderAssistantEngine 取消当前语音输入")
            window.showOrderAssistantTip("接单助手 · 已取消语音输入", false)
            return
        }
        val now = System.currentTimeMillis()
        if (manual && now - lastVoiceAt < 1_500L) return
        lastVoiceAt = now
        AppLog.logI("OrderAssistantEngine 启动语音输入 manual=$manual")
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
                        requestScan(window, fullPage = true, delayMs = 700L)
                    }
                }
            },
            onError = { message ->
                window.showOrderAssistantTip("接单助手 · $message", true)
            }
        )
    }

    override fun injectDigits(window: OrderAssistantWindow, digits: String) {
        val packageName = window.orderPackageName
        val accessibility = OrderAccessibilityService.instance
        if (packageName != null && accessibility != null &&
            accessibility.setTextForPackage(packageName, digits)
        ) {
            AppLog.logI("OrderAssistantEngine 已通过无障碍直接写入尾号")
            return
        }
        AppLog.logI("OrderAssistantEngine 无障碍写入不可用，降级为按键注入尾号")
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

        val changed = roiHashManager.isRoiHashChanged(state, roiHash)

        if (!changed) {
            // 微小变化，没有变化就直接返回，不做处理；
            return
        }

        AppLog.logI(
            "OrderAssistant roiHash changed pkg=${window.orderPackageName} " +
                    "hash=$roiHash type=$currentType"
        )

        // 新 hash 已命中缓存结果时立即采用， 不再调度 OCR。
        val cached = roiHashManager.applyCachedRoiState(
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
            AppLog.logI(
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
     * [fromType] 使用 fromType 常量：
     * - [OrderTypes.FROM_BOTTOM]：底部状态 ROI；
     * - [OrderTypes.FROM_WHOLE_PAGE]：整页识别；
     * - [OrderTypes.FROM_PHONE_NUMBER]：手机尾号；
     * - [OrderTypes.FROM_CHECK_AGAIN]：点击后的二次确认。
     */
    override fun enqueueOcrEvent(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        fromType: Int,
        delayMs: Long,
        changeDriven: Boolean
    ) {
        if (!running || !isAssistantEnabled()) return
        if (synchronized(stateLock) { states[window] !== state }) return
        val packageName = window.orderPackageName ?: return
        if (delayMs > 0L) {
            mainHandler.postDelayed({
                enqueueOcrEventNow(window, state, packageName, fromType, changeDriven)
            }, delayMs)
        } else {
            enqueueOcrEventNow(window, state, packageName, fromType, changeDriven)
        }
    }

    private fun enqueueOcrEventNow(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        packageName: String,
        fromType: Int,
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
        val (expectType, layoutGeneration) = synchronized(state) {
            resultManager.activeExpect(state) to state.layoutGeneration
        }

        // 同一窗口同一类型只保留最新一次请求：截图在出队时才执行，旧请求已经没有意义。
        ocrEventQueue.removeAll {
            it.packageName == packageName && it.fromType == fromType
        }
        val entry = OcrEventEntry(
            packageName = packageName,
            fromType = fromType,
            window = window,
            state = state,
            expectType = expectType,
            layoutGeneration = layoutGeneration
        )
        if (OrderTypes.isCaptureBottom(fromType)) {
            // 底部状态轮询优先级最低，排队等待。
            ocrEventQueue.offerLast(entry)
        } else {
            // 整页 / 手机尾号 / 二次确认由用户动作触发，优先处理。
            ocrEventQueue.offerFirst(entry)
        }
        AppLog.logI(
            "OrderAssistantEngine enqueueOcrEvent pkg=$packageName " +
                    "fromType=$fromType expect=$expectType size=${ocrEventQueue.size}"
        )
        startOcrThread()
    }

    /** 有明确的点击期望时，下一帧按二次确认处理（与参考实现的 CHECK_AGAIN 一致）。 */
    private fun resolveScanType(fromType: Int, expectType: Int): Int {
        if (!OrderTypes.isCaptureBottom(fromType) && !OrderTypes.isCaptureWhole(fromType)) {
            return fromType
        }
        return when (expectType) {
            OrderTypes.TYPE_LISTENING,
            OrderTypes.TYPE_NEED_START_LISTEN -> OrderTypes.FROM_CHECK_AGAIN

            else -> fromType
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
                    AppLog.logW("OrderAssistantEngine OCR 队列读取失败：$t")
                    continue
                }
                try {
                    handleOcrEvent(entry)
                } catch (t: Throwable) {
                    AppLog.logE("OrderAssistantEngine OCR 处理失败", t)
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
        if (entry.layoutGeneration != synchronized(state) { state.layoutGeneration }) {
            AppLog.logI(
                "OrderAssistantEngine 窗口布局已变化，丢弃旧 OCR 事件 " +
                        "pkg=${entry.packageName} fromType=${entry.fromType}"
            )
            return
        }
        val recheckKeepType = synchronized(state) {
            state.type
        }
        if (window.orderWidth <= 0 || window.orderHeight <= 0) return
        AppLog.logI(
            "OrderAssistantEngine OCR start pkg=${entry.packageName} fromType=${entry.fromType} " +
                    "fullPage=${entry.fullPage} waitMs=${System.currentTimeMillis() - entry.requestAt}"
        )

        // 1. 先截图：与参考实现一致，出队之后才截取当前帧。
        //    这里仍需要帧来计算 ROI hash / 黑屏判断；Bitmap 是惰性创建的，
        //    无障碍命中时不会分配 Bitmap，也不会进入 OCR。
        val frame = window.orderCaptureOcrFrame(entry.fullPage)
        if (frame == null) {
            AppLog.logW("OrderAssistantEngine 截帧失败 pkg=${entry.packageName} fromType=${entry.fromType}")
            synchronized(state) { state.lastRoiHash = -1f }
            return
        }
        val curRoiHash = frame.hash.hash
        if (synchronized(state) { state.type } != recheckKeepType) return
        if (recheckKeepType != OrderTypes.TYPE_LISTENING &&
            !OrderTypes.isResumeListen(entry.fromType)
        ) {
            // 如果前面已经更新了curType和curRoiHash；的情况下；已经判断好了，就不再需要去OCR；
            val cachedEntry = roiHashManager.findCachedRoiHash(state, recheckKeepType, curRoiHash)
            if (cachedEntry != null) {
                synchronized(state) { state.lastRoiHash = curRoiHash }
                return
            }
        }

        val width = window.orderWidth
        val height = window.orderHeight

        // 2. 无障碍优先：节点文字直接交给原有 OCR 处理链路。
        //    节点 rect 使用虚拟屏像素坐标，与 OCR 映射后的整帧坐标一致。
        val accessibilityGroups = OrderAccessibilityService.instance
            ?.scanPackage(entry.packageName, window.orderDisplayId)
            ?.let { filterGroupsToOcrRegion(it, frame.ocrRect, width, height) }
            .orEmpty()
        if (accessibilityGroups.isNotEmpty()) {
            if (!running || !isAssistantEnabled()) return
            if (synchronized(stateLock) { states[window] !== state }) return
            if (entry.layoutGeneration != synchronized(state) { state.layoutGeneration }) return
            AppLog.logI(
                "OrderAssistantEngine 无障碍读数 pkg=${entry.packageName} " +
                        "fromType=${entry.fromType} " +
                        "groups=${accessibilityGroups.size} " +
                        "text=${accessibilityGroups.joinToString("|") { it.text }}"
            )
            val handled = resultManager.dealWithOcrText(
                entry, window, state, accessibilityGroups, frame.hash, frame.ocrRect, width, height
            )
            if (handled) {
                val now = System.currentTimeMillis()
                synchronized(state) {
                    state.lastRoiHash = curRoiHash
                    state.lastOcrAt = now
                    state.lastScanAt = now
                }
                AppLog.logI(
                    "OrderAssistantEngine 无障碍命中，跳过 OCR pkg=${entry.packageName} " +
                            "fromType=${entry.fromType} " +
                            "lines=${accessibilityGroups.sumOf { it.lines.size }}"
                )
                return
            }
            AppLog.logI(
                "OrderAssistantEngine 无障碍未命中规则，回退 OCR pkg=${entry.packageName} " +
                        "fromType=${entry.fromType}"
            )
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
            AppLog.logW("OrderAssistantEngine handleOcrEvent pkg=${entry.packageName} curRoiHash=${curRoiHash}")
            synchronized(state) {
                val now = System.currentTimeMillis()
                state.lastRoiHash = curRoiHash
                state.lastOcrAt = now
                state.lastScanAt = now
            }
            // 3. OCR 识别（无障碍不可用或未命中规则时的兜底）。
            val groups = OrderOcrHelper.recognize(bitmap) ?: return

            if (synchronized(state) { state.type } != recheckKeepType) return

            // 把 OCR 坐标从裁剪后的位图映射回整帧像素空间，保证点击坐标仍然有效。
            val regionLeft = (frame.ocrRect.left * width).roundToInt()
            val regionTop = (frame.ocrRect.top * height).roundToInt()
            val regionRight = (frame.ocrRect.right * width).roundToInt()
            val regionBottom = (frame.ocrRect.bottom * height).roundToInt()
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
            // 计算出OCR 的文本的占据整个窗口的Rect的坐标
            val mapped = offsetGroups(groups, regionLeft, regionTop, scaleX, scaleY)

            if (!running || !isAssistantEnabled()) return
            if (synchronized(stateLock) { states[window] !== state }) return
            if (entry.layoutGeneration != synchronized(state) { state.layoutGeneration }) return
            if (synchronized(state) { state.type } != recheckKeepType) return

            AppLog.logI("OrderAssistantEngine OCR result mapped=$mapped")
            // 4. 按 type 分别处理识别结果（参考 PhoneRobotOrderHelper.dealWithOcrText）。
            resultManager.dealWithOcrText(
                entry, window, state, mapped, frame.hash, frame.ocrRect, width, height
            )
        } catch (t: Throwable) {
            AppLog.logE("OrderAssistantEngine OCR 处理异常 pkg=${entry.packageName}", t)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /**
     * 无障碍节点覆盖整页或整块显示区域；这里按本次截图实际捕获的 ROI 过滤，
     * 让无障碍路径与 OCR 路径看到相同区域，避免读到页面其它位置的文字造成误判。
     */
    private fun filterGroupsToOcrRegion(
        groups: List<OrderTextGroup>,
        ocrRect: RectF,
        width: Int,
        height: Int
    ): List<OrderTextGroup> {
        val left = (ocrRect.left * width).toInt()
        val top = (ocrRect.top * height).toInt()
        val right = (ocrRect.right * width).toInt()
        val bottom = (ocrRect.bottom * height).toInt()
        if (left <= 0 && top <= 0 && right >= width && bottom >= height) {
            return groups
        }
        val region = Rect(left, top, right, bottom)
        val result = ArrayList<OrderTextGroup>(groups.size)
        for (group in groups) {
            val lines = group.lines.filter { Rect.intersects(it.rect, region) }
            if (lines.isEmpty()) continue
            result.add(OrderTextGroup(lines.joinToString("") { it.text }, lines))
        }
        return result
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

    override fun onPhoneNumberPrompt(
        window: OrderAssistantWindow,
        state: OrderWindowState
    ) {
        maybeStartVoiceForPhonePrompt(window, state)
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
        AppLog.logI("OrderAssistantEngine 手机尾号提示触发自动语音输入")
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
                        requestScan(window, fullPage = true, delayMs = 700L)
                    }
                }
            },
            onError = { message ->
                window.showOrderAssistantTip("接单助手 · $message", true)
            }
        )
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

    override fun driverWindows(): List<OrderAssistantWindow> {
        val result = ArrayList<OrderAssistantWindow>(windows.size)
        for (window in windows) {
            val name = window.orderPackageName
            val width = window.orderWidth
            val height = window.orderHeight
            val reason = when {
                name == null -> "pkg=null"
                !OrderTypes.isDriverApp(name) -> "notDriverApp"
                width <= 0 || height <= 0 -> "displayNotReady(${width}x$height)"
                else -> null
            }
            if (reason == null) {
                result.add(window)
                driverWindowFilterReasons.remove(window)
                continue
            }
            val previous = driverWindowFilterReasons.put(window, reason)
            if (previous != reason) {
                AppLog.logI("OrderAssistant driverWindows 跳过窗口 pkg=$name reason=$reason")
            }
        }
        return result
    }

    override fun isDisabled(window: OrderAssistantWindow): Boolean {
        val packageName = window.orderPackageName ?: return true
        return preferences?.orderAssistantDisabledPackages()?.contains(packageName) == true
    }
}
