package com.sven.cardesk.orderassistant

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.OrderAssistantNewOrderWarnEvent
import com.sven.cardesk.utils.ToastUtils
import org.greenrobot.eventbus.EventBus
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max

/**
 * 引擎与结果管理器之间的宿主环境。
 *
 * [OrderResultManager] 只负责“识别结果如何处理 / 如何自动收车出车”，
 * 窗口列表、OCR 入队等仍由 [OrderAssistantEngine] 提供。
 */
internal interface OrderAssistantHost {

    val assistantContext: Context?
    val assistantPreferences: DesktopPreferences?

    fun isAssistantActive(): Boolean

    fun allWindows(): List<OrderAssistantWindow>

    fun driverWindows(): List<OrderAssistantWindow>

    fun stateOf(window: OrderAssistantWindow): OrderWindowState?

    fun isDisabled(window: OrderAssistantWindow): Boolean

    fun enqueueOcrEvent(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        fromType: Int,
        delayMs: Long = 0L,
        changeDriven: Boolean = false,
        phoneDigits: String? = null
    )
}

/**
 * 识别结果处理与订单自动化管理器。
 *
 * 负责：
 * - 按 OCR 类型分发识别结果（二次确认 / 底部状态）；
 * - 维护订单状态迁移（行程开始、行程结束、二次确认点击）；
 * - 自动收车 / 自动出车：行程开始时暂停其它平台听单，行程结束时恢复；
 * - 状态条刷新、提示、TTS 以及新订单提醒。
 *
 * 参考 CarPhoneExtention 的 `RemoteRobotOrderHelper.dealWithMyRobotOrderBean` 与
 * `stopAllWindowToListeningOrder` / `startAllWindowToListeningOrder`。
 */
internal class OrderResultManager(
    private val host: OrderAssistantHost,
    private val roiHashManager: OrderRoiHashManager
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeTripPackage = AtomicReference<String?>(null)

    private var lastStopAllAt = 0L
    private var lastStartAllAt = 0L
    private var lastNewOrderTtsAt = 0L
    private var lastAutoConfirmAt = 0L

    /** 当前正在行程中的窗口（媒体键确认、语音输入使用）。 */
    fun activeTripWindow(): OrderAssistantWindow? {
        val packageName = activeTripPackage.get() ?: return null
        return host.allWindows().firstOrNull { it.orderPackageName == packageName }
    }

    /** 窗口被移除或切换应用时调用，避免行程引用指向已失效的窗口。 */
    fun onWindowRemoved(packageName: String) {
        activeTripPackage.compareAndSet(packageName, null)
    }

    /**
     * 窗口尺寸变化后重置该窗口的订单状态。
     *
     * 行程引用 [activeTripPackage] 故意保留：如果尺寸变化发生在行程中，重新识别后
     * 仍能按 START / LISTENING 结果继续原有流程（含行程结束恢复其它平台）。
     */
    fun onWindowSizeChanged(window: OrderAssistantWindow, state: OrderWindowState) {
        AppLog.logI(
            "OrderResultManager 窗口尺寸变化，重置订单状态 pkg=${window.orderPackageName}"
        )
        synchronized(state) {
            state.type = OrderTypes.TYPE_NONE
            state.fromType = OrderTypes.FROM_BOTTOM
            state.mainText = ""
            state.mainRect = Rect()
            state.captureAt = 0L
            state.lastTypeChangeAt = 0L
            state.expectClickType = OrderTypes.TYPE_NONE
            state.expectClicked = false
            state.pendingEndType = OrderTypes.TYPE_NONE
            state.pendingEndAt = 0L
            state.welcomePending = false
            state.numericKeypadCache = emptyMap()
            state.numericKeypadFront = null
            state.lastAutoClickKey = ""
            state.lastAutoClickAt = 0L
        }
        updateStatusBar(window, state)
    }

    /** 助手停止 / 关闭时清理内部状态。 */
    fun reset() {
        activeTripPackage.set(null)
        lastStopAllAt = 0L
        lastStartAllAt = 0L
        lastNewOrderTtsAt = 0L
        lastAutoConfirmAt = 0L
    }

    /** 与 MyRobotOrderBean.isCaptureTimeOk() 一致的期望类型；超时后自动清除。 */
    fun activeExpect(state: OrderWindowState): Int {
        val expect = state.expectClickType
        if (expect == OrderTypes.TYPE_NONE) return OrderTypes.TYPE_NONE
        if (System.currentTimeMillis() - state.expectAt > EXPECT_TIMEOUT_MS) {
            state.expectClickType = OrderTypes.TYPE_NONE
            state.expectClicked = false
            return OrderTypes.TYPE_NONE
        }
        return expect
    }

    /**
     * 参考 PhoneRobotOrderHelper.dealWithOcrText：按 fromType 分成三条处理路径。
     * - 二次确认：按期望类型查找确认按钮并点击；
     * - 恢复听单：整页查找继续接单按钮；
     * - 底部 / 整页：走底部行程状态规则。
     *
     * @return true 表示本次输入已被规则处理（调用方无需再走 OCR）；
     *         false 表示没有命中规则，需要 OCR 兜底。
     */
    fun dealWithOcrText(
        entry: OcrEventEntry,
        window: OrderAssistantWindow,
        state: OrderWindowState,
        groups: List<OrderTextGroup>,
        hashResult: OrderOcrHelper.RoiHashResult,
        ocrRect: RectF,
        width: Int,
        height: Int
    ): Boolean {
        val isVoicePhoneTail = OrderTypes.isVoicePhoneTail(entry.fromType)
        if (groups.isEmpty() && !isVoicePhoneTail) return false
        val packageName = window.orderPackageName ?: return false
        val recheckKeepType = synchronized(state) { state.type }
        AppLog.logI(
            "OrderAssistantEngine dealWithOcrText pkg=$packageName " +
                    "fromType=${entry.fromType} groups=${groups.size}"
        )
        return when {
            isVoicePhoneTail -> dealWithVoicePhoneTailOcr(
                window, state, groups, width, height, entry.phoneDigits
            )

            OrderTypes.isAgainCheck(entry.fromType) -> dealWithAgainCheckOcr(
                packageName, window, state, groups, width, height,
                entry.expectType, recheckKeepType
            )

            OrderTypes.isResumeListen(entry.fromType) -> dealWithResumeListenOcr(
                window, state, groups, width, height
            )

            else -> dealWithBottomOcr(
                packageName, window, state, groups, hashResult, ocrRect,
                width, height, entry.fromType, recheckKeepType
            )
        }
    }

    /**
     * 语音报出四位数字后，整页 OCR 定位手机尾号输入页：
     * - 找到“手机 / 尾号”提示，以及“前 / 后”两位要求；
     * - 通过 OCR 找到数字键盘每个按键的坐标；
     * - 按坐标依次点击需要输入的前两位或后两位数字。
     */
    private fun dealWithVoicePhoneTailOcr(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int,
        phoneDigits: String?
    ): Boolean {
        val digits = phoneDigits?.takeIf { it.length == 4 } ?: return false
        val prompt = if (groups.isEmpty()) {
            null
        } else {
            OrderTextRules.classifyPhoneTailPrompt(groups)
        }
        var detectedKeypad = if (groups.isEmpty()) {
            null
        } else {
            OrderTextRules.locateNumericKeypad(groups, width, height)
        }

        var usedCache = false

        if (!detectedKeypad.isNullOrEmpty()) {
            synchronized(state) {
                state.numericKeypadCache = detectedKeypad.toMap()
            }
        } else {
            detectedKeypad = state.numericKeypadCache
            usedCache = true
        }

        if (prompt != null) {
            synchronized(state) {
                state.numericKeypadFront = prompt.direction == PhoneTailDirection.FRONT
            }
        }
        val keypad = HashMap<Char, Rect>()
        detectedKeypad.let { keypad.putAll(it) }
        if (keypad.isEmpty()) {
            if (prompt == null) {
                AppLog.logW(
                    "OrderAssistantEngine 语音尾号：未识别到手机号提示页且没有键盘缓存 " +
                            "pkg=${window.orderPackageName}"
                )
                window.showOrderAssistantTip("接单助手 · 未识别到手机尾号输入页", true)
            } else {
                AppLog.logW(
                    "OrderAssistantEngine 语音尾号：未识别到数字键盘且没有缓存 " +
                            "pkg=${window.orderPackageName}"
                )
                window.showOrderAssistantTip("接单助手 · 未识别到数字键盘", true)
            }
            return true
        }
        val front = when {
            prompt != null -> prompt.direction == PhoneTailDirection.FRONT
            else -> state.numericKeypadFront ?: false
        }
        val target = if (front) digits.take(2) else digits.takeLast(2)
        val keyRects = target.map { digit ->
            keypad[digit] ?: run {
                AppLog.logW("OrderAssistantEngine 语音尾号：数字键盘缺少按键 $digit")
                window.showOrderAssistantTip("接单助手 · 数字键盘缺少按键 $digit", true)
                return true
            }
        }
        synchronized(state) { state.welcomePending = true }
        AppLog.logI(
            "OrderAssistantEngine 语音尾号命中 pkg=${window.orderPackageName} " +
                    "prompt=${prompt?.text} front=$front " +
                    "digits=$digits target=$target usedCache=$usedCache " +
                    "detected=$detectedKeypad keys=$keypad"
        )
        val label = if (front) "前" else "后"
        window.showOrderAssistantTip("接单助手 · 正在输入${label}两位尾号 $target", true)
        keyRects.forEachIndexed { index, rect ->
            mainHandler.postDelayed({
                if (!host.isAssistantActive()) return@postDelayed
                if (host.stateOf(window) !== state) return@postDelayed
                val widthPx = window.orderWidth.toFloat().coerceAtLeast(1f)
                val heightPx = window.orderHeight.toFloat().coerceAtLeast(1f)
                val x = rect.centerX().toFloat().coerceIn(1f, widthPx - 1f)
                val y = rect.centerY().toFloat().coerceIn(1f, heightPx - 1f)
                window.orderTap(x, y)
                AppLog.logI(
                    "OrderAssistantEngine 点击尾号按键 digit=${target[index]} x=$x y=$y"
                )
                if (index == keyRects.lastIndex) {
                    window.showOrderAssistantTip("接单助手 · 已输入尾号 $target", false)
                }
            }, 150L + index * VOICE_PHONE_KEY_DELAY_MS)
        }
        return true
    }

    private fun dealWithAgainCheckOcr(
        packageName: String,
        window: OrderAssistantWindow,
        state: OrderWindowState,
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int,
        expectClickType: Int,
        recheckKeepType: Int
    ): Boolean {
        val expect = if (expectClickType != OrderTypes.TYPE_NONE) {
            expectClickType
        } else {
            synchronized(state) { activeExpect(state) }
        }
        if (expect == OrderTypes.TYPE_NONE) return false
        val result =
            OrderTextRules.classifyAgain(packageName, groups, width, height, expect) ?: return false
        // OCR 期间状态可能已经变化，本次结果作废。
        if (synchronized(state) { state.type } != recheckKeepType) return false
        AppLog.logI(
            "OrderAssistant OCR checkAgain pkg=$packageName expect=$expect " +
                    "type=${result.type} textLength=${result.text.length}"
        )
        handleClassification(window, state, result)
        return true
    }

    /**
     * 语音结束行程后的兜底：整页 OCR 查找“继续接单 / 继续听单 / 继续出车”等按钮并点击。
     */
    private fun dealWithResumeListenOcr(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int
    ): Boolean {
        val result = OrderTextRules.classifyResumeListen(groups, width, height) ?: return false
        AppLog.logI(
            "OrderAssistant OCR resumeListen pkg=${window.orderPackageName} " +
                    "text=${result.text} rect=${result.rect}"
        )
        window.showOrderAssistantTip("接单助手 · 正在恢复听单", true)
        clickPoint(
            window,
            state,
            result.rect,
            textOverride = result.text,
            typeOverride = OrderTypes.TYPE_NEED_START_LISTEN
        )
        return true
    }

    private fun dealWithBottomOcr(
        packageName: String,
        window: OrderAssistantWindow,
        state: OrderWindowState,
        groups: List<OrderTextGroup>,
        hashResult: OrderOcrHelper.RoiHashResult,
        ocrRect: RectF,
        width: Int,
        height: Int,
        fromType: Int,
        recheckKeepType: Int
    ): Boolean {
        val expect = synchronized(state) { activeExpect(state) }
        val result = OrderTextRules.classify(
            packageName,
            groups,
            width,
            height,
            width,
            height,
            expect,
            fromType,
        )
        // OCR 执行期间，缓存状态迁移（或无障碍更新）可能已改变状态；
        // 这种情况下本次 OCR 结果已经过期。
        if (synchronized(state) { state.type } != recheckKeepType) {
            return false
        }
        if (result == null) {
            // 特别处理滴滴约车是新订单弹窗的样式，可以在底部状态变化之前；快速收车
            return maybeHandleDidiIncomingOrder(
                window,
                state,
                groups.joinToString("") { it.text },
                hashResult
            )
        }
        AppLog.logI(
            "OrderAssistant OCR pkg=$packageName " +
                    "hash=${hashResult.hash} type=${result.type} " +
                    "textLength=${result.text.length} from=${result.fromType}"
        )
        if (OrderTypes.isCaptureBottom(result.fromType) ||
            OrderTypes.isCaptureBottomRioHash(result.fromType)
        ) {
            // 先校准 ROI 区域，再学习 hash 缓存。
            roiHashManager.calibrateHashRoi(window, state, result, height)
            roiHashManager.updateRoiHashCache(
                window,
                state,
                result,
                hashResult,
                width,
                height,
                ocrRect
            )
            if (OrderTypes.isCaptureBottomRioHash(result.fromType)) {
                return true
            }
        }
        handleClassification(window, state, result)
        return true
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
    ): Boolean {
        val packageName = window.orderPackageName ?: return false
        if (!packageName.startsWith(OrderTypes.PACKAGE_DIDI)) return false
        if (synchronized(state) { state.type } != OrderTypes.TYPE_LISTENING) return false
        if (activeTripPackage.get() != null) return false
        if (text.length <= 5 || text.contains("抢")) return false
        if (hashResult.left > 0.2f) return false
        if (abs(hashResult.left - hashResult.right) > 0.0001f) return false
        AppLog.logI(
            "OrderAssistant DIDI incoming popup pkg=$packageName " +
                    "left=${hashResult.left} right=${hashResult.right}"
        )
        stopOtherListeningInternal(packageName, requireActiveTrip = false)
        return true
    }

    /** 识别结果统一入口：状态迁移、点击、自动收车出车、提示与语音。 */
    fun handleClassification(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        result: OrderClassification
    ) {
        val packageName = window.orderPackageName ?: return
        var typeChanged = false
        var newOrder = false
        var tripEnded = false
        var shouldStopOthers = false
        var welcomeText: String? = null

        synchronized(state) {
            val now = System.currentTimeMillis()

            // 用来判断是否需要二次点击确认；
            if (result.fromType == OrderTypes.TYPE_CHECK_AGAIN) {
                clickPoint(
                    window,
                    state,
                    result.rect,
                    textOverride = result.text,
                    typeOverride = result.type
                )
                state.expectClickType = OrderTypes.TYPE_NONE
                state.expectClicked = false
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

//            val expectClickType = activeExpect(state)
//            val actionableExpectation = expectClickType == OrderTypes.TYPE_LISTENING ||
//                    expectClickType == OrderTypes.TYPE_NEED_START_LISTEN
//            if (actionableExpectation && result.type == expectClickType) {
//                val shouldClick = !state.expectClicked && (
//                        previousType == expectClickType ||
//                                previousType == OrderTypes.TYPE_NONE
//                        )
//                if (shouldClick) {
//                    clickPoint(window, state, result.rect)
//                    state.expectClicked = true
//                } else if (previousType != OrderTypes.TYPE_NONE &&
//                    previousType != expectClickType
//                ) {
//                    // 窗口已经到达期望状态。
//                    state.expectClickType = OrderTypes.TYPE_NONE
//                    state.expectClicked = false
//                }
//            }

            typeChanged = result.type != previousType

            AppLog.logI(
                "OrderAssistant $packageName -> ${result.type} " +
                        "textLength=${result.text.length} rect=${result.rect}"
            )
            state.lastTypeChangeAt = now
            state.type = result.type
            state.fromType = result.fromType
            state.mainText = result.text
            state.mainRect = Rect(result.rect)
            state.captureAt = now

            when (result.type) {
                OrderTypes.TYPE_START_NEW_ORDER,
                OrderTypes.TYPE_ARRIVE_END -> {
                    state.pendingEndType = OrderTypes.TYPE_NONE
                    state.pendingEndAt = 0L
                    val previousActive = activeTripPackage.get()
                    activeTripPackage.set(packageName)
                    if (previousActive != packageName) {
                        if (previousActive == null) {
                            newOrder = true
                            shouldStopOthers = true
                        }
                        if (state.welcomePending) {
                            state.welcomePending = false
                            welcomeText = host.assistantPreferences?.orderAssistantWelcomeText
                        }
                    } else if (state.welcomePending) {
                        state.welcomePending = false
                        welcomeText = host.assistantPreferences?.orderAssistantWelcomeText
                    }
                }

                OrderTypes.TYPE_LISTENING,
                OrderTypes.TYPE_NEED_START_LISTEN -> {
                    state.welcomePending = false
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

        if (typeChanged) {
            updateStatusBar(window, state)
        }

        if (newOrder) {
            AppLog.logI("OrderAssistantEngine 检测到新订单 pkg=$packageName，暂停其他平台听单")
            window.showOrderAssistantTip("接单助手 · 新订单，暂停其他平台听单", true)
            playNewOrderTtsIfNeeded(window)
        }

        if (!welcomeText.isNullOrBlank()) {
            mainHandler.postDelayed({
                if (!host.isAssistantActive()) return@postDelayed
                MyMediaTTSHelper.play(
                    MyMediaTTSHelper.TYPE_ARRIVE_START_POS,
                    welcomeText
                )
            }, 25_000L)
        }

        if (tripEnded) {
            MyMediaTTSHelper.stopNewOrderAlarm()
            AppLog.logI("OrderAssistantEngine 行程结束确认 pkg=$packageName，恢复其他平台听单")
            window.showOrderAssistantTip("接单助手 · 行程结束，恢复其他平台听单", false)
            startOtherListening(packageName)
        }

        if (shouldStopOthers) {
            AppLog.logI("OrderAssistantEngine 新订单来了 pkg=$packageName，关闭其他平台听单")
            stopOtherListening(packageName)
        }
    }

    fun updateStatusBar(window: OrderAssistantWindow, state: OrderWindowState) {
        val packageName = window.orderPackageName ?: return
        if (!OrderTypes.isDriverApp(packageName)) {
            window.showOrderAssistantStatus(OrderTypes.TYPE_NONE, disabled = false, enabled = false)
            return
        }
        window.showOrderAssistantStatus(
            state.type,
            host.isDisabled(window),
            host.isAssistantActive()
        )
    }

    /**
     * 语音快捷指令：点击指定状态窗口的主按钮。
     *
     * 停止听单 / 开始听单 / 结束行程等动作复用自动化的 [clickPoint]，
     * 保证滑动按钮、二次确认与后续 OCR 校验行为一致。
     *
     * @return 发起点击的窗口数量。
     */
    fun clickMainButtonForTypes(types: Set<Int>): Int {
        if (!host.isAssistantActive()) return 0
        var count = 0
        for (window in host.driverWindows()) {
            if (host.isDisabled(window)) continue
            val state = host.stateOf(window) ?: continue
            val type = synchronized(state) { state.type }
            if (type !in types) continue
            val rect = synchronized(state) { Rect(state.mainRect) }
            if (rect.width() <= 0 || rect.height() <= 0) continue
            clickPoint(window, state, rect, typeOverride = type)
            count++
        }
        AppLog.logI("OrderAssistant 语音快捷动作 types=$types count=$count")
        return count
    }

    /** 语音“完成 / 结束行程”：点击底部按钮，并在未回到听单时整页 OCR 恢复听单。 */
    fun endTripAndResumeListening(): Int {
        if (!host.isAssistantActive()) return 0
        var count = 0
        for (window in host.driverWindows()) {
            if (host.isDisabled(window)) continue
            val state = host.stateOf(window) ?: continue
            val type = synchronized(state) { state.type }
            if (type != OrderTypes.TYPE_START_NEW_ORDER &&
                type != OrderTypes.TYPE_ARRIVE_END
            ) {
                continue
            }
            val rect = synchronized(state) { Rect(state.mainRect) }
            if (rect.width() <= 0 || rect.height() <= 0) continue
            clickPoint(window, state, rect, typeOverride = type)
            scheduleResumeListening(window, state)
            count++
        }
        AppLog.logI("OrderAssistant 语音结束行程 count=$count")
        return count
    }

    /**
     * 结束行程后分几次检查窗口是否已经回到听单状态；
     * 没有回到时整页 OCR 查找“继续接单 / 继续听单 / 继续出车”等按钮。
     */
    private fun scheduleResumeListening(
        window: OrderAssistantWindow,
        state: OrderWindowState
    ) {
        for (delay in RESUME_LISTEN_DELAYS_MS) {
            mainHandler.postDelayed({
                if (!host.isAssistantActive()) return@postDelayed
                if (host.stateOf(window) !== state) return@postDelayed
                if (host.isDisabled(window)) return@postDelayed
                if (synchronized(state) { state.type } == OrderTypes.TYPE_LISTENING) {
                    return@postDelayed
                }
                AppLog.logI(
                    "OrderAssistant 行程未回到听单，整页 OCR 恢复听单 " +
                            "pkg=${window.orderPackageName} delay=$delay"
                )
                host.enqueueOcrEvent(window, state, OrderTypes.FROM_RESUME_LISTEN)
            }, delay)
        }
    }

    /** 媒体键双击确认当前订单。 */
    fun autoConfirmCurrentOrder() {
        if (!host.isAssistantActive()) return
        val now = System.currentTimeMillis()
        if (now - lastAutoConfirmAt < AUTO_CONFIRM_COOLDOWN_MS) return
        lastAutoConfirmAt = now
        val window = activeTripWindow()
        if (window == null) {
            host.assistantContext?.let { ToastUtils.show(it, "当前没有可确认的订单") }
            return
        }
        val state = host.stateOf(window) ?: return
        MyMediaTTSHelper.stopNewOrderAlarm()
        val type = synchronized(state) { state.type }
        if (type != OrderTypes.TYPE_START_NEW_ORDER &&
            type != OrderTypes.TYPE_ARRIVE_END
        ) {
            AppLog.logW("OrderAssistantEngine 媒体键确认失败，当前状态不可确认 type=$type")
            host.enqueueOcrEvent(window, state, OrderTypes.FROM_WHOLE_PAGE)
            host.assistantContext?.let { ToastUtils.show(it, "订单状态识别中，请稍后重试") }
            return
        }
        val rect = synchronized(state) { Rect(state.mainRect) }
        if (rect.width() <= 0 || rect.height() <= 0) {
            host.assistantContext?.let { ToastUtils.show(it, "订单位置尚未识别，请稍后重试") }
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
        host.enqueueOcrEvent(window, state, OrderTypes.FROM_BOTTOM, delayMs = 1_200L)
    }

    // ---------------------------------------------------------------- 自动管理平台

    private fun scheduleEndConfirm(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        expectedType: Int,
        delayMs: Long
    ) {
        mainHandler.postDelayed({
            if (!host.isAssistantActive()) return@postDelayed
            val stillPending = synchronized(state) {
                state.pendingEndType == expectedType &&
                        System.currentTimeMillis() - state.pendingEndAt >= delayMs
            }
            if (!stillPending) return@postDelayed
            // 约 0.7s 后再次识别底部状态，确认行程确实结束，避免瞬时误识别。
            host.enqueueOcrEvent(window, state, OrderTypes.FROM_BOTTOM)
        }, delayMs)
    }


    // 自动强制其他窗口收车
    private fun stopOtherListening(activePackage: String) {
        stopOtherListeningInternal(activePackage, requireActiveTrip = true)
    }


    // 自动强制其他窗口收车
    private fun stopOtherListeningInternal(
        sourcePackage: String,
        requireActiveTrip: Boolean
    ) {
        if (host.assistantPreferences?.orderAssistantAutoManage != true) return
        if (requireActiveTrip && activeTripPackage.get() != sourcePackage) return
        val now = System.currentTimeMillis()
        if (now - lastStopAllAt < MANAGE_COOLDOWN_MS) return
        lastStopAllAt = now
        val others = host.driverWindows()
            .filter { it.orderPackageName != sourcePackage }
            .filter { !host.isDisabled(it) }
        for (window in others) {
            val state = host.stateOf(window) ?: continue
            synchronized(state) {
                if (state.type == OrderTypes.TYPE_LISTENING) {
                    clickPoint(window, state, state.mainRect)
                }
            }
        }
        AppLog.logI("OrderAssistant stop other listening count=${others.size}")
        scheduleManageRetries(sourcePackage, OrderTypes.TYPE_LISTENING, stop = true)
    }

    private fun startOtherListening(endedPackage: String) {
        if (host.assistantPreferences?.orderAssistantAutoManage != true) return
        if (activeTripPackage.get() != null) return
        val now = System.currentTimeMillis()
        if (now - lastStartAllAt < MANAGE_COOLDOWN_MS) return
        lastStartAllAt = now
        val others = host.driverWindows()
            .filter { it.orderPackageName != endedPackage }
            .filter { !host.isDisabled(it) }
        for (window in others) {
            val state = host.stateOf(window) ?: continue
            synchronized(state) {
                if (state.type == OrderTypes.TYPE_NEED_START_LISTEN) {
                    clickPoint(window, state, state.mainRect)
                }
            }
        }
        AppLog.logI("OrderAssistant start other listening count=${others.size}")
        scheduleManageRetries(endedPackage, OrderTypes.TYPE_NEED_START_LISTEN, stop = false)
    }

    private fun requestManageExpectation(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        expectClickType: Int,
        fromType: Int = OrderTypes.FROM_CHECK_AGAIN,
    ) {
        AppLog.logI("OrderAssistant requestManageExpectation expectClickType=$expectClickType")
        synchronized(state) {
            state.expectClickType = expectClickType
            state.expectAt = System.currentTimeMillis()
        }
        // 期望类型是听单/出车时，入队的事件会自动升级为二次确认（整页识别）。
        host.enqueueOcrEvent(window, state, fromType)
    }

    private fun scheduleManageRetries(packageName: String, expectType: Int, stop: Boolean) {
        // RemoteRobotOrderHelper.stopAllWindowToListeningOrder 会在 1s/2.5s 时发起复检，
        // 并在 5s 时做最终检查；startAllWindowToListeningOrder 在 2.5s 复检、5s 检查。
        val recheckDelays = if (stop) longArrayOf(1_000L, 2_500L) else longArrayOf(2_500L)
        for (delay in recheckDelays) {
            mainHandler.postDelayed({
                if (!host.isAssistantActive()) return@postDelayed
                checkAndChangeAgainOrderStatus(packageName, stop)
            }, delay)
        }
        mainHandler.postDelayed({
            if (!host.isAssistantActive()) return@postDelayed
            checkManageResult(packageName, expectType, stop)
        }, 5_000L)
    }

    // 与 RemoteRobotOrderHelper.checkAndChangeAgainOrderStatus 保持一致。
    private fun checkAndChangeAgainOrderStatus(sourcePackage: String, stop: Boolean) {
        val others = host.driverWindows()
            .filter { it.orderPackageName != sourcePackage }
            .filter { !host.isDisabled(it) }
        for (window in others) {
            val state = host.stateOf(window) ?: continue
            val type = synchronized(state) { state.type }
            if (stop) {
                // 部分 App 会弹出二次确认弹窗；任何尚未收车的窗口都需要
                // CHECK_AGAIN 截帧并点击。
                if (type != OrderTypes.TYPE_NEED_START_LISTEN) {
                    // 目标是变成收车，当前状态不是收车，当前再去截图OCR，如果发现还是出车状态，自动再次点击收车；
                    AppLog.logI("OrderAssistant checkAndChangeAgainOrderStatus to stop order sourcePackage=$sourcePackage;")
                    requestManageExpectation(window, state, OrderTypes.TYPE_LISTENING)
                }
            } else {
                // 原实现只在“开始听单”方向对神州出行做复检。
                val pkg = window.orderPackageName ?: continue
                if (pkg.startsWith(OrderTypes.PACKAGE_UCAR) &&
                    type == OrderTypes.TYPE_NEED_START_LISTEN
                ) {
                    AppLog.logI("OrderAssistant checkAndChangeAgainOrderStatus to start order sourcePackage=$sourcePackage;")
                    requestManageExpectation(window, state, OrderTypes.TYPE_NEED_START_LISTEN)
                }
            }
        }
    }

    private fun checkManageResult(packageName: String, expectType: Int, stop: Boolean) {
        val others = host.driverWindows()
            .filter { it.orderPackageName != packageName }
            .filter { !host.isDisabled(it) }
        var failed = false
        for (window in others) {
            val state = host.stateOf(window) ?: continue
            val type = synchronized(state) { state.type }
            if (stop && type == OrderTypes.TYPE_LISTENING) failed = true
            if (!stop && type == OrderTypes.TYPE_NEED_START_LISTEN) failed = true
        }
        if (!failed) return
        val context = host.assistantContext ?: return
        val message = if (stop) {
            "自动收车失败，请前往手动收车"
        } else {
            "自动出车失败，请前往手动出车"
        }
        ToastUtils.show(context, message)
        MyMediaTTSHelper.play(
            if (stop) {
                MyMediaTTSHelper.TYPE_OFFLINE_ERROR
            } else {
                MyMediaTTSHelper.TYPE_ONLINE_ERROR
            }
        )
        AppLog.logI("OrderAssistant manage failed expect=$expectType stop=$stop")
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

        AppLog.logI(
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
        host.enqueueOcrEvent(window, state, OrderTypes.FROM_BOTTOM, delayMs = 500L)
    }

    private fun playNewOrderTtsIfNeeded(window: OrderAssistantWindow) {
        val now = System.currentTimeMillis()
        if (now - lastNewOrderTtsAt < NEW_ORDER_TTS_COOLDOWN_MS) return
        lastNewOrderTtsAt = now
        EventBus.getDefault().post(OrderAssistantNewOrderWarnEvent(2))
    }

    private companion object {
        // AutoClickHelper.mainTextClickTimeMap 会按（包名 + mainTextStr）在 1000ms 内去重。
        private const val AUTO_CLICK_COOLDOWN_MS = 1_000L
        private const val MANAGE_COOLDOWN_MS = 10_000L
        private const val EXPECT_TIMEOUT_MS = 3_000L
        private const val NEW_ORDER_TTS_COOLDOWN_MS = 10_000L
        private const val AUTO_CONFIRM_COOLDOWN_MS = 2_000L

        // 与 MyRobotOrderBean.isCaptureTimeOk() 一致：超过 3s 的识别结果不再可操作。
        private const val STALE_CLICK_INTERVAL_MS = 3_000L
        private const val END_CONFIRM_DELAY_MS = 1000L

        /** 语音尾号输入时，两次按键之间的间隔。 */
        private const val VOICE_PHONE_KEY_DELAY_MS = 350L

        /** 语音结束行程后检查“继续接单 / 继续听单”按钮的时间点。 */
        val RESUME_LISTEN_DELAYS_MS = longArrayOf(1_200L, 2_600L, 4_200L, 6_000L)
    }
}
