package com.sven.cardesk.orderassistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.order.AccessibilityServiceHelper

/**
 * Optional accelerator for the order assistant.
 *
 * OCR remains the fallback and source of truth because several driver apps hide their bottom
 * controls from the accessibility tree. When nodes are available they provide exact text and
 * bounds, so dialog/phone-tail detection becomes instant and avoids one OCR pass.
 */
class OrderAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val pending = HashSet<String>()
    private var lastScanAt = 0L

    private val flushRunnable = object : Runnable {
        override fun run() {
            if (!OrderAssistantEngine.isRunning() ||
                !OrderAssistantEngine.isAssistantEnabled()
            ) {
                pending.clear()
                return
            }
            val now = System.currentTimeMillis()
            if (now - lastScanAt < MIN_SCAN_INTERVAL_MS) {
                handler.postDelayed(this, MIN_SCAN_INTERVAL_MS - (now - lastScanAt))
                return
            }
            lastScanAt = now
            val packages = pending.toList()
            pending.clear()
            for (packageName in packages) {
                scanPackage(packageName)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // Hand our service-bound UiAutomation to the copied pipeline so its accessibility window
        // queries work (a normal app cannot connect a UiAutomationConnection by itself).
        runCatching {
            // getUiAutomation(int) is not part of the public SDK; obtain it reflectively.
            val method = AccessibilityService::class.java
                .getMethod("getUiAutomation", Int::class.javaPrimitiveType)
            val automation = method.invoke(
                this,
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            )
            AccessibilityServiceHelper.getInstance().attachUiAutomation(automation)
        }.onFailure { AppLog.i("OrderAccessibilityService attachUiAutomation failed: $it") }
        AppLog.i("OrderAccessibilityService connected")
    }

    override fun onDestroy() {
        instance = null
        runCatching { AccessibilityServiceHelper.getInstance().detachUiAutomation() }
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!OrderAssistantEngine.isRunning() ||
            !OrderAssistantEngine.isAssistantEnabled()
        ) {
            return
        }
        val packageName = event?.packageName?.toString() ?: return
        if (!OrderTypes.isDriverApp(packageName)) return
        if (OrderAssistantEngine.findWindow(packageName) == null) return
        pending.add(packageName)
        handler.removeCallbacks(flushRunnable)
        handler.postDelayed(flushRunnable, DEBOUNCE_MS)
    }

    /** Tries to fill an editable field directly (more reliable than key injection). */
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

    private fun scanPackage(packageName: String) {
        val window = OrderAssistantEngine.findWindow(packageName) ?: return
        try {
            // Only the top-most window of the app is relevant. Mixing a confirmation dialog
            // with the underlying page can produce contradictory bounds.
            val targetWindow = allWindows()
                .filter { it.root?.packageName?.toString() == packageName }
                .maxByOrNull { it.layer }
                ?: return
            val root = targetWindow.root ?: return
            val nodes = ArrayList<NodeEntry>()
            collect(root, nodes, 0)
            if (nodes.isNotEmpty()) {
                val groups = mergeNodes(nodes)
                if (groups.isNotEmpty()) {
                    OrderAssistantEngine.onAccessibilityLines(window, groups)
                }
            }
        } catch (t: Throwable) {
            AppLog.i("OrderAccessibilityService scan error: $t")
        }
    }

    private fun allWindows(): List<AccessibilityWindowInfo> {
        val method = runCatching {
            javaClass.methods.firstOrNull {
                it.name == "getWindowsOnAllDisplays" && it.parameterTypes.isEmpty()
            }
        }.getOrNull()
        val all = runCatching {
            @Suppress("UNCHECKED_CAST")
            method?.invoke(this) as? List<AccessibilityWindowInfo>
        }.getOrNull()
        if (!all.isNullOrEmpty()) return all
        return runCatching { windows }.getOrDefault(emptyList())
    }

    private data class NodeEntry(
        val text: String,
        val rect: Rect,
        val confidence: Float
    )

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
            // The tree can change while it is being traversed.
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

        private const val DEBOUNCE_MS = 180L
        private const val MIN_SCAN_INTERVAL_MS = 300L
        private const val MAX_TREE_DEPTH = 24
        private const val MAX_NODES = 600
        private const val LINE_MERGE_THRESHOLD_PX = 22
    }
}
