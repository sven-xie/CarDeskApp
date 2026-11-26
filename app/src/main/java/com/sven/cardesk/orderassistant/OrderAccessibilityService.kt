package com.sven.cardesk.orderassistant

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean

/**
 * 订单助手的可选加速器。
 *
 * OCR 仍是兜底手段和事实来源，因为部分司机 App 的底部控件不会出现在无障碍树中。
 * 当节点可用时，它们能提供精确的文本和边界，使弹窗/手机尾号识别可以立即完成，并省去
 * 一次 OCR。
 */
@SuppressLint("AccessibilityPolicy")
class OrderAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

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
        if (!OrderAssistantEngine.isRunning() ||
            !OrderAssistantEngine.isAssistantEnabled()
        ) {
            return
        }
    }

    /** 尝试直接填充可编辑控件（比注入按键更可靠）。 */
    fun setTextForPackage(packageName: String, text: String): Boolean {
        return runCatching {
            val targetWindow = allWindows()
                .filter { it.root?.packageName?.toString() == packageName }
                .maxByOrNull { it.layer } ?: return false
            val root = targetWindow.root ?: return false
            val editable = findEditable(root, 0) ?: return false
            val arguments = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text
                )
            }
            editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        }.getOrDefault(false)
    }

    private fun findEditable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > MAX_TREE_DEPTH) return null
        if (node.isEditable && node.isVisibleToUser) {
            return node
        }
        for (index in 0 until node.childCount) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            val result = findEditable(child, depth + 1)
            if (result != null) return result
        }
        return null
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

    private fun allWindows(): List<AccessibilityWindowInfo> =
        windowsOnAllDisplays().toWindowList(-1)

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
        private const val MAX_TREE_DEPTH = 24
        private const val MAX_NODES = 600
        private const val LINE_MERGE_THRESHOLD_PX = 22
    }
}
