package com.sven.cardesk.orderassistant

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.SparseArray
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.widget.WindowImeInputOverlay

/**
 * 接单助手与语音“键盘输入”共用的无障碍服务。
 *
 * OCR 仍是接单识别的兜底手段和事实来源，因为部分司机 App 的底部控件不会出现在无障碍树中。
 * 当节点可用时，它们能提供精确的文本和边界，使二次确认与行程状态识别可以立即完成，并省去
 * 一次 OCR；语音快捷指令“键盘输入”也通过这里的可编辑节点把中文文本写入目标输入框。
 */
@SuppressLint("AccessibilityPolicy")
class OrderAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    /** 用户最后一次聚焦 / 切换窗口所在的显示，用于语音键盘输入选中正确窗口。 */
    @Volatile
    private var lastActiveDisplayId = -1

    /** 悬浮输入条触发检查的节流时间，避免光标 / 文本事件高频弹出。 */
    private var lastImeOverlayCheckAt = 0L

    /** FALLBACK IME 检测的节流时间。 */
    private var lastFallbackImeCheckAt = 0L

    /** 已经因 FALLBACK 键盘弹出过输入条的 display，键盘收起前不重复弹出。 */
    private var fallbackOverlayShownForDisplay = -1

    /** 已启用输入法包名缓存（30 秒），避免每个焦点事件查询 InputMethodManager。 */
    private var imePackagesCache: Set<String> = emptySet()
    private var imePackagesCachedAt = 0L

    @Volatile
    var lastActivePackageName = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppLog.logI("OrderAccessibilityService connected")
    }

    override fun onDestroy() {
        instance = null
        AppLog.logI("OrderAccessibilityService 服务销毁，注销窗口树提供方")
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // 语音“键盘输入”需要知道用户最后交互的是哪个显示器：多个虚拟屏同时
        // 保留输入焦点时，仅按 IME / layer 排序会把文字写进之前用过的窗口。
        trackLastActiveDisplay(event)
        // adb shell 非 root 时虚拟屏不是 trusted，系统键盘不会进入窗口；
        // 输入框获得焦点后弹出主屏悬浮输入条（CarPhoneExtention 同款兜底）。
        maybeShowWindowImeOverlay(event)
        // 系统把键盘回退到主屏（FALLBACK_DISPLAY）时，同样切换成悬浮输入条。
        maybeShowOverlayForFallbackIme(event)
    }

    private fun trackLastActiveDisplay(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> Unit

            else -> return
        }
        // 系统 UI / 桌面自身在主屏上的焦点变化不代表用户切换了目标窗口。
        // 不过滤时，输入法切换、音量条等事件会把 lastActiveDisplayId 改成 0，
        // 导致语音键盘输入把文本写进主屏。
        val packageName = event.packageName?.toString().orEmpty()
        if (packageName == "com.android.systemui" ||
            packageName == "com.sven.cardesk" ||
            packageName == "android"
        ) {
            return
        }
        // 输入法窗口的事件不能改写 lastActiveDisplayId：FALLBACK 模式下键盘
        // 出现在主屏（displayId=0），会把用户真正操作的虚拟屏覆盖掉。
        if (isImeWindowEvent(packageName)) return
        val displayId = resolveEventDisplayId(event) ?: return
        val previous = lastActiveDisplayId
        val previousPackageName = lastActivePackageName
        lastActiveDisplayId = displayId
        lastActivePackageName = event.packageName as String
        if (previous != displayId || previousPackageName != lastActivePackageName) {
            AppLog.logI(
                "OrderAccessibilityService 记录最后交互 displayId=$displayId " +
                        "pkg=$lastActivePackageName type=${event.eventType}"
            )
        }
    }

    /**
     * 判断事件是否来自输入法窗口。
     *
     * <p>输入法窗口的 packageName 一定是已启用的输入法包；这里按包名判断，
     * 避免在每个焦点事件里遍历所有 display 的窗口树（主线程开销很大）。</p>
     */
    private fun isImeWindowEvent(packageName: String): Boolean {
        if (packageName.isEmpty()) return false
        val now = SystemClock.elapsedRealtime()
        if (now - imePackagesCachedAt > 30_000L || imePackagesCache.isEmpty()) {
            imePackagesCache = runCatching {
                val imm = getSystemService(InputMethodManager::class.java)
                    ?: return@runCatching emptySet<String>()
                imm.enabledInputMethodList.map { it.packageName }.toSet()
            }.getOrDefault(emptySet())
            imePackagesCachedAt = now
        }
        return packageName in imePackagesCache
    }

    /**
     * 系统键盘已经按 FALLBACK_DISPLAY 显示在主屏、而用户最后操作的是虚拟屏时，
     * 说明输入框在虚拟屏里但键盘进不去。此时切换到主屏悬浮输入条。
     *
     * <p>trigger 条件：IME 窗口在 display 0 + lastActiveDisplayId 是 untrusted
     * 虚拟屏 + 输入条未显示。避免与 trusted 虚拟屏（键盘会进入窗口自己）冲突。</p>
     */
    private fun maybeShowOverlayForFallbackIme(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> Unit

            else -> return
        }
        val displayId = lastActiveDisplayId
        if (displayId <= 0) return
        if (WindowImeInputOverlay.isShowingFor(displayId)) return
        if (WindowImeInputOverlay.isRecentlyDismissed()) return
        if (!WindowImeInputOverlay.shouldUseOverlay(this, displayId)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastFallbackImeCheckAt < 500) return
        lastFallbackImeCheckAt = now
        val imeOnDefault = displaysWithIme()?.contains(0) == true
        if (!imeOnDefault) {
            // 键盘已经收起：允许下一次输入重新弹出。
            fallbackOverlayShownForDisplay = -1
            return
        }
        // 同一次键盘显示周期只自动弹一次；用户关闭输入条后键盘若仍显示，
        // 不再强制弹回来（重新点击输入框会走 TYPE_VIEW_FOCUSED 分支）。
        if (fallbackOverlayShownForDisplay == displayId) return
        handler.postDelayed({
            if (WindowImeInputOverlay.isShowingFor(displayId)) return@postDelayed
            if (!WindowImeInputOverlay.shouldUseOverlay(this, displayId)) return@postDelayed
            fallbackOverlayShownForDisplay = displayId
            AppLog.logI(
                "OrderAccessibilityService 系统键盘回退到主屏，切换悬浮输入条 " +
                        "displayId=$displayId pkg=$lastActivePackageName"
            )
            WindowImeInputOverlay.onEditableFocused(
                this, displayId, lastActivePackageName
            )
        }, 250L)
    }

    /**
     * 虚拟屏输入框获得焦点后，判断是否需要弹出主屏悬浮输入条。
     *
     * <p>只在 untrusted 虚拟屏上触发：root / system 创建的 trusted 虚拟屏可以正常
     * 设置 DISPLAY_IME_POLICY_LOCAL，系统输入法会直接跟随窗口。</p>
     */
    private fun maybeShowWindowImeOverlay(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> Unit

            else -> return
        }
        val packageName = event.packageName?.toString().orEmpty()
        if (packageName.isEmpty() ||
            packageName == "com.android.systemui" ||
            packageName == "com.sven.cardesk" ||
            packageName == "android"
        ) {
            return
        }
        if (lastActiveDisplayId <= 0) return
        if (WindowImeInputOverlay.isShowingFor(lastActiveDisplayId)) return
        // 输入框文本变化 / 光标移动会高频触发事件，400ms 内只检查一次。
        val now = SystemClock.uptimeMillis()
        if (now - lastImeOverlayCheckAt < 400) return
        lastImeOverlayCheckAt = now
        // trackLastActiveDisplay() 刚更新过，直接用它的结果，避免重复遍历窗口树。
        val displayId = lastActiveDisplayId
        val sourceNode = runCatching { event.source }.getOrNull()
        val sourceEditable = runCatching {
            sourceNode?.isEditable == true
        }.getOrDefault(false)
        runCatching { sourceNode?.recycle() }
        // WebView / Flutter 的焦点事件 source 可能只是容器，延迟到焦点稳定后再
        // 通过无障碍树确认；真正的普通 EditText 立即触发。
        handler.postDelayed({
            if (WindowImeInputOverlay.isShowingFor(displayId)) return@postDelayed
            if (!WindowImeInputOverlay.shouldUseOverlay(this, displayId)) return@postDelayed
            if (sourceEditable || hasFocusedEditableInput(displayId)) {
                AppLog.logI(
                    "OrderAccessibilityService 虚拟屏输入框获得焦点，弹出悬浮输入条 " +
                            "displayId=$displayId pkg=$packageName sourceEditable=$sourceEditable"
                )
                WindowImeInputOverlay.onEditableFocused(this, displayId, packageName)
            }
        }, if (sourceEditable) 0L else 150L)
    }

    /** 严格检查指定显示器的当前焦点是否落在可编辑节点上。 */
    private fun hasFocusedEditableInput(displayId: Int): Boolean {
        val windows = windowsOnAllDisplays().toWindowList(displayId)
            .filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .sortedByDescending { it.layer }
        for (window in windows) {
            val root = runCatching { window.root }.getOrNull() ?: continue
            val focused = runCatching {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }.getOrNull()
            val editable = focused != null && runCatching { focused.isEditable }.getOrDefault(false)
            runCatching { focused?.recycle() }
            runCatching { root.recycle() }
            if (editable) return true
        }
        return false
    }

    /**
     * 用户在窗口里点击后调用（虚拟屏像素坐标）。
     *
     * <p>部分 App（例如滴滴登录页）点击输入框不会发 TYPE_VIEW_FOCUSED，只靠无障碍
     * 事件会漏掉。这里在点击位置做一次严格判定：当前焦点节点可编辑且包含点击点，
     * 才弹出悬浮输入条，避免普通按钮点击误触发。</p>
     */
    fun handleWindowTapped(displayId: Int, x: Float, y: Float) {
        if (displayId <= 0) return
        handler.postDelayed({
            if (WindowImeInputOverlay.isShowingFor(displayId)) return@postDelayed
            if (!WindowImeInputOverlay.shouldUseOverlay(this, displayId)) return@postDelayed
            if (hasEditableAt(displayId, x, y)) {
                AppLog.logI(
                    "OrderAccessibilityService 点击虚拟屏输入框，弹出悬浮输入条 " +
                            "displayId=$displayId pkg=$lastActivePackageName " +
                            "x=${x.toInt()} y=${y.toInt()}"
                )
                WindowImeInputOverlay.onEditableFocused(
                    this, displayId, lastActivePackageName
                )
            }
        }, 220L)
    }

    /** 指定坐标是否落在当前获得输入焦点的可编辑节点内。 */
    private fun hasEditableAt(displayId: Int, x: Float, y: Float): Boolean {
        val windows = windowsOnAllDisplays().toWindowList(displayId)
            .filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .sortedByDescending { it.layer }
        for (window in windows) {
            val root = runCatching { window.root }.getOrNull() ?: continue
            val focused = runCatching {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }.getOrNull()
            val editable = focused != null &&
                    runCatching { focused.isEditable }.getOrDefault(false)
            if (editable) {
                val rect = Rect()
                runCatching { focused?.getBoundsInScreen(rect) }
                runCatching { focused?.recycle() }
                runCatching { root.recycle() }
                if (rect.contains(x.toInt(), y.toInt())) return true
            } else {
                runCatching { focused?.recycle() }
                runCatching { root.recycle() }
            }
        }
        return false
    }

    /**
     * 把无障碍事件映射到 displayId。
     *
     * Android 11+ 直接使用 [AccessibilityEvent.getDisplayId]；低版本按
     * windowId 在 windowsOnAllDisplays() 中反查，最后按包名回退到顶层窗口。
     */
    private fun resolveEventDisplayId(event: AccessibilityEvent): Int? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { event.displayId }.getOrNull()?.let { displayId ->
                if (displayId >= 0) return displayId
            }
        }
        val windowId = event.windowId
        val windows = windowsOnAllDisplays()
        if (windowId >= 0) {
            for (index in 0 until windows.size()) {
                val displayId = windows.keyAt(index)
                val matched = windows.valueAt(index).orEmpty().any { it.id == windowId }
                if (matched) return displayId
            }
        }
        val packageName = event.packageName?.toString() ?: return null
        var bestDisplayId: Int? = null
        var bestLayer = Int.MIN_VALUE
        for (index in 0 until windows.size()) {
            val displayId = windows.keyAt(index)
            for (window in windows.valueAt(index).orEmpty()) {
                val root = runCatching { window.root }.getOrNull() ?: continue
                val matches = root.packageName?.toString() == packageName
                runCatching { root.recycle() }
                if (matches && window.layer > bestLayer) {
                    bestLayer = window.layer
                    bestDisplayId = displayId
                }
            }
        }
        return bestDisplayId
    }

    /**
     * 读取指定 App 当前最上层窗口的文字节点，返回与 OCR 相同的分组结构。
     *
     * 无障碍节点的 `getBoundsInScreen` 使用显示器像素坐标；虚拟屏分辨率与宿主窗口一致，
     * 因此这些 Rect 可以直接交给 OrderResultManager（和 OCR 映射后的坐标空间相同）。
     *
     * @param displayId 目标虚拟屏；< 0 表示在所有显示器中查找。
     */
    fun scanPackage(packageName: String, displayId: Int = -1): List<OrderTextGroup>? {
        return try {
            // 只关心该 App 最上层的窗口。把确认弹窗和底层页面混在一起会产生互相矛盾的边界。
            val targetWindow = findTopWindow(packageName, displayId) ?: return null
            val root = targetWindow.root ?: return null
            val nodes = ArrayList<NodeEntry>()
            collect(root, nodes, 0)
            if (nodes.isEmpty()) return null
            return mergeNodes(nodes).takeIf { it.isNotEmpty() }
        } catch (t: Throwable) {
            AppLog.logI("OrderAccessibilityService scanPackage error: $t")
            null
        }
    }

    /**
     * 语音快捷指令“键盘输入”的目标显示器。
     *
     * 只读取窗口 / 输入法状态来定位用户当前操作的虚拟屏，不读取也不写入输入框
     * 内容；文本实际由 MySuperServer 的 shell 进程执行 adb `input` 命令完成。
     *
     * 查找顺序：
     * 1. 用户最后聚焦 / 切换窗口的显示器；
     * 2. 正在显示输入法键盘的显示器；
     * 3. 任意有焦点窗口的显示器。
     *
     * @return 目标 displayId；未找到返回 -1。
     */
    fun findInputDisplayId(): Int {
        return try {
            val imeDisplay = imeDisplayIds().firstOrNull()
            when {
                lastActiveDisplayId >= 0 -> lastActiveDisplayId
                imeDisplay != null -> imeDisplay
                else -> {
                    val windowsByDisplay = windowsOnAllDisplays()
                    var result = -1
                    for (index in 0 until windowsByDisplay.size()) {
                        val displayId = windowsByDisplay.keyAt(index)
                        val focused = windowsByDisplay.valueAt(index).orEmpty()
                            .any { runCatching { it.isFocused }.getOrDefault(false) }
                        if (focused) {
                            result = displayId
                            break
                        }
                    }
                    result
                }
            }
        } catch (t: Throwable) {
            AppLog.logW("OrderAccessibilityService findInputDisplayId error: ${t.message}")
            -1
        }
    }

    /**
     * 在用户最后交互的 display 的焦点输入框上执行一次粘贴。
     *
     * <p>剪贴板由调用方写入（APP 进程即可，不需要 root）；粘贴动作由目标应用
     * 自己执行，此时目标应用就是该 display 的焦点应用，Android 10+ 的“后台读取
     * 剪贴板”限制不会生效。整条链路不依赖 MySuperServer / shell。</p>
     *
     * @return true 表示目标应用接受了 ACTION_PASTE。
     */
    fun pasteToFocusedInput(): Boolean {
        val displayId = findInputDisplayId()
        if (displayId < 0) {
            AppLog.logW("OrderAccessibilityService pasteToFocusedInput 未找到输入显示器")
            return false
        }
        val node = findFocusedEditableNode(displayId)
        if (node == null) {
            AppLog.logW("OrderAccessibilityService pasteToFocusedInput 未找到可编辑输入框 displayId=$displayId")
            return false
        }
        return try {
            if (!node.isFocused) {
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            }
            val pasted = runCatching {
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }.getOrDefault(false)
            AppLog.logI(
                "OrderAccessibilityService pasteToFocusedInput displayId=$displayId " +
                        "pkg=${node.packageName} focused=${node.isFocused} pasted=$pasted"
            )
            pasted
        } finally {
            // API 33+ recycle() 是空操作，低版本仍需归还节点池。
            runCatching { node.recycle() }
        }
    }

    /** 在指定 display 的所有应用窗口（忽略输入法窗口）里找焦点可编辑输入框。 */
    private fun findFocusedEditableNode(displayId: Int): AccessibilityNodeInfo? {
        val windows = windowsOnAllDisplays().toWindowList(displayId)
            .sortedByDescending { it.layer }
        for (window in windows) {
            if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val root = runCatching { window.root }.getOrNull() ?: continue
            val focused = runCatching {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }.getOrNull()
            val editable = when {
                focused != null && focused.isEditable -> focused
                else -> findFirstEditableNode(root)
            }
            if (editable != null) {
                // editable 是独立节点，root / 非 editable 的焦点节点可以归还。
                if (editable !== focused) runCatching { focused?.recycle() }
                runCatching { root.recycle() }
                return editable
            }
            runCatching { focused?.recycle() }
            runCatching { root.recycle() }
        }
        return null
    }

    /** 广度优先查找可编辑且可见的子节点（WebView / Flutter 的焦点节点常是容器）。 */
    private fun findFirstEditableNode(
        root: AccessibilityNodeInfo,
        maxDepth: Int = 8
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        while (queue.isNotEmpty()) {
            val (node, depth) = queue.removeFirst()
            if (node !== root && node.isEditable && node.isVisibleToUser) return node
            if (depth >= maxDepth) continue
            for (index in 0 until node.childCount) {
                val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                queue.add(child to depth + 1)
            }
        }
        return null
    }

    /** 在指定显示器里找该包名 layer 最大的窗口。 */
    @Suppress("DEPRECATION")
    private fun findTopWindow(packageName: String, displayId: Int): AccessibilityWindowInfo? {        var top: AccessibilityWindowInfo? = null
        var topLayer = Int.MIN_VALUE
        for (window in windowsOnAllDisplays().toWindowList(displayId)) {
            val root = runCatching { window.root }.getOrNull() ?: continue
            val matches = root.packageName?.toString() == packageName
            val layer = window.layer
            if (matches && layer > topLayer) {
                top = window
                topLayer = layer
            }
            // 低版本上 getRoot() 返回的节点需要尽早释放（API 33+ recycle 是空操作）。
            runCatching { root.recycle() }
        }
        return top
    }

    /**
     * 指定显示器上是否正在显示输入法窗口（键盘）。
     *
     * 触摸注入前用它判断：键盘可见时不能再注入“焦点预热”DOWN+CANCEL，
     * 否则输入法会当成取消手势把键盘收起（点键盘键盘就消失）。
     */
    fun hasImeWindow(displayId: Int): Boolean {
        return try {
            windowsOnAllDisplays().get(displayId)?.any { window ->
                window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            } == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 指定显示器最上层应用窗口的包名（排除输入法窗口）。
     */
    fun topPackageOnDisplay(displayId: Int): String? {
        val window = findTopWindowOnDisplay(displayId) ?: return null
        val root = runCatching { window.root }.getOrNull() ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            runCatching { root.recycle() }
        }
    }

    /**
     * 当前显示器是否显示系统拨号 / 通话页面。
     */
    fun isDialerPage(displayId: Int): Boolean {
        val packageName = topPackageOnDisplay(displayId) ?: return false
        return OrderPhonePageDetector.isDialerPackage(packageName)
    }

    /**
     * 在当前显示器的所有应用窗口里点击“拨打 / 呼叫”按钮。
     *
     * 系统拨号器的绿色呼叫键通常没有文字，只有 contentDescription；平台内的
     * 拨号弹窗也可能是独立窗口。这里按 layer 从高到低遍历所有非输入法窗口，
     * 找到可点击的拨号节点就执行 ACTION_CLICK，排除“挂断 / 结束通话 / 取消”。
     */
    fun clickDialButtonOnDisplay(displayId: Int, targetPackage: String? = null): Boolean {
        val windows = windowsOnAllDisplays().toWindowList(displayId)
            .filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .sortedByDescending { it.layer }
        // 只查目标 Activity 所在的应用窗口，避免误点桌面 / 系统悬浮窗里的
        // “拨打电话”类节点；targetPackage 为空时仅用于 debug 全窗口测试。
        val preferred = if (targetPackage.isNullOrBlank()) {
            windows
        } else {
            windows.filter { window ->
                val root = runCatching { window.root }.getOrNull() ?: return@filter false
                try {
                    root.packageName?.toString() == targetPackage
                } finally {
                    runCatching { root.recycle() }
                }
            }
        }
        for (window in preferred) {
            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                if (clickDialButtonInRoot(root, displayId)) return true
            } finally {
                runCatching { root.recycle() }
            }
        }
        AppLog.logW(
            "OrderAccessibilityService 未找到可点击的拨号按钮 " +
                    "displayId=$displayId targetPackage=$targetPackage"
        )
        return false
    }

    /**
     * 当前显示器是否已经有“挂断 / 结束通话”按钮（说明已经接通，不能再点呼叫）。
     */
    fun hasInCallButton(displayId: Int, targetPackage: String? = null): Boolean {
        val windows = windowsOnAllDisplays().toWindowList(displayId)
            .filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .sortedByDescending { it.layer }
        for (window in windows) {
            val root = runCatching { window.root }.getOrNull() ?: continue
            try {
                if (!targetPackage.isNullOrBlank() &&
                    root.packageName?.toString() != targetPackage
                ) {
                    continue
                }
                if (containsClickableText(root, 0, HANGUP_KEYWORDS)) return true
            } finally {
                runCatching { root.recycle() }
            }
        }
        return false
    }

    private fun containsClickableText(
        node: AccessibilityNodeInfo?,
        depth: Int,
        keywords: List<String>
    ): Boolean {
        if (node == null || depth > MAX_TREE_DEPTH) return false
        val textValue = runCatching { node.text?.toString()?.trim() }.getOrNull()
        val descValue = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull()
        val raw = textValue?.takeIf { it.isNotBlank() } ?: descValue.orEmpty()
        if (raw.isNotEmpty()) {
            val text = raw.lowercase()
            if (keywords.any { text.contains(it) } && findClickableAncestor(node) != null) {
                return true
            }
        }
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (index in 0 until childCount) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            if (containsClickableText(child, depth + 1, keywords)) return true
        }
        return false
    }

    private fun clickDialButtonInRoot(root: AccessibilityNodeInfo, displayId: Int): Boolean {
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)
        val candidates = ArrayList<ClickCandidate>()
        collectDialClickCandidates(root, 0, candidates)
        if (candidates.isEmpty()) return false
        val lowerHalf = candidates.filter {
            it.bounds.centerY() >= rootBounds.centerY()
        }
        val target = (if (lowerHalf.isNotEmpty()) lowerHalf else candidates)
            .maxByOrNull { it.bounds.centerY() } ?: return false
        val clicked = runCatching {
            target.clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        AppLog.logI(
            "OrderAccessibilityService 拨号按钮点击 displayId=$displayId " +
                    "text=${target.text} rect=${target.bounds} clicked=$clicked"
        )
        return clicked
    }

    private data class ClickCandidate(
        val clickable: AccessibilityNodeInfo,
        val bounds: Rect,
        val text: String
    )

    private fun collectDialClickCandidates(
        node: AccessibilityNodeInfo?,
        depth: Int,
        output: MutableList<ClickCandidate>
    ) {
        if (node == null || depth > MAX_TREE_DEPTH || output.size >= 20) return
        val textValue = runCatching { node.text?.toString()?.trim() }.getOrNull()
        val descValue = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull()
        val raw = textValue?.takeIf { it.isNotBlank() } ?: descValue.orEmpty()
        if (raw.isNotEmpty()) {
            val text = raw.lowercase()
            val excluded = DIAL_EXCLUDED_KEYWORDS.any { text.contains(it) }
            // 通话记录条目会用很长的 contentDescription 描述“呼叫 xxx”，
            // 这里只接受短按钮文案，避免把整条记录当呼叫按钮。
            val matched = !excluded &&
                    raw.length <= 12 &&
                    DIAL_BUTTON_KEYWORDS.any { text.contains(it) }
            if (matched) {
                val clickable = findClickableAncestor(node)
                if (clickable != null) {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        output.add(ClickCandidate(clickable, bounds, raw))
                    }
                    return
                }
            }
        }
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (index in 0 until childCount) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            collectDialClickCandidates(child, depth + 1, output)
        }
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (runCatching { current.isClickable }.getOrDefault(false)) return current
            val parent = runCatching { current.parent }.getOrNull()
            if (current !== node) runCatching { current.recycle() }
            current = parent
            depth++
        }
        return null
    }

    private fun findTopWindowOnDisplay(displayId: Int): AccessibilityWindowInfo? {
        return windowsOnAllDisplays().toWindowList(displayId)
            .filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .sortedWith(
                compareByDescending<AccessibilityWindowInfo> {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION
                }.thenByDescending { it.layer }
            )
            .firstOrNull()
    }

    /** 当前正在显示输入法键盘的显示器集合。 */
    private fun imeDisplayIds(): Set<Int> {
        val result = HashSet<Int>()
        try {
            val windows = windowsOnAllDisplays()
            for (index in 0 until windows.size()) {
                val displayId = windows.keyAt(index)
                val hasIme = windows.valueAt(index)?.any { window ->
                    window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                } == true
                if (hasIme) result.add(displayId)
            }
        } catch (_: Throwable) {
            // 无障碍数据可能在遍历期间失效，按“没有键盘”处理。
        }
        return result
    }

    /** 取出指定显示器的窗口；displayId < 0 时返回所有显示器。 */
    private fun SparseArray<List<AccessibilityWindowInfo>>.toWindowList(
        displayId: Int
    ): List<AccessibilityWindowInfo> {
        val result = ArrayList<AccessibilityWindowInfo>()
        if (displayId >= 0) {
            this.get(displayId)?.let { result.addAll(it) }
            return result
        }
        for (index in 0 until size()) {
            valueAt(index)?.let { result.addAll(it) }
        }
        return result
    }

    /**
     * 所有 display 的窗口。
     *
     * API 33 起 {@link AccessibilityService#getWindowsOnAllDisplays()} 是公开接口；
     * 低版本尝试反射（隐藏 API 在 App 进程通常仍可访问），失败则退化为默认显示器。
     */
    private fun windowsOnAllDisplays(): SparseArray<List<AccessibilityWindowInfo>> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return runCatching { windowsOnAllDisplays }.getOrElse {
                AppLog.logW("OrderAccessibilityService getWindowsOnAllDisplays failed: ${it.message}")
                SparseArray()
            }
        }
        return runCatching {
            val method = AccessibilityService::class.java
                .getMethod("getWindowsOnAllDisplays")
            @Suppress("UNCHECKED_CAST")
            (method.invoke(this) as? SparseArray<List<AccessibilityWindowInfo>>)
                ?: SparseArray()
        }.getOrElse {
            AppLog.logW(
                "OrderAccessibilityService 反射 getWindowsOnAllDisplays 失败，" +
                        "退化为默认显示器：${it.message}"
            )
            SparseArray<List<AccessibilityWindowInfo>>().apply {
                put(0, windows.orEmpty())
            }
        }
    }

    private data class NodeEntry(
        val text: String,
        val rect: Rect,
        val confidence: Float
    ) : BaseBean()

    private fun collect(
        node: AccessibilityNodeInfo?,
        output: MutableList<NodeEntry>,
        depth: Int
    ) {
        if (node == null || depth > MAX_TREE_DEPTH) return
        if (output.size >= MAX_NODES) return
        try {
            if (node.isVisibleToUser) {
                val text = node.text?.toString()?.trim()
                    ?: node.contentDescription?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0) {
                        output.add(
                            NodeEntry(
                                text,
                                rect,
                                if (!node.text.isNullOrBlank()) 1f else 0.9f
                            )
                        )
                    }
                }
            }
            for (index in 0 until node.childCount) {
                collect(node.getChild(index), output, depth + 1)
            }
        } catch (_: Throwable) {
            // 遍历过程中无障碍树可能发生变化。
        }
    }

    private fun mergeNodes(nodes: List<NodeEntry>): List<OrderTextGroup> {
        val sorted = nodes.sortedBy { it.rect.centerY() }
        val rows = ArrayList<MutableList<NodeEntry>>()
        for (node in sorted) {
            val row = rows.firstOrNull { group ->
                kotlin.math.abs(group.first().rect.centerY() - node.rect.centerY()) <
                        LINE_MERGE_THRESHOLD_PX
            }
            if (row != null) row.add(node) else rows.add(mutableListOf(node))
        }
        return rows.map { row ->
            val sortedRow = row.sortedBy { it.rect.left }
            val lines = sortedRow.map { OrderTextLine(it.text, Rect(it.rect), it.confidence) }
            OrderTextGroup(sortedRow.joinToString("") { it.text }, lines)
        }
    }

    companion object {
        @Volatile
        var instance: OrderAccessibilityService? = null
            private set

        /**
         * 指定显示器是否正在显示输入法键盘。
         *
         * @return true / false；无障碍服务未连接时返回 null（调用方自行决定降级策略）。
         */
        fun isImeVisible(displayId: Int): Boolean? = instance?.hasImeWindow(displayId)

        /** 窗口点击回调；无障碍服务未连接时忽略。 */
        fun onWindowTapped(displayId: Int, x: Float, y: Float) {
            instance?.handleWindowTapped(displayId, x, y)
        }

        /**
         * 当前正在显示输入法键盘的显示器集合；无障碍服务未连接时返回 null。
         */
        fun displaysWithIme(): Set<Int>? = instance?.imeDisplayIds()

        private const val MAX_TREE_DEPTH = 24
        private const val MAX_NODES = 600
        private const val LINE_MERGE_THRESHOLD_PX = 22

        private val DIAL_BUTTON_KEYWORDS = listOf(
            "拨号", "拨打", "呼叫", "重拨", "call", "dial"
        )

        private val DIAL_EXCLUDED_KEYWORDS = listOf(
            "挂断", "结束通话", "取消呼叫", "取消", "拨号盘", "拨号键盘", "联系人"
        )

        private val HANGUP_KEYWORDS = listOf(
            "挂断", "结束通话", "结束呼叫"
        )
    }
}
