package com.sven.cardesk.orderassistant

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.superserver.ShizukuApiHelper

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
    }

    private fun trackLastActiveDisplay(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> Unit

            else -> return
        }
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
     * 语音快捷指令“键盘输入”：把文本写入当前获得焦点的输入框。
     *
     * 语音识别出来的是中文，按键注入（KeyCharacterMap）无法产生中文字符。
     * 查找顺序：
     * 1. 用户最后聚焦 / 切换窗口的显示器（多个虚拟屏都保留键盘时最关键）；
     * 2. 正在显示输入法键盘的显示器；
     * 3. 该显示器上获得焦点的窗口；
     * 4. 其它窗口按 layer 从高到低。
     *
     * 输入方式按可靠性依次降级：
     * - 标准 EditText：无障碍 ACTION_SET_TEXT（有光标 / 选中文本时按光标插入）；
     * - Flutter / WebView / 自定义输入框：shell 写剪贴板 + 无障碍 ACTION_PASTE；
     * - 仍失败：shell 写剪贴板 + 向目标 display 注入 KEYCODE_PASTE
     *   （对应 CarPhoneExtention 的 `input keyevent 279`）。
     *
     * 未找到输入框且目标窗口没有焦点时返回 false。
     */
    fun setTextToFocusedInput(text: String): Boolean {
        if (text.isEmpty()) return false
        return try {
            val windowsByDisplay = windowsOnAllDisplays()
            val imeDisplays = imeDisplayIds()
            val candidates = ArrayList<WindowEntry>()
            for (index in 0 until windowsByDisplay.size()) {
                val displayId = windowsByDisplay.keyAt(index)
                val windows = windowsByDisplay.valueAt(index).orEmpty()
                for (window in windows) {
                    if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                    candidates += WindowEntry(
                        displayId = displayId,
                        window = window,
                        imeVisible = displayId in imeDisplays
                    )
                }
            }
            val activeDisplayId = lastActiveDisplayId
            candidates.sortWith(
                compareByDescending<WindowEntry> { it.displayId == activeDisplayId }
                    .thenByDescending { it.imeVisible }
                    .thenByDescending { it.window.isFocused }
                    .thenByDescending { it.window.layer }
            )
            // 先找“已聚焦的输入框”，全部窗口都没有时再退回第一个可见输入框，
            // 避免在键盘所在窗口的搜索框里误输入，而真正的焦点输入框在另一个窗口。
            // 标准 EditText 直接 ACTION_SET_TEXT；Flutter / WebView 的节点通常只有
            // findFocus(FOCUS_INPUT) 能拿到、isEditable=false，会继续走粘贴方案。
            var focusedInputDisplayId = -1
            for (entry in candidates) {
                val result = applyTextToWindow(entry, text, requireFocused = true)
                if (result.applied) return true
                if (result.focusedFound && focusedInputDisplayId < 0) {
                    focusedInputDisplayId = entry.displayId
                }
            }
            for (entry in candidates) {
                val result = applyTextToWindow(entry, text, requireFocused = false)
                if (result.applied) return true
                if (result.focusedFound && focusedInputDisplayId < 0) {
                    focusedInputDisplayId = entry.displayId
                }
            }

            // 兜底：剪贴板 + KEYCODE_PASTE（CarPhoneExtention 的输入法方案）。
            // 有键盘、找到了焦点输入框，或窗口本身有焦点时才粘贴，避免向无输入框的页面乱发按键。
            val pasteDisplayId = candidates.firstOrNull { it.imeVisible }?.displayId
                ?: imeDisplays.firstOrNull()
                ?: focusedInputDisplayId
                ?: candidates.firstOrNull { it.window.isFocused }?.displayId
                ?: -1
            if (pasteDisplayId >= 0) {
                return pasteTextToDisplay(pasteDisplayId, text)
            }

            AppLog.logW("OrderAccessibilityService 键盘输入未找到可编辑输入框")
            false
        } catch (t: Throwable) {
            AppLog.logW("OrderAccessibilityService 键盘输入失败：${t.message}")
            false
        }
    }

    private data class WindowApplyResult(
        val applied: Boolean,
        val focusedFound: Boolean
    )

    private fun applyTextToWindow(
        entry: WindowEntry,
        text: String,
        requireFocused: Boolean
    ): WindowApplyResult {
        val root = runCatching { entry.window.root }.getOrNull()
            ?: return WindowApplyResult(false, false)
        try {
            val target = findInputTarget(root, requireFocused)
                ?: return WindowApplyResult(false, false)
            val focused = requireFocused || runCatching { target.isFocused }.getOrDefault(false)
            if (!applyTextToNode(target, text)) {
                return WindowApplyResult(false, focused)
            }
            AppLog.logI(
                "OrderAccessibilityService 键盘输入成功 displayId=${entry.displayId} " +
                        "pkg=${root.packageName} focused=$focused length=${text.length}"
            )
            return WindowApplyResult(true, focused)
        } finally {
            runCatching { root.recycle() }
        }
    }

    /**
     * 查找输入目标：
     * - 优先 `findFocus(FOCUS_INPUT)`：Flutter / WebView 往往只有无障碍焦点，
     *   节点本身不是标准 EditText；
     * - 焦点节点是容器时，继续找它下面真正可编辑的子节点；
     * - 没有焦点节点时，按需退回第一个可见输入框。
     */
    private fun findInputTarget(
        root: AccessibilityNodeInfo,
        requireFocused: Boolean
    ): AccessibilityNodeInfo? {
        if (!requireFocused) {
            return findEditableNode(root, 0, false)
        }
        val focused = runCatching {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        if (focused != null) {
            return findEditableNode(focused, 0, false) ?: focused
        }
        return findEditableNode(root, 0, true)
    }

    private data class WindowEntry(
        val displayId: Int,
        val window: AccessibilityWindowInfo,
        val imeVisible: Boolean
    )

    /**
     * 在窗口树中查找可编辑节点。
     *
     * @param requireFocused true 时只返回已获得焦点的输入框；false 时返回第一个可见输入框。
     */
    private fun findEditableNode(
        node: AccessibilityNodeInfo?,
        depth: Int,
        requireFocused: Boolean
    ): AccessibilityNodeInfo? {
        if (node == null || depth > MAX_TREE_DEPTH) return null
        var result: AccessibilityNodeInfo? = null

        fun visit(current: AccessibilityNodeInfo, level: Int) {
            if (level > MAX_TREE_DEPTH || result != null) return
            val visible = runCatching { current.isVisibleToUser }.getOrDefault(false)
            val editable = runCatching { current.isEditable }.getOrDefault(false)
            if (visible && editable) {
                val focused = runCatching { current.isFocused }.getOrDefault(false)
                if (focused || !requireFocused) {
                    result = current
                    return
                }
            }
            val childCount = runCatching { current.childCount }.getOrDefault(0)
            for (index in 0 until childCount) {
                val child = runCatching { current.getChild(index) }.getOrNull() ?: continue
                visit(child, level + 1)
                if (result != null) return
            }
        }

        visit(node, depth)
        return result
    }

    private fun applyTextToNode(node: AccessibilityNodeInfo, text: String): Boolean {
        val editable = runCatching { node.isEditable }.getOrDefault(false)
        if (editable) {
            // 标准 EditText 直接写文本，避免污染剪贴板。
            if (applySetText(node, text)) return true
            return applyPaste(node, text)
        }
        // Flutter / WebView 的焦点节点通常不是标准可编辑节点：优先粘贴，
        // 再兜底尝试部分实现支持的 ACTION_SET_TEXT。
        if (applyPaste(node, text)) return true
        return applySetText(node, text)
    }

    private fun applySetText(node: AccessibilityNodeInfo, text: String): Boolean {
        val rawExisting = runCatching {
            node.refresh()
            node.text?.toString().orEmpty()
        }.getOrDefault("")
        val hint = runCatching { node.hintText?.toString().orEmpty() }.getOrDefault("")
        // 输入框为空时，部分 ROM / 自定义输入框会把 hint（占位提示）当作 text 返回，
        // 直接拼接会把“请输入…”一起写进输入框；识别为 hint 时按没有已有内容处理。
        val existing = if (hint.isNotBlank() && rawExisting.trim() == hint.trim()) "" else rawExisting
        // 输入框有光标 / 选中文本时按光标位置插入（与键盘输入一致），否则追加到末尾。
        // 密码框读回的是掩码，不能拼接，直接写入本次内容。
        val isPassword = runCatching { node.isPassword }.getOrDefault(false)
        val selectionStart = runCatching { node.textSelectionStart }.getOrDefault(-1)
        val selectionEnd = runCatching { node.textSelectionEnd }.getOrDefault(-1)
        val newText = when {
            isPassword -> text
            selectionStart in 0..existing.length &&
                    selectionEnd in selectionStart..existing.length ->
                existing.replaceRange(selectionStart, selectionEnd, text)

            existing.isEmpty() -> text
            else -> existing + text
        }
        val arguments = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                newText
            )
        }
        return runCatching {
            if (!node.isFocused) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        }.getOrDefault(false)
    }

    /**
     * 无障碍粘贴：先把文本写入系统剪贴板，再对焦点节点执行 ACTION_PASTE。
     *
     * 剪贴板由 shell 进程写入（见 [ShizukuApiHelper.setClipboardText]），
     * 避免宿主窗口因虚拟屏键盘可见而不可获焦时被 Android 10+ 拦截。
     */
    private fun applyPaste(node: AccessibilityNodeInfo, text: String): Boolean {
        val focused = runCatching {
            if (!node.isFocused) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            }
            node.isFocused
        }.getOrDefault(false)
        if (!ShizukuApiHelper.setClipboardText(this, text)) return false
        val pasted = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)
        AppLog.logI(
            "OrderAccessibilityService 无障碍粘贴 focused=$focused pasted=$pasted " +
                    "length=${text.length}"
        )
        return pasted
    }

    /**
     * 兜底粘贴：向目标 display 注入 KEYCODE_PASTE，对应 CarPhoneExtention 的
     * `input keyevent 279`。虚拟屏窗口复用窗口自己的输入队列；主屏 / 未注册窗口
     * 在后台线程直接走注入通道。
     */
    private fun pasteTextToDisplay(displayId: Int, text: String): Boolean {
        if (!ShizukuApiHelper.setClipboardText(this, text)) return false
        val window = OrderAssistantEngine.allWindows()
            .firstOrNull { it.orderDisplayId == displayId }
        if (window != null) {
            AppLog.logI("OrderAccessibilityService 注入 KEYCODE_PASTE displayId=$displayId")
            return window.orderKeyTap(KeyEvent.KEYCODE_PASTE)
        }
        AppLog.logI("OrderAccessibilityService 直接注入 KEYCODE_PASTE displayId=$displayId")
        // 调用方在 IO 线程执行，这里同步注入可以直接拿到注入结果。
        return ShizukuApiHelper.pasteKey(displayId)
    }

    /** 在指定显示器里找该包名 layer 最大的窗口。 */
    @Suppress("DEPRECATION")
    private fun findTopWindow(packageName: String, displayId: Int): AccessibilityWindowInfo? {
        var top: AccessibilityWindowInfo? = null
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
