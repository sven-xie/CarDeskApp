package com.sven.cardesk.orderassistant

import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import com.sven.cardesk.core.log.AppLog
import kotlin.math.abs

/**
 * 底部 ROI hash 缓存管理器。
 *
 * 移植自 CarPhoneExtention 的 `OpenGLRunner.setCurRobotOrderBean` / `resetBottomHeightScale`：
 * - 按窗口学习每种订单类型的底部 ROI hash 集合，之后只需要 hash 帧就能解析行程状态，无需 OCR；
 * - 命中缓存时直接回调分类结果，省掉一次识别；
 * - hash 不稳定时定时刷新采样，连续确认后再写入缓存；
 * - 根据识别出的按钮矩形收紧 hash ROI，避免地图 / 动画像素让 hash 抖动。
 *
 * 这些都属于“基础能力”，因此从 [OrderAssistantEngine] 抽离，引擎只负责调度 OCR。
 */
class OrderRoiHashManager(
    private val isActive: () -> Boolean,
    private val onClassification: (
        OrderAssistantWindow,
        OrderWindowState,
        OrderClassification
    ) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 当前帧的 hash 是否发生了足够大的变化。 */
    fun isRoiHashChanged(state: OrderWindowState, roiHash: Float): Boolean {
        return synchronized(state) {
            state.lastRoiHash < 0f ||
                    abs(state.lastRoiHash - roiHash) > state.rioHashChangeValue
        }
    }

    /** 把窗口状态里保存的 ROI 区域同步给渲染器（窗口注册 / 切换应用时调用）。 */
    fun applyRoiHashRegion(window: OrderAssistantWindow, state: OrderWindowState?) {
        if (state == null) {
            window.orderSetRoiHashRegion(0f, 0.8f, 1f, 1f)
            return
        }
        val region = synchronized(state) {
            RectF(state.hashLeft, state.hashTop, state.hashRight, state.hashBottom)
        }
        window.orderSetRoiHashRegion(region.left, region.top, region.right, region.bottom)
    }

    /** 在指定订单类型的缓存中查找与当前 hash 匹配的结果。 */
    fun findCachedRoiHash(
        state: OrderWindowState,
        type: Int,
        roiHash: Float
    ): RioHashEntry? {
        synchronized(state) {
            val entries = state.rioHashCache[type] ?: return null
            val gap = hashGap(type)
            for (index in entries.indices.reversed()) {
                val entry = entries[index]
                if (abs(entry.hash - roiHash) <= gap) return entry
            }
        }
        return null
    }

    /**
     * 移植自 CarPhoneExtention 的 checkIsAlreadyRobotOrderStatus(curRioHash, isCheckListening=true)。
     *
     * 原实现只探测当前类型的迁移目标（外加听单动画的快捷判断）。其他页面在这里不会被当作
     * 已知状态，因此会继续走一次全新的 OCR。
     *
     * @return true 表示缓存已命中，本次无需 OCR。
     */
    fun applyCachedRoiState(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        roiHash: Float,
        isCheckListening: Boolean = true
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
            val entry = findCachedRoiHash(state, type, roiHash) ?: continue
            AppLog.i(
                "OrderAssistant roiHash hit pkg=${window.orderPackageName} " +
                        "hash=$roiHash type=${entry.type} current=$currentType"
            )
            onClassification(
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
                val own = findCachedRoiHash(
                    state,
                    OrderTypes.TYPE_LISTENING,
                    roiHash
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

    /**
     * 移植自 OpenGLRunner.setCurRobotOrderBean。按窗口学习每种订单类型的底部 ROI hash 集合，
     * 之后只需 hash 帧即可解析行程状态，无需 OCR。
     */
    fun updateRoiHashCache(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        result: OrderClassification,
        hashResult: OrderOcrHelper.RoiHashResult,
        width: Int,
        height: Int,
        ocrRect: RectF
    ) {
        if (result.type <= 0) return
        val fromType = result.fromType
        if (!OrderTypes.isCaptureBottom(fromType) &&
            !OrderTypes.isCaptureBottomRioHash(fromType)
        ) {
            return
        }
        // 底部的roi范围还没标定
        if (state.hashBottom == 1.0F) {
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
                        cancelRefresh(state)
                        addOrUpdateCacheEntry(
                            entries, result, pixRioHash, width, height, ocrRect
                        )
                        val range = cacheHashRange(entries)
                        val copyHashes = state.listeningRioHashSet.filter {
                            it > range.first - 0.02f && it < range.second + 0.02f
                        }
                        for (hash in copyHashes) {
                            addOrUpdateCacheEntry(
                                entries, result, hash, width, height, ocrRect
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
                        result, pixRioHash, width, height, ocrRect
                    )
                } else {
                    val same = entries.firstOrNull { entry ->
                        sameCacheEntry(entry, pixRioHash, width, height, ocrRect, result.type)
                    }
                    if (same == null) {
                        state.curCalType = result.type
                        state.curCalCount = 0
                        state.tempCacheEntry = makeCacheEntry(
                            result, pixRioHash, width, height, ocrRect
                        )
                        scheduleType = result.type
                    } else {
                        state.curCalType = OrderTypes.TYPE_NONE
                        state.curCalCount = 0
                        cancelRefresh(state)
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
                            cancelRefresh(state)
                            if (lastTempHash != 0f) {
                                addCacheEntry(entries, temp)
                            }
                            addOrUpdateCacheEntry(
                                entries, result, pixRioHash, width, height, ocrRect
                            )
                            state.tempCacheEntry = null
                        } else {
                            state.tempCacheEntry = makeCacheEntry(
                                result, pixRioHash, width, height, ocrRect
                            )
                        }
                    }
                } else {
                    val same = entries.firstOrNull { entry ->
                        sameCacheEntry(entry, pixRioHash, width, height, ocrRect, result.type)
                    }
                    if (same != null) {
                        state.curCalType = OrderTypes.TYPE_NONE
                        state.curCalCount = 0
                        cancelRefresh(state)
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
                                        ocrRect
                                    )
                                    cancelRefresh(state)
                                    state.curCalType = OrderTypes.TYPE_NONE
                                    state.curCalCount = 0
                                }
                            } else {
                                state.curCalCount = 0
                                state.tempCacheEntry = makeCacheEntry(
                                    result, pixRioHash, width, height, ocrRect
                                )
                            }
                        }
                    }
                }
            }
        }
        if (scheduleType != OrderTypes.TYPE_NONE) {
            scheduleRefresh(window, state, scheduleType)
        }
    }

    /**
     * 移植自 OpenGLRunner.resetBottomHeightScale：一旦确认真实按钮矩形，就把 hash ROI 收紧到
     * 其周围，避免周边地图 / 动画像素让 hash 抖动。
     */
    fun calibrateHashRoi(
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

    /** 重置单个窗口的校准状态，并取消正在进行的 ROI 刷新。 */
    fun reset(state: OrderWindowState) {
        synchronized(state) {
            cancelRefresh(state)
            state.curCalType = OrderTypes.TYPE_NONE
            state.curCalCount = 0
            state.tempCacheEntry = null
            state.bottomCaptureCenterY = 0
            state.bottomCalibrationCount = 0
        }
    }

    fun resetAll(states: Collection<OrderWindowState>) {
        states.forEach { reset(it) }
    }

    // ---------------------------------------------------------------- 内部实现

    private fun makeCacheEntry(
        result: OrderClassification,
        hash: Float,
        width: Int,
        height: Int,
        ocrRect: RectF
    ): RioHashEntry = RioHashEntry(
        result.type,
        hash,
        result.text,
        Rect(result.rect),
        result.fromType,
        width,
        height,
        ocrRect.left,
        ocrRect.top,
        ocrRect.right,
        ocrRect.bottom
    )

    private fun sameCacheEntry(
        entry: RioHashEntry,
        hash: Float,
        width: Int,
        height: Int,
        ocrRect: RectF,
        type: Int
    ): Boolean {
        return entry.width == width && entry.height == height &&
                sameHashRoi(entry, ocrRect) &&
                abs(entry.hash - hash) <= hashGap(type)
    }

    private fun addOrUpdateCacheEntry(
        entries: MutableList<RioHashEntry>,
        result: OrderClassification,
        hash: Float,
        width: Int,
        height: Int,
        ocrRect: RectF
    ) {
        val existing = entries.firstOrNull { entry ->
            sameCacheEntry(entry, hash, width, height, ocrRect, result.type)
        }
        if (existing != null) {
            existing.hash = hash
            existing.text = result.text
            existing.rect = Rect(result.rect)
            existing.fromType = result.fromType
            return
        }
        entries.add(makeCacheEntry(result, hash, width, height, ocrRect))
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
                    abs(item.hash - entry.hash) <= hashGap(entry.type)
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
        for ((_, hash) in entries) {
            if (hash < min) min = hash
            if (hash > max) max = hash
        }
        return min to max
    }

    private fun sameHashRoi(entry: RioHashEntry, ocrRect: RectF): Boolean {
        return abs(entry.hashLeft - ocrRect.left) <= 0.0001f &&
                abs(entry.hashTop - ocrRect.top) <= 0.0001f &&
                abs(entry.hashRight - ocrRect.right) <= 0.0001f &&
                abs(entry.hashBottom - ocrRect.bottom) <= 0.0001f
    }

    /**
     * 校准后如果 hash ROI 持续不稳定，就按 [ROI_REFRESH_DELAY_MS] 定时重新采样，
     * 连续确认后再写入缓存（对应参考实现的 roiHash 刷新逻辑）。
     */
    private fun scheduleRefresh(
        window: OrderAssistantWindow,
        state: OrderWindowState,
        type: Int
    ) {
        cancelRefresh(state)
        val runnable = object : Runnable {
            override fun run() {
                if (!isActive()) return
                val active = synchronized(state) {
                    state.type == type && state.curCalType == type &&
                            state.roiRefreshRunnable === this
                }
                if (!active) return
                val count = synchronized(state) { ++state.roiRefreshCount }
                if (count > ROI_REFRESH_MAX_COUNT) {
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
                        val ocrRect: RectF
                        synchronized(state) {
                            text = state.mainText
                            rect = Rect(state.mainRect)
                            ocrRect = RectF(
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
                            ocrRect
                        )
                    }
                }
                synchronized(state) {
                    if (state.type == type && state.curCalType == type &&
                        state.roiRefreshRunnable === this &&
                        state.roiRefreshCount <= ROI_REFRESH_MAX_COUNT
                    ) {
                        mainHandler.postDelayed(this, ROI_REFRESH_DELAY_MS)
                    }
                }
            }
        }
        synchronized(state) {
            state.roiRefreshRunnable = runnable
            state.roiRefreshCount = 0
        }
        mainHandler.postDelayed(runnable, ROI_REFRESH_DELAY_MS)
    }

    private fun cancelRefresh(state: OrderWindowState) {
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

    private fun hashGap(type: Int): Float =
        if (type == OrderTypes.TYPE_LISTENING) {
            LISTENING_HASH_TOLERANCE
        } else {
            ROI_HASH_TOLERANCE
        }

    private companion object {
        private const val LISTENING_HASH_TOLERANCE = 0.0025f
        private const val ROI_HASH_TOLERANCE = 0f
        private const val ROI_REFRESH_DELAY_MS = 1_500L
        private const val ROI_REFRESH_MAX_COUNT = 10
    }
}
