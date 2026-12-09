package com.sven.cardesk.orderassistant

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.privacy.PrivacyConsent
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.WindowTopActivityEvent
import com.sven.cardesk.order.MyRobotOrderBean
import com.sven.cardesk.order.RemoteAdbManager
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingDeque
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

    // CarPhoneExtention 会对底部检测做防抖：每次 hash 变化都重新挂一个延迟检测，
    // 同时限制检测窗口，让持续动画也至少得到一次 OCR。
    private const val BOTTOM_DETECT_DELAY_MS = 500L
    private const val DETECT_WINDOW_MS = 2_000L

    /**
     * 底部 OCR 没有识别到 type（type=-1）时，放大截图区域重试一次（参考 CarPhoneExtention
     * `OpenGLCaptureHelper.captureBottomROI` 的 adjustBottomCaptureTopStatus）：
     * 截图高度上下各扩展 原高度 * 0.1，总高度为原来的 1.2 倍，向下最多到窗口最底部。
     */
    private const val OCR_RETRY_EXPAND_RATIO = 0.1f

    /**
     * type=-1 后延迟重新截图识别的时间（参考 CarPhoneExtention
     * `checkAndCaptureOrderPageInfo` 中 `startCheckOrderBottomUtilStatusChanged(false, FROM_BOTTOM, 500)`）。
     */
    private const val OCR_RETRY_DELAY_MS = 500L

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
        // roiHash 缓存命中也代表重新识别到了订单类型，清空 type=-1 的重试状态。
        clearOcrErrorState(state)
        resultManager.handleClassification(window, state, result)
    }

    fun start(context: Context) {
        val application = context.applicationContext
        // 全局准则：隐私协议同意前，不初始化无障碍、TTS、OCR 等接单助手能力。
        if (!PrivacyConsent.canInitialize(application, "OrderAssistantEngine")) return
        appContext = application
        if (preferences == null) preferences = DesktopPreferences(application)
        if (!isAssistantEnabled()) {
            running = false
            hideStatusBars()
            AppLog.logW("OrderAssistantEngine 助手未启用，跳过启动")
            return
        }
        MyMediaTTSHelper.init(application)
        running = true
        if (!EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().register(this)
        }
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
                OrderTypes.TYPE_START_NEW_ORDER ->
                    window.showOrderAssistantTip("接单助手 · 新订单来了", false)

                OrderTypes.TYPE_ARRIVE_END ->
                    window.showOrderAssistantTip("接单助手 · 开始行程", false)
            }
        }
    }

    fun stop() {
        running = false
        if (EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().unregister(this)
        }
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

            "打乘客电话", "拨打乘客电话", "联系乘客", "给乘客打电话" ->
                resultManager.callPassenger()

            else -> "暂不支持该接单助手指令"
        }
    }

    /**
     * 语音助手识别到连续四位数字时调用。
     *
     * 只有当前存在正在行程中的窗口才处理：对该窗口做整页 OCR，查找手机尾号提示
     * （前 / 后）以及数字键盘按键坐标，再按坐标点击输入对应两位尾号。
     *
     * @return true 表示已经进入尾号输入流程；false 表示当前没有行程窗口或文本不含四位数字。
     */
    fun handleVoicePhoneDigits(text: String): Boolean {
        if (!isAssistantActive()) return false
        val digits = OrderVoiceDigits.extractFourDigits(text) ?: return false
        return startPhoneTailInput(digits)
    }

    /**
     * 手机尾号页由接单助手主动触发语音后调用。
     *
     * 与普通语音指令相比允许“后四位 1234 / 尾号 1234”这类数字总数超过四位的说法，
     * 只取最后一组连续四位数字。
     */
    fun handleVoicePhoneTailDigits(text: String): Boolean {
        if (!isAssistantActive()) return false
        val digits = OrderVoiceDigits.extractTailDigits(text) ?: return false
        return startPhoneTailInput(digits)
    }

    private fun startPhoneTailInput(digits: String): Boolean {
        val window = resultManager.activeTripWindow() ?: return false
        val state = stateOf(window) ?: return false
        AppLog.logI(
            "OrderAssistantEngine 语音四位数字准备识别尾号输入页 " +
                    "pkg=${window.orderPackageName} digits=$digits"
        )
        MyMediaTTSHelper.stopNewOrderAlarm()
        window.showOrderAssistantTip("接单助手 · 正在识别尾号输入页", true)
        enqueueOcrEvent(
            window,
            state,
            OrderTypes.FROM_VOICE_PHONE_TAIL,
            phoneDigits = digits
        )
        return true
    }

    /**
     * 用户真实点击窗口后调用（自动注入的 orderTap 不会走这里）。
     *
     * 行程中用户点了一下页面后，延迟发起一次整页识别：如果页面跳到了电话拨号页，
     * 说明刚才点击的位置就是“打乘客电话”按钮，缓存下来供语音指令复用；如果没有
     * 跳到拨号页，则由 [OrderResultManager] 清除旧坐标。
     */
    fun onUserTap(window: OrderAssistantWindow, x: Float, y: Float) {
        if (USE_COPIED_PIPELINE) return
        if (!running || !isAssistantEnabled()) return
        val state = stateOf(window) ?: return
        if (!state.isDriverApp) return
        if (resultManager.activeTripWindow() !== window) return
        val type = synchronized(state) { state.type }
        if (type != OrderTypes.TYPE_START_NEW_ORDER &&
            type != OrderTypes.TYPE_ARRIVE_END
        ) {
            return
        }
        // 页面已经在系统拨号器上时，用户点的是拨号动作，不是平台里的“打乘客电话”按钮。
        if (OrderAccessibilityService.instance?.isDialerPage(window.orderDisplayId) == true) {
            return
        }
        AppLog.logI(
            "OrderAssistantEngine 用户点击，准备学习打电话位置 " +
                    "pkg=${window.orderPackageName} x=$x y=$y type=$type"
        )
        resultManager.onUserTap(window, state, x, y)
    }

    /**
     * 承接 MySuperServer 通过 IMyAppService.sendMsg 推送的窗口最上层 Activity。
     *
     * <p>点击窗口内“打乘客电话”按钮 / 用户手动点击后，服务端会在
     * onForegroundActivitiesChanged 回调里查询任务栈并 push 最新 topActivity。
     * 这里交给 [OrderResultManager] 判断是否已经进入拨号 / 通话页面，
     * 不再只依赖固定 2 秒后的轮询。</p>
     */
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onWindowTopActivity(event: WindowTopActivityEvent) {
        if (!running || !isAssistantEnabled()) return
        resultManager.onWindowTopActivity(event.packageName, event.displayId, event.topActivity)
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
        resultManager.onWindowDestroyed(window)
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
     * - 重置订单状态、二次确认等流程状态；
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
            state.lastOcrErrorRioHash = -1f
            state.ocrErrorExpanded = false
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
     * 是否有任意窗口的虚拟屏正在显示输入法键盘。
     *
     * 宿主窗口据此决定是否让出输入焦点：窗口里的键盘可见时宿主窗口不能再抢焦点，
     * 否则系统会把输入法切回主屏并销毁键盘（表现为点键盘键盘就消失、无法输入）。
     * 无障碍服务未连接时返回 false（拿不到键盘状态，维持原有行为）。
     */
    fun hasVisibleImeOnAnyWindow(): Boolean {
        val imeDisplays = OrderAccessibilityService.displaysWithIme() ?: return false
        if (imeDisplays.isEmpty()) return false
        for (window in windows) {
            val displayId = window.orderDisplayId
            if (displayId > 0 && displayId in imeDisplays) return true
        }
        return false
    }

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
        }
        return false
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
     * - [OrderTypes.FROM_CHECK_AGAIN]：点击后的二次确认；
     * - [OrderTypes.FROM_VOICE_PHONE_TAIL]：语音报出的四位尾号，整页识别输入页与数字键盘。
     */
    override fun enqueueOcrEvent(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        fromType: Int,
        delayMs: Long,
        changeDriven: Boolean,
        phoneDigits: String?
    ) {
        if (!running || !isAssistantEnabled()) return
        if (synchronized(stateLock) { states[window] !== state }) return
        val packageName = window.orderPackageName ?: return
        mainHandler.postDelayed({
            enqueueOcrEventNow(
                window, state, packageName, fromType, changeDriven, phoneDigits
            )
        }, delayMs)
    }

    private fun enqueueOcrEventNow(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        packageName: String,
        fromType: Int,
        changeDriven: Boolean,
        phoneDigits: String?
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
            layoutGeneration = layoutGeneration,
            phoneDigits = phoneDigits
        )
        if (OrderTypes.isCaptureBottom(fromType)) {
            // 底部状态轮询优先级最低，排队等待。
            ocrEventQueue.offerLast(entry)
        } else {
            // 整页 / 二次确认由用户动作触发，优先处理。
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
        //    参考 OpenGLRunner.requestCapture：底部状态上一次 type=-1 的 errorRioHash 与当前
        //    roiHash 相同时，第二次截图放大区域；已经放大过仍相同则不再截图 OCR。
        //    这里仍需要帧来计算 ROI hash / 黑屏判断；Bitmap 是惰性创建的，
        //    无障碍命中时不会分配 Bitmap，也不会进入 OCR。
        val captureDecision = if (OrderTypes.isCaptureBottom(entry.fromType)) {
            decideBottomCapture(window, state)
        } else {
            BottomCaptureDecision.NORMAL
        }
        if (captureDecision == BottomCaptureDecision.SKIP) {
            AppLog.logI(
                "OrderAssistantEngine type=-1 且 errorRioHash 未变化，已放大重试过，跳过 OCR " +
                        "pkg=${entry.packageName} fromType=${entry.fromType}"
            )
            return
        }
        val expanded = captureDecision == BottomCaptureDecision.EXPANDED
        val frame = window.orderCaptureOcrFrame(
            entry.fullPage,
            if (expanded) OCR_RETRY_EXPAND_RATIO else 0f
        )
        if (frame == null) {
            AppLog.logW("OrderAssistantEngine 截帧失败 pkg=${entry.packageName} fromType=${entry.fromType}")
            // 没有拿到画面：本次没有识别结论，清空 type=-1 的重试状态，等下一次事件重新开始。
            clearOcrErrorState(state)
            synchronized(state) { state.lastRoiHash = -1f }
            return
        }
        val curRoiHash = frame.hash.hash
        // 记录本次实际截图的 hash：type=-1 的下一次重试判定依赖它判断画面是否变化。
        synchronized(state) { state.lastRoiHash = curRoiHash }
        val isVoicePhoneTail = OrderTypes.isVoicePhoneTail(entry.fromType)
        // 尾号页 / 行程页巡检必须拿整页 OCR：
        // 数字键盘、继续接单按钮可能不在无障碍树中，也必须在同一个 hash 下重复识别。
        val forceWholePageOcr = isVoicePhoneTail ||
                OrderTypes.isTripPageState(entry.fromType)
        if (!forceWholePageOcr && synchronized(state) { state.type } != recheckKeepType) return
        if (!forceWholePageOcr &&
            recheckKeepType != OrderTypes.TYPE_LISTENING &&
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
        //    尾号输入页 / 行程页巡检必须走整页 OCR：
        //    数字键盘、继续接单按钮可能不在无障碍树中，且需要 OCR 坐标。
        val accessibilityGroups = if (forceWholePageOcr) {
            emptyList()
        } else {
            OrderAccessibilityService.instance
                ?.scanPackage(entry.packageName, window.orderDisplayId)
                ?.let { filterGroupsToOcrRegion(it, frame.ocrRect, width, height) }
                .orEmpty()
        }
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
                clearOcrErrorState(state)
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
            clearOcrErrorState(state)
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
                state.lastOcrAt = now
                state.lastScanAt = now
            }
            // 3. OCR 识别（无障碍不可用或未命中规则时的兜底）。
            //    尾号输入页 OCR 失败时仍继续走结果处理，以便使用上次缓存的键盘坐标。
            val ocrResult = OrderOcrHelper.recognize(bitmap)
            if (ocrResult == null && !isVoicePhoneTail) {
                // 识别超时 / 失败：本次没有结论，清空 type=-1 的重试状态。
                clearOcrErrorState(state)
                return
            }
            val groups = ocrResult ?: emptyList()

            if (!forceWholePageOcr &&
                synchronized(state) { state.type } != recheckKeepType
            ) {
                return
            }

            // 把 OCR 坐标从裁剪后的位图映射回整帧像素空间，保证点击坐标仍然有效。
            // 计算出OCR 的文本的占据整个窗口的Rect的坐标
            val mapped = mapGroupsToFrame(groups, frame, width, height)

            if (!running || !isAssistantEnabled()) return
            if (synchronized(stateLock) { states[window] !== state }) return
            if (entry.layoutGeneration != synchronized(state) { state.layoutGeneration }) return
            if (!forceWholePageOcr &&
                synchronized(state) { state.type } != recheckKeepType
            ) {
                return
            }

            AppLog.logI("OrderAssistantEngine OCR result mapped=$mapped")
            // 4. 按 type 分别处理识别结果（参考 PhoneRobotOrderHelper.dealWithOcrText）。
            val handled = resultManager.dealWithOcrText(
                entry, window, state, mapped, frame.hash, frame.ocrRect, width, height
            )
            if (handled) {
                clearOcrErrorState(state)
            } else if (!isVoicePhoneTail && OrderTypes.isCaptureBottom(entry.fromType)) {
                // 5. 没有识别到 type（type=-1）：记录 errorRioHash，并延迟 500ms 重新截图识别。
                //    连续两次 errorRioHash 相同时，下一次截图放大区域；
                //    放大后仍然 type=-1 就不再触发延迟 OCR，等下一次 roiHash 变化。
                scheduleNoTypeRetryOrStop(window, state, curRoiHash, expanded)
            }
        } catch (t: Throwable) {
            AppLog.logE("OrderAssistantEngine OCR 处理异常 pkg=${entry.packageName}", t)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private enum class BottomCaptureDecision { NORMAL, EXPANDED, SKIP }

    /**
     * 底部截图前的重试判定（参考 CarPhoneExtention `OpenGLRunner.requestCapture`）：
     * - 没有 type=-1 记录：普通截图；
     * - 画面与上一次 type=-1 时一致、还没放大过：本次用放大后的截图；
     * - 已经放大过且画面没变：不再截图 OCR，直接等 roiHash 变化；
     * - 画面已经变化：清空 errorRioHash，按普通截图重新开始。
     *
     * 比较使用 [OrderWindowState.lastRoiHash]（GL 每帧 hash 变化时更新，OCR 截图后也会更新），
     * 不再额外调用一次 GL 采样，避免两次采样值不一致导致一直判定为“画面已变化”而反复重试。
     */
    private fun decideBottomCapture(
        window: OrderAssistantWindow,
        state: OrderWindowState
    ): BottomCaptureDecision {
        var errorHash = -1f
        var lastHash = -1f
        val decision = synchronized(state) {
            errorHash = state.lastOcrErrorRioHash
            lastHash = state.lastRoiHash
            when {
                errorHash < 0f -> BottomCaptureDecision.NORMAL

                lastHash < 0f ||
                        abs(lastHash - errorHash) > 0F -> {
                    // 画面已经变化：开始新的识别周期
                    state.lastOcrErrorRioHash = -1f
                    state.ocrErrorExpanded = false
                    BottomCaptureDecision.NORMAL
                }

                state.ocrErrorExpanded -> BottomCaptureDecision.SKIP

                else -> {
                    state.ocrErrorExpanded = true
                    BottomCaptureDecision.EXPANDED
                }
            }
        }
        if (decision != BottomCaptureDecision.NORMAL) {
            AppLog.logI(
                "OrderAssistantEngine 底部重试判定 pkg=${window.orderPackageName} " +
                        "decision=$decision errorHash=$errorHash lastRoiHash=$lastHash"
            )
        }
        return decision
    }

    /**
     * 底部识别没有 type（type=-1）后的处理（参考 CarPhoneExtention `checkAndCaptureOrderPageInfo`
     * 的 type==-1 分支）：
     * - 记录 errorRioHash，并通过 [enqueueOcrEvent] 延迟 [OCR_RETRY_DELAY_MS] 重新截图识别；
     * - 连续两次 errorRioHash 相同（画面没有变化）时，下一次截图会放大区域（见 [decideBottomCapture]）；
     * - 放大后仍然 type=-1：不再触发延迟 OCR，确认当前就是 type=-1，等下一次 roiHash 变化再识别。
     */
    private fun scheduleNoTypeRetryOrStop(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        errorHash: Float,
        wasExpanded: Boolean
    ) {
        val stop = synchronized(state) {
            val previous = state.lastOcrErrorRioHash
            val samePicture = previous >= 0f &&
                    abs(errorHash - previous) <= 0F
            if (wasExpanded && samePicture) {
                // 已经用放大截图重试过，画面仍然没有变化：确认 type=-1，不再延迟 OCR。
                true
            } else {
                if (previous < 0f || samePicture) {
                    state.lastOcrErrorRioHash = errorHash
                }
                // 没有放大过的失败：下一次截图用放大区域；
                // 画面已经变化：保留上一次 errorHash，下一次判定会因 hash 不同自动重置。
                state.ocrErrorExpanded = false
                false
            }
        }
        if (stop) {
            settleNoType(window, state, errorHash)
            return
        }
        AppLog.logI(
            "OrderAssistantEngine type=-1 记录 errorRioHash，延迟重新截图识别 " +
                    "pkg=${window.orderPackageName} errorHash=$errorHash " +
                    "expanded=$wasExpanded delayMs=$OCR_RETRY_DELAY_MS"
        )
        enqueueOcrEvent(window, state, OrderTypes.FROM_BOTTOM, delayMs = OCR_RETRY_DELAY_MS)
    }

    /** 重新识别到订单类型后清空 type=-1 的重试状态。 */
    private fun clearOcrErrorState(state: OrderWindowState) {
        synchronized(state) {
            state.lastOcrErrorRioHash = -1f
            state.ocrErrorExpanded = false
        }
    }

    /** 两次识别都没有 type 且画面未变化：确认当前状态就是 type=-1，并停在该 hash 上等待变化。 */
    private fun settleNoType(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        roiHash: Float
    ) {
        val now = System.currentTimeMillis()
        val typeChanged = synchronized(state) {
            val previous = state.type
            state.type = OrderTypes.TYPE_NONE
            state.fromType = OrderTypes.FROM_BOTTOM
            state.mainText = ""
            state.mainRect = Rect()
            state.captureAt = now
            state.lastRoiHash = roiHash
            state.lastOcrAt = now
            state.lastScanAt = now
            state.lastOcrErrorRioHash = roiHash
            state.ocrErrorExpanded = true
            previous != OrderTypes.TYPE_NONE
        }
        AppLog.logI(
            "OrderAssistantEngine 放大重试仍未识别到 type，确认当前 type=-1，等待 roiHash 变化 " +
                    "pkg=${window.orderPackageName} hash=$roiHash"
        )
        if (typeChanged) {
            resultManager.updateStatusBar(window, state)
        }
    }

    /** 把裁剪位图上的 OCR 坐标映射回整帧像素空间。 */
    private fun mapGroupsToFrame(
        groups: List<OrderTextGroup>,
        frame: OcrFrame,
        width: Int,
        height: Int
    ): List<OrderTextGroup> {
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
        return offsetGroups(groups, regionLeft, regionTop, scaleX, scaleY)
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
