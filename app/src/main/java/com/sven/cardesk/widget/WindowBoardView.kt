package com.sven.cardesk.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.databinding.WindowAppBinding
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.data.BaseBean
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

class WindowBoardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private data class WindowItem(
        val id: Long,
        val binding: WindowAppBinding,
        var packageName: String? = null,
        var landscape: Boolean = false
    ) : BaseBean()

    private val windowAdapter = WindowAdapter()
    private val recycler = RecyclerView(context).apply {
        layoutManager = WindowLayoutManager()
        adapter = windowAdapter
        itemAnimator = DefaultItemAnimator()
        clipToPadding = false
        clipChildren = false
        isNestedScrollingEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        setPadding(dp(4), 0, dp(4), 0)
    }
    private val resizeDecoration = ResizeDecoration()
    private val resizeTouchListener = ResizeTouchListener()
    private val itemTouchHelper = ItemTouchHelper(DragCallback())
    private val items = mutableListOf<WindowItem>()
    private var nextId = 1L
    private var maxWindows = MIN_WINDOWS
    private var ratiosCustomized = false
    private var orientationVertical = false
    private var ratios = floatArrayOf(1f / 3f, 1f / 3f, 1f / 3f)
    private var windowHeightRatio = WindowLayoutSpec.DEFAULT_HEIGHT_RATIO
    private var windowShadowsEnabled = false
    private var windowShadowsSuspended = false
    private val showWindowShadowsRunnable = Runnable {
        windowShadowsSuspended = false
        recycler.invalidateItemDecorations()
    }
    private var dragging = false
    private var resizingIndex = -1
    private var resizeStartRatios = FloatArray(0)
    private var resizeStartX = 0f
    private var resizeStartY = 0f
    private var resizePendingIndex = -1
    private var resizeLongPress: Runnable? = null
    private var fullscreenIndex: Int? = null
    private var scrollOffset = 0
        set(value) {
            if (field == value) return
            field = value
            invalidateWindowGlasses()
        }
    private var pageStarts = IntArray(0)
    private var pageWidths = IntArray(0)
    private var pageGestureActive = false
    private var pageGestureStartX = 0f
    private var pageGestureStartOffset = 0
    private var pageGesturePointerCount = 0
    private var pageGestureDirection = 0
    private var pageSnapAnimator: ValueAnimator? = null
    private var pendingVisibleWindow: Int? = null
    private var pendingGuideIndex: Int? = null
    private var threeFingerScrollReported = false
    private val swipeDemoIcon = ImageView(context).apply {
        visibility = View.GONE
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ImageView.ScaleType.FIT_CENTER
        setImageResource(R.drawable.ic_three_finger_drag_left)
    }
    private var swipeDemoAnimator: ValueAnimator? = null
    private var swipeDemoStartOffset = 0
    private var swipeDemoIconRes = R.drawable.ic_three_finger_drag_left

    /**
     * 演示专用的临时视觉位移（px，正值表示窗口内容左移）。
     * 窗口板已经滚到边界、真实偏移量无法继续变化时，用它让窗口列表
     * 仍然跟着手指动画移动，演示结束后归零。
     */
    private var demoOffset = 0
        set(value) {
            if (field == value) return
            field = value
            invalidateWindowGlasses()
        }

    var onAllAppsClick: ((Int) -> Unit)? = null
    var onQuickLaunchApp: ((Int, AppInfo) -> Unit)? = null
    var onWindowClick: ((Int, WindowAppBinding) -> Unit)? = null
    var onAppChanged: ((Int, WindowAppBinding) -> Unit)? = null
    var onOrderChanged: ((List<String?>) -> Unit)? = null
    var onRatiosChanged: ((FloatArray, Boolean) -> Unit)? = null
    var onWindowsChanged: (() -> Unit)? = null

    /** 新增窗口无法完整显示时回调，用于提示用户三指左右滑动。 */
    var onWindowPartiallyVisible: ((Int) -> Unit)? = null

    /** 用户第一次真正通过三指滑动移动了窗口板内容时回调。 */
    var onThreeFingerScrollUsed: (() -> Unit)? = null

    /** 窗口板是否还有可滚动空间发生变化时回调；false 表示三指滑动引导已无意义。 */
    var onScrollRoomChanged: ((Boolean) -> Unit)? = null

    /**
     * 横竖屏切换后按窗口宽高比换算出的新 ratios。只更新布局比例，
     * 不触发按 APP 包名缓存宽度，避免把方向相关的比例写进宽度缓存。
     */
    var onAspectRatiosChanged: ((FloatArray) -> Unit)? = null

    private var lastScrollRoom: Boolean? = null

    /** 最近一次真实触摸落在哪个窗口，用于旋转后把该窗口滚回完整可见位置。 */
    private var lastTouchedWindowIndex = -1

    /** 上一次布局实际使用的窗口高度（px），用于横竖屏切换时换算宽高比。 */
    private var lastLaidOutWindowHeight = 0

    val windowBindings: List<WindowAppBinding>
        get() = items.map { it.binding }

    val windowCount: Int
        get() = items.size

    val maxWindowCount: Int
        get() = maxWindows

    private fun viewportWidth(): Int =
        (recycler.width - recycler.paddingLeft - recycler.paddingRight).coerceAtLeast(1)

    private fun maxScrollOffset(): Int {
        if (pageStarts.isEmpty()) return 0
        val contentEnd = pageStarts.last() + pageWidths.last()
        return (contentEnd - viewportWidth()).coerceAtLeast(0)
    }

    private fun pageOffsets(): IntArray {
        if (pageStarts.isEmpty()) return IntArray(0)
        val availableWidth = viewportWidth()
        val maxOffset = maxScrollOffset()
        val offsets = mutableListOf(0)
        var offset = 0
        while (offset < maxOffset) {
            // 将每页吸附到下一个窗口，避免左边缘被截掉一半。
            val next = pageStarts.firstOrNull { it >= offset + availableWidth } ?: maxOffset
            val target = next.coerceAtMost(maxOffset)
            if (target <= offset) break
            offsets.add(target)
            offset = target
        }
        return offsets.toIntArray()
    }

    private fun canPage(): Boolean =
        fullscreenIndex == null && pageStarts.isNotEmpty() && maxScrollOffset() > 0

    private fun pointerCentroidX(event: MotionEvent, excludeIndex: Int = -1): Float {
        var sum = 0f
        var count = 0
        for (index in 0 until event.pointerCount) {
            if (index == excludeIndex) continue
            sum += event.getX(index)
            count++
        }
        return if (count == 0) 0f else sum / count
    }

    private fun beginPageGesture(event: MotionEvent) {
        pageSnapAnimator?.cancel()
        pageSnapAnimator = null
        pageGestureActive = true
        threeFingerScrollReported = false
        pageGestureStartX = pointerCentroidX(event)
        pageGestureStartOffset = scrollOffset
        pageGesturePointerCount = event.pointerCount
        pageGestureDirection = 0
        deferWindowShadows()
    }

    private fun reportThreeFingerScrollIfNeeded(dragDistance: Float) {
        if (threeFingerScrollReported) return
        // 以用户手指实际拖动的距离判断是否“学会”，不再要求 offset 变化量：
        // 新增窗口只露出一条边时最大可滚动距离可能不足 10dp，按 offset 判断
        // 会导致手势已经生效、提示却永远不消失。
        if (abs(dragDistance) < dp(10)) return
        threeFingerScrollReported = true
        AppLog.logI(
            "WindowBoardView 三指滑动生效 drag=${dragDistance.roundToInt()} offset=$scrollOffset"
        )
        onThreeFingerScrollUsed?.invoke()
    }

    private fun handlePageGesture(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount != pageGesturePointerCount) {
                    pageGestureStartX = pointerCentroidX(event)
                    pageGestureStartOffset = scrollOffset
                    pageGesturePointerCount = event.pointerCount
                }
                val centroid = pointerCentroidX(event)
                val drag = pageGestureStartX - centroid
                if (abs(drag) > dp(6)) {
                    pageGestureDirection = if (drag > 0f) 1 else -1
                }
                val target =
                    (pageGestureStartOffset - (centroid - pageGestureStartX))
                        .roundToInt()
                        .coerceIn(0, maxScrollOffset())
                if (target != scrollOffset) {
                    scrollOffset = target
                    recycler.requestLayout()

                }
                reportThreeFingerScrollIfNeeded(drag)
                deferWindowShadows()
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                pageGestureStartX = pointerCentroidX(event)
                pageGestureStartOffset = scrollOffset
                pageGesturePointerCount = event.pointerCount
            }

            MotionEvent.ACTION_POINTER_UP -> {
                pageGestureStartX = pointerCentroidX(event, event.actionIndex)
                pageGestureStartOffset = scrollOffset
                pageGesturePointerCount = event.pointerCount - 1
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishPageGesture()
        }
    }

    private fun finishPageGesture() {
        pageGestureActive = false
        val offsets = pageOffsets()
        val target = when {
            pageGestureDirection > 0 ->
                offsets.firstOrNull { it > scrollOffset + 1 } ?: maxScrollOffset()

            pageGestureDirection < 0 ->
                offsets.lastOrNull { it < scrollOffset - 1 } ?: 0

            else -> offsets.minByOrNull { abs(it - scrollOffset) } ?: 0
        }
        pageGestureDirection = 0
        animateScrollTo(target.coerceIn(0, maxScrollOffset()))
    }

    private fun animateScrollTo(target: Int) {
        pageSnapAnimator?.cancel()
        if (target == scrollOffset) {

            return
        }
        deferWindowShadows()
        val start = scrollOffset
        pageSnapAnimator = ValueAnimator.ofInt(start, target).apply {
            duration = PAGE_SNAP_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                scrollOffset = animator.animatedValue as Int
                recycler.requestLayout()

                deferWindowShadows()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (pageSnapAnimator === animation) {
                        pageSnapAnimator = null
                        AppLog.logI("WindowBoardView 翻页吸附完成 offset=$scrollOffset")
                    }
                }
            })
            start()
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // 用户开始操作时立即结束演示并回到演示前的位置，避免抢手势。
            cancelThreeFingerSwipeDemo(restore = true)
            windowIndexAt(event.x).takeIf { it >= 0 }?.let {
                lastTouchedWindowIndex = it
            }
        }
        if (pageGestureActive) {
            handlePageGesture(event)
            return true
        }
        if (event.pointerCount >= 3 && canPage()) {
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            beginPageGesture(event)
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    val currentRatios: FloatArray
        get() = ratios.copyOf()

    /**
     * 当前所有窗口高度占窗口板可用高度的比例（0.45–1.0）。
     * 窗口宽度会按同一比例缩放，保持横竖宽高比不变。
     */
    val currentWindowHeightRatio: Float
        get() = windowHeightRatio

    /**
     * 设置所有窗口的高度比例。改变后窗口宽高一起缩放并垂直居中，
     * 因此第一屏可以显示更多窗口；调用方负责持久化。
     */
    fun setWindowHeightRatio(ratio: Float) {
        val target = ratio.coerceIn(
            WindowLayoutSpec.MIN_HEIGHT_RATIO,
            WindowLayoutSpec.MAX_HEIGHT_RATIO
        )
        if (abs(windowHeightRatio - target) < 0.0001f) return
        windowHeightRatio = target
        applyDefaultRatioToEmptyWindow()
        recycler.requestLayout()
        recycler.invalidateItemDecorations()
    }

    fun windowRatioAt(index: Int): Float? = ratios.getOrNull(index)

    /**
     * 当前 ratios 是否已经是“显式宽度”。未拖动过且各窗口比例相同时，
     * 布局层会忽略 ratios 直接使用默认宽度，此时不能用 ratios 缓存 APP 宽度。
     */
    fun hasExplicitRatios(): Boolean {
        if (ratiosCustomized) return true
        if (ratios.isEmpty()) return false
        val first = ratios.first()
        return ratios.any { abs(it - first) >= 0.001f }
    }

    /**
     * 把指定窗口调整为缓存的宽度比例。比例只描述窗口宽度，
     * 与窗口位置、窗口 index 无关；调用方按 APP 包名取得缓存后传入。
     */
    fun setWindowRatio(index: Int, ratio: Float) {
        if (index !in ratios.indices) return
        val target = ratio.coerceAtLeast(0.02f)
        if (abs(ratios[index] - target) < 0.0001f) return
        val updated = ratios.copyOf()
        updated[index] = target
        ratios = updated
        ratiosCustomized = true
        recycler.requestLayout()
        recycler.invalidateItemDecorations()
        onRatiosChanged?.invoke(ratios.copyOf(), true)
    }

    val currentFullscreenIndex: Int?
        get() = fullscreenIndex

    init {
        clipChildren = false
        addView(
            recycler,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        addView(
            swipeDemoIcon,
            LayoutParams(dp(200), dp(200), Gravity.CENTER)
        )
        swipeDemoIcon.elevation = dpFloat(16f)
        recycler.addItemDecoration(resizeDecoration)
        recycler.addOnItemTouchListener(resizeTouchListener)
        itemTouchHelper.attachToRecyclerView(recycler)
    }

    fun configure(
        count: Int,
        newRatios: FloatArray,
        packages: List<String?>,
        customRatios: Boolean = false
    ) {
        cancelThreeFingerSwipeDemo(restore = false)
        val safeCount = count.coerceAtLeast(MIN_WINDOWS)
        maxWindows = safeCount
        scrollOffset = 0
        ratiosCustomized = customRatios
        fullscreenIndex = null
        items.forEach { item ->
            (item.binding.root.parent as? ViewGroup)?.removeView(item.binding.root)
            item.binding.appWindowHost.clearApp()
        }
        items.clear()
        packages
            .filterNotNull()
            .filter { it.isNotBlank() }
            .take((safeCount - 1).coerceAtLeast(0))
            .forEach { packageName ->
                addWindowItem(packageName)
            }
        addWindowItem(null)
        ratios = normalize(newRatios, items.size)
        updateQuickLaunchVisibility()
        windowAdapter.notifyDataSetChanged()
        updateOrientation()
        post {
            recycler.requestLayout()
            onWindowsChanged?.invoke()
        }
    }

    private fun addWindowItem(packageName: String?) {
        val binding = WindowAppBinding.inflate(
            LayoutInflater.from(context),
            recycler,
            false
        )
        val item = WindowItem(nextId++, binding, packageName)
        setupBinding(item)
        items.add(item)
        if (items.size > maxWindows) maxWindows = items.size
        updateQuickLaunchVisibility()
        windowAdapter.notifyItemInserted(items.lastIndex)
        AppLog.logI("WindowBoardView 添加窗口 index=${items.lastIndex} packageName=$packageName 窗口总数=${items.size}")
    }

    fun ensureEmptyWindow() {
        if (items.lastOrNull()?.binding?.appWindowHost?.currentPackageName == null) return
        reserveQuickWindowSlot()
    }

    fun reserveQuickWindowSlot(): Boolean {
        if (items.size >= maxWindows) maxWindows = items.size + 1
        addWindowItem(null)
        ratios = if (!ratiosCustomized &&
            ratios.all { kotlin.math.abs(it - ratios.first()) < 0.001f }
        ) {
            FloatArray(items.size) { 1f / items.size }
        } else {
            normalize(ratios, items.size)
        }
        applyDefaultRatioToEmptyWindow()
        updateOrientation()
        pendingGuideIndex = items.lastIndex
        recycler.requestLayout()
        onWindowsChanged?.invoke()
        return true
    }

    fun closeWindow(index: Int) {
        if (index !in items.indices) return
        if (items[index].binding.appWindowHost.currentPackageName == null) return
        cancelThreeFingerSwipeDemo(restore = true)
        removeWindowItem(index)
        if (items.none { it.binding.appWindowHost.currentPackageName == null }) {
            addWindowItem(null)
            pendingGuideIndex = items.lastIndex
        }
        ratios = if (!ratiosCustomized &&
            ratios.all { kotlin.math.abs(it - ratios.first()) < 0.001f }
        ) {
            FloatArray(items.size) { 1f / items.size }
        } else {
            normalize(ratios, items.size)
        }
        applyDefaultRatioToEmptyWindow()
        updateOrientation()
        recycler.requestLayout()
        recycler.invalidateItemDecorations()
        onWindowsChanged?.invoke()
    }

    private fun applyDefaultRatioToEmptyWindow() {
        if (items.isEmpty()) return
        if (items.last().binding.appWindowHost.currentPackageName != null) return
        ratios = normalize(ratios, items.size)
        if (!ratiosCustomized &&
            ratios.all { kotlin.math.abs(it - ratios.first()) < 0.001f }
        ) {
            return
        }
        val availableWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val availableHeight = (height - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()
        if (availableWidth <= 0f || availableHeight <= 0f) return
        // ratios 的定义域始终是“完整可用宽度”；布局时显示宽度还会乘以
        // windowHeightRatio，因此这里用完整 availableHeight 计算默认宽度对应的比例，
        // 空窗口变成有 APP 的窗口后才能得到与高度成比例的默认宽度。
        val defaultRatio = availableHeight * WindowLayoutSpec.DEFAULT_WIDTH_RATIO / availableWidth
        ratios[ratios.lastIndex] = defaultRatio.coerceAtLeast(0.02f)
    }

    fun normalizeEmptyWindows() {
        var keptEmpty = false
        for (index in items.indices.reversed()) {
            // 串行恢复时，尚未 launch 的窗口 currentPackageName 仍为空，
            // 但 item.packageName 已保存了待恢复包名，不能当作空窗口删除。
            val item = items[index]
            val empty = item.binding.appWindowHost.currentPackageName == null &&
                    item.packageName == null
            if (empty) {
                if (keptEmpty) {
                    removeWindowItem(index)
                } else {
                    keptEmpty = true
                }
            }
        }
        if (!keptEmpty) {
            addWindowItem(null)
        }
        ratios = if (!ratiosCustomized &&
            ratios.all { kotlin.math.abs(it - ratios.first()) < 0.001f }
        ) {
            FloatArray(items.size) { 1f / items.size }
        } else {
            normalize(ratios, items.size)
        }
        applyDefaultRatioToEmptyWindow()
        updateOrientation()
        recycler.requestLayout()
        onWindowsChanged?.invoke()
    }

    private fun removeWindowItem(index: Int) {
        if (index !in items.indices) return
        val item = items.removeAt(index)
        (item.binding.root.parent as? ViewGroup)?.removeView(item.binding.root)
        item.binding.appWindowHost.clearApp()
        if (index in ratios.indices) {
            ratios = ratios.filterIndexed { ratioIndex, _ -> ratioIndex != index }.toFloatArray()
        }
        updateQuickLaunchVisibility()
        windowAdapter.notifyItemRemoved(index)
        AppLog.logI("WindowBoardView 移除窗口 index=$index packageName=${item.packageName} 剩余窗口数=${items.size}")
    }

    fun setRatios(values: FloatArray, notify: Boolean = false) {
        val normalized = normalize(values, items.size)
        if (ratios.contentEquals(normalized)) {
            if (notify) onRatiosChanged?.invoke(ratios.copyOf(), true)
            return
        }
        ratios = normalized
        recycler.requestLayout()
        if (notify) onRatiosChanged?.invoke(ratios.copyOf(), true)
    }

    fun launchApp(index: Int, packageName: String, label: String? = null) {
        items.getOrNull(index)?.binding?.appWindowHost?.launchApp(packageName, label)
    }

    fun clearApp(index: Int) {
        items.getOrNull(index)?.binding?.appWindowHost?.clearApp()
    }

    fun packageNameAt(index: Int): String? =
        items.getOrNull(index)?.binding?.appWindowHost?.currentPackageName

    fun packageHintAt(index: Int): String? = items.getOrNull(index)?.packageName

    fun windowAt(index: Int): WindowAppBinding? = items.getOrNull(index)?.binding

    fun setFullscreen(index: Int?) {
        cancelThreeFingerSwipeDemo(restore = true)
        pageSnapAnimator?.cancel()
        pageSnapAnimator = null
        pageGestureActive = false
        fullscreenIndex = index?.takeIf { it in items.indices }
        AppLog.logI("WindowBoardView 设置全屏窗口 index=$fullscreenIndex")
        recycler.requestLayout()
        recycler.invalidateItemDecorations()
    }

    fun refreshSizes() {
        recycler.requestLayout()
    }

    /**
     * 操作栏隐藏时，把窗口板扩展出来的宽度补到右侧内边距里，
     * 让窗口只整体左移、尺寸保持不变，避免虚拟屏 resize 造成闪动。
     */
    fun applySidebarInset(hidden: Boolean, sidebarWidthPx: Int) {
        val basePadding = dp(4)
        val rightPadding = basePadding + if (hidden) sidebarWidthPx.coerceAtLeast(0) else 0
        if (recycler.paddingRight == rightPadding) return
        recycler.setPadding(
            recycler.paddingLeft,
            recycler.paddingTop,
            rightPadding,
            recycler.paddingBottom
        )
        recycler.requestLayout()
    }

    /**
     * 滚动面板，使目标窗口完整可见。实际偏移量会在下一次布局
     * 过程中、新窗口完成测量之后再确定。
     */
    fun scrollToWindow(index: Int) {
        if (index !in items.indices || fullscreenIndex != null) return
        pendingVisibleWindow = index
        recycler.requestLayout()
    }

    /**
     * 请求在下一次布局完成后检查指定窗口是否完整显示。
     * 不完整时会通过 [onWindowPartiallyVisible] 通知上层展示三指滑动引导。
     */
    fun requestWindowVisibilityGuideCheck(index: Int = items.lastIndex) {
        if (index !in items.indices) return
        pendingGuideIndex = index
        recycler.requestLayout()
    }

    /** 指定窗口当前是否完整显示在窗口板可视区域内。 */
    fun isWindowFullyVisible(index: Int): Boolean {
        if (fullscreenIndex != null) return true
        val start = pageStarts.getOrNull(index) ?: return false
        val width = pageWidths.getOrNull(index) ?: return false
        val left = start - scrollOffset
        return left >= 0 && left + width <= viewportWidth()
    }

    /** 窗口板当前是否还有可滚动空间（三指滑动引导是否仍有意义）。 */
    val hasScrollRoom: Boolean
        get() = canPage()

    /** 指定窗口被可视区域裁切掉的水平宽度（px）。 */
    private fun hiddenWidthOf(index: Int): Int {
        val start = pageStarts.getOrNull(index) ?: return 0
        val width = pageWidths.getOrNull(index) ?: return 0
        val left = start - scrollOffset
        val hiddenLeft = (-left).coerceAtLeast(0)
        val hiddenRight = (left + width - viewportWidth()).coerceAtLeast(0)
        return hiddenLeft + hiddenRight
    }

    /** 触摸点落在哪个窗口上；返回 -1 表示落在窗口之间的间隙或还没有完成布局。 */
    private fun windowIndexAt(x: Float): Int {
        if (items.isEmpty()) return -1
        fullscreenIndex?.let { return if (it in items.indices) it else -1 }
        if (pageStarts.size != items.size || pageWidths.size != items.size) return -1
        val localX = x - recycler.paddingLeft + scrollOffset + demoOffset
        for (index in items.indices) {
            val start = pageStarts[index].toFloat()
            val end = start + pageWidths[index].toFloat()
            if (localX >= start && localX <= end) return index
        }
        return -1
    }

    /**
     * 播放三指左右滑动演示：先用左滑图标展示窗口向左滑动，
     * 再切换右滑图标展示窗口向右滑动并回到原位。
     *
     * <p>窗口板已经滚到边界、真实偏移量无法继续变化时，剩余距离用
     * [demoOffset] 做临时视觉位移，保证“手指动、窗口列表也动”，
     * 演示结束后窗口内容回到原位。</p>
     */
    fun playThreeFingerSwipeDemo() {
        if (fullscreenIndex != null || items.isEmpty() || pageGestureActive) return
        cancelThreeFingerSwipeDemo(restore = true)
        if (pageStarts.isEmpty()) {
            // 还没有完成首次布局，窗口位置未知，等布局完成后再演示。
            recycler.requestLayout()
            return
        }

        val start = scrollOffset
        val maxOffset = maxScrollOffset()
        val desiredDistance = min(
            (viewportWidth() * 0.16f).roundToInt(),
            dp(140)
        ).coerceAtLeast(dp(48))
        val leftRoom = (maxOffset - start).coerceAtLeast(0)
        val rightRoom = start.coerceAtLeast(0)
        // 新窗口通常在右侧，优先演示左滑；左侧空间不足时再演示右滑。
        val leftFirst = leftRoom >= rightRoom
        val available = if (leftFirst) leftRoom else rightRoom
        // 真实可滚动距离写入 scrollOffset，超出边界的部分用临时视觉位移补齐。
        val realScroll = min(desiredDistance, available)
        val visualScroll = desiredDistance - realScroll
        val direction = if (leftFirst) 1 else -1
        val iconTravelX = (-direction * desiredDistance).toFloat()
        val firstIcon = if (leftFirst) {
            R.drawable.ic_three_finger_drag_left
        } else {
            R.drawable.ic_three_finger_drag_right
        }
        val secondIcon = if (leftFirst) {
            R.drawable.ic_three_finger_drag_right
        } else {
            R.drawable.ic_three_finger_drag_left
        }

        swipeDemoStartOffset = start
        swipeDemoIconRes = firstIcon
        swipeDemoIcon.setImageResource(firstIcon)
        swipeDemoIcon.translationX = 0f
        swipeDemoIcon.alpha = 0f
        swipeDemoIcon.visibility = View.VISIBLE
        swipeDemoIcon.bringToFront()
        swipeDemoIcon.animate().alpha(1f).setDuration(160L).start()
        AppLog.logI(
            "WindowBoardView 演示图标 visibility=${swipeDemoIcon.visibility} " +
                    "isShown=${swipeDemoIcon.isShown} alpha=${swipeDemoIcon.alpha} " +
                    "size=${swipeDemoIcon.width}x${swipeDemoIcon.height} " +
                    "index=${indexOfChild(swipeDemoIcon)}"
        )

        pageSnapAnimator?.cancel()
        pageSnapAnimator = null

        val animator = ValueAnimator.ofFloat(0f, 1f, 1f, 0f).apply {
            duration = THREE_FINGER_DEMO_DURATION_MS
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { animation ->
                val progress = animation.animatedValue as Float
                val moved = desiredDistance * progress
                val realPart = min(moved, realScroll.toFloat())
                scrollOffset = (start + direction * realPart)
                    .roundToInt()
                    .coerceIn(0, maxOffset)
                demoOffset = (direction * (moved - realPart)).roundToInt()
                swipeDemoIcon.translationX = iconTravelX * progress
                val icon = if (progress >= 0.999f) secondIcon else firstIcon
                if (icon != swipeDemoIconRes) {
                    swipeDemoIconRes = icon
                    swipeDemoIcon.setImageResource(icon)
                }
                recycler.requestLayout()

                deferWindowShadows()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (swipeDemoAnimator !== animation) return
                    swipeDemoAnimator = null
                    swipeDemoIcon.animate().cancel()
                    swipeDemoIcon.animate().alpha(0f).setDuration(180L).withEndAction {
                        swipeDemoIcon.visibility = View.GONE
                        swipeDemoIcon.alpha = 1f
                        swipeDemoIcon.translationX = 0f
                        swipeDemoIcon.setImageResource(R.drawable.ic_three_finger_drag_left)
                    }.start()
                    // 演示结束：真实滚动与临时视觉位移都回到原位。
                    scrollOffset = swipeDemoStartOffset
                    demoOffset = 0
                    recycler.requestLayout()

                    AppLog.logI(
                        "WindowBoardView 三指滑动演示结束 " +
                                "realScroll=$realScroll visualScroll=$visualScroll"
                    )
                }
            })
            start()
        }
        swipeDemoAnimator = animator
        AppLog.logI(
            "WindowBoardView 开始三指滑动演示 leftFirst=$leftFirst " +
                    "realScroll=$realScroll visualScroll=$visualScroll " +
                    "iconTravel=$iconTravelX"
        )
    }

    fun cancelThreeFingerSwipeDemo(restore: Boolean = true) {
        val hadDemo = swipeDemoAnimator != null || swipeDemoIcon.visibility == View.VISIBLE
        val startOffset = swipeDemoStartOffset
        val animator = swipeDemoAnimator
        swipeDemoAnimator = null
        animator?.cancel()
        swipeDemoIcon.animate().cancel()
        swipeDemoIcon.visibility = View.GONE
        swipeDemoIcon.alpha = 1f
        swipeDemoIcon.translationX = 0f
        val hadVisualOffset = demoOffset != 0
        demoOffset = 0
        if (restore && hadDemo) {
            scrollOffset = startOffset
        }
        // 演示期间窗口内容可能已经位移，复位后需要重新布局。
        if (hadVisualOffset || (restore && hadDemo)) {
            recycler.requestLayout()

        }
    }

    override fun onDetachedFromWindow() {
        cancelThreeFingerSwipeDemo(restore = false)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        var aspectRatiosChanged = false
        if (oldWidth > 0 && oldHeight > 0 && width > 0 && height > 0) {
            val wasLandscape = oldWidth > oldHeight
            val isLandscape = width > height
            if (wasLandscape != isLandscape) {
                // 窗口宽度按行高计算；方向变化后先按上一方向的真实像素宽度
                // 换算出新 ratios，保证同一张窗口卡片的宽高比不变。
                aspectRatiosChanged = preserveAspectRatiosAfterOrientationChange(width, height)
                if (lastTouchedWindowIndex in items.indices) {
                    pendingVisibleWindow = lastTouchedWindowIndex
                }
            }
        }
        updateOrientation()
        applyDefaultRatioToEmptyWindow()
        if (aspectRatiosChanged) {
            // 等空窗口默认比例也更新后再持久化，避免把上一方向的比例写回磁盘。
            AppLog.logI(
                "WindowBoardView 横竖屏切换保持窗口宽高比 ratios=${ratios.joinToString()}"
            )
            onAspectRatiosChanged?.invoke(ratios.copyOf())
        }
    }

    /**
     * 横竖屏切换时把旧布局中的窗口像素宽度按“新窗口高度 / 旧窗口高度”缩放，
     * 再反算出新的 ratios。这样每个窗口的 width / height 保持不变，不会因为
     * 屏幕变窄或变高而被压扁 / 拉长。
     *
     * @return 是否真的修改了 ratios。
     */
    private fun preserveAspectRatiosAfterOrientationChange(width: Int, height: Int): Boolean {
        val count = items.size
        if (count <= 0 || lastLaidOutWindowHeight <= 0) return false
        if (!hasExplicitRatios()) return false
        if (pageWidths.size != count) return false
        val availableHeight = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        val availableWidth = (width - recycler.paddingLeft - recycler.paddingRight)
            .coerceAtLeast(1)
        val windowHeight = (availableHeight * windowHeightRatio)
            .roundToInt()
            .coerceIn(1, availableHeight)
        if (windowHeight <= 0) return false
        val scale = windowHeight.toFloat() / lastLaidOutWindowHeight.toFloat()
        val ratioDomain = availableWidth * windowHeightRatio
        if (ratioDomain <= 0f) return false

        val updated = FloatArray(count) { index ->
            ratios.getOrElse(index) { 1f / count }.coerceAtLeast(0.02f)
        }
        val lastIsEmpty = items.last().binding.appWindowHost.currentPackageName == null
        for (index in 0 until count) {
            if (lastIsEmpty && index == count - 1) continue
            val oldWidth = pageWidths.getOrElse(index) { 0 }
            if (oldWidth <= 0) continue
            updated[index] = (oldWidth * scale / ratioDomain).coerceAtLeast(0.02f)
        }
        if (updated.contentEquals(ratios)) return false
        ratios = updated
        ratiosCustomized = true
        return true
    }

    private fun updateOrientation() {
        if (!orientationVertical) return
        orientationVertical = false
        recycler.requestLayout()
        recycler.invalidateItemDecorations()
    }

    private fun setResizeHighlight(active: Boolean) {
        val hint = context.getString(
            if (orientationVertical) {
                R.string.window_resize_hint_vertical
            } else {
                R.string.window_resize_hint_horizontal
            }
        )
        items.forEachIndexed { index, item ->
            val highlighted = active && index == resizingIndex
            showModeOverlay(item, if (highlighted) hint else null)
        }
    }

    private fun showModeOverlay(item: WindowItem, hint: String?) {
        item.binding.resizeOverlay.visibility = if (hint != null) View.VISIBLE else View.GONE
        item.binding.resizeOverlayHint.text = hint.orEmpty()
    }

    private fun activateResize(index: Int) {
        if (index < 0 || index >= items.size) return
        resizingIndex = index
        ratiosCustomized = true
        resizePendingIndex = -1
        val content = if (orientationVertical) {
            (recycler.height - recycler.paddingTop - recycler.paddingBottom).coerceAtLeast(1)
        } else {
            (recycler.width - recycler.paddingLeft - recycler.paddingRight).coerceAtLeast(1)
        }.toFloat()
        ratios = FloatArray(items.size) { position ->
            val child = recycler.findViewHolderForAdapterPosition(position)?.itemView
            val size = if (orientationVertical) child?.height ?: 0 else child?.width ?: 0
            // 窗口宽度同时受高度比例缩放，先把显示宽度换算回 ratios 的定义域。
            size / (content * windowHeightRatio).coerceAtLeast(1f)
        }
        if (ratios.sum() <= 0f) ratios = FloatArray(items.size) { 1f / items.size }
        resizeStartRatios = ratios.copyOf()
        items.getOrNull(index)?.binding?.appWindowHost?.setResizeDeferred(true)
        setResizeHighlight(true)
        AppLog.logI("WindowBoardView 窗口尺寸调整开始 index=$index vertical=$orientationVertical")
        recycler.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        recycler.invalidateItemDecorations()
    }

    private fun finishResize() {
        resizeLongPress?.let { recycler.removeCallbacks(it) }
        resizeLongPress = null
        if (resizingIndex >= 0) {
            val index = resizingIndex
            resizingIndex = -1
            setResizeHighlight(false)
            ratiosCustomized = true
            applyRatios()
            items.getOrNull(index)?.binding?.appWindowHost?.setResizeDeferred(false)
            onRatiosChanged?.invoke(ratios.copyOf(), true)
            AppLog.logI(
                "WindowBoardView 窗口尺寸调整结束 index=$index ratios=${ratios.joinToString()}"
            )
            recycler.invalidateItemDecorations()
        }
        resizePendingIndex = -1
    }

    private fun applyRatios() {
        recycler.requestLayout()
    }

    private fun setupBinding(item: WindowItem) {
        val binding = item.binding
        binding.appWindowHost.onAllAppsClick = {
            onAllAppsClick?.invoke(items.indexOf(item))
        }
        binding.appWindowHost.onQuickLaunchApp = { app ->
            onQuickLaunchApp?.invoke(items.indexOf(item), app)
        }
        binding.appWindowHost.onAppChanged = {
            item.packageName = binding.appWindowHost.currentPackageName
            if (item.packageName == null && item.landscape) {
                item.landscape = false
                binding.appWindowHost.setWindowLandscape(false)
                recycler.requestLayout()
            }
            updateDragHandleVisibility(item)
            recycler.invalidateItemDecorations()
            onAppChanged?.invoke(items.indexOf(item), binding)
        }
        binding.appWindowHost.onWindowOrientationChanged = { landscape ->
            val index = items.indexOf(item)
            if (index >= 0) {
                setWindowLandscape(index, landscape)
                scrollToWindow(index)
            }
        }
        updateDragHandleVisibility(item)
        binding.windowDragHandle.setOnClickListener {
            openWindowOptions(item)
        }
        bindDragHandleGestures(item)
    }

    private fun openWindowOptions(item: WindowItem) {
        AppLog.logI(
            "WindowBoardView 点击窗口拖动点 index=${items.indexOf(item)} " +
                    "packageName=${item.binding.appWindowHost.currentPackageName}"
        )
        onWindowClick?.invoke(items.indexOf(item), item.binding)
    }

    private fun startWindowDrag(item: WindowItem): Boolean {
        if (fullscreenIndex != null || dragging) return false
        val position = items.indexOf(item)
        if (isQuickLaunchIndex(position)) return false
        val holder = recycler.findViewHolderForAdapterPosition(position) ?: return false
        setDragging(true)
        itemTouchHelper.startDrag(holder)
        return true
    }

    /**
     * 窗口顶部三个点：
     * - 单击：打开窗口选项；
     * - 长按：拖动窗口调整位置；
     * - 左右滑动：让窗口内应用返回上一级。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun bindDragHandleGestures(item: WindowItem) {
        val handle = item.binding.windowDragHandle
        var swipeTriggered = false
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                swipeTriggered = false
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (!swipeTriggered) openWindowOptions(item)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                startWindowDrag(item)
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (swipeTriggered) return true
                val start = e1 ?: return false
                val totalX = e2.x - start.x
                val totalY = e2.y - start.y
                if (abs(totalX) >= dp(SWIPE_BACK_THRESHOLD_DP) &&
                    abs(totalX) > abs(totalY) * 1.5f
                ) {
                    swipeTriggered = true
                    triggerWindowBack(item)
                    return true
                }
                return false
            }
        })
        handle.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            true
        }
    }

    private fun triggerWindowBack(item: WindowItem) {
        val index = items.indexOf(item)
        AppLog.logI(
            "WindowBoardView 拖动点左右滑动返回 index=$index " +
                    "packageName=${item.binding.appWindowHost.currentPackageName}"
        )
        if (item.binding.appWindowHost.sendBackKey()) {
            recycler.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    private fun setDragging(value: Boolean) {
        dragging = value
        val hint = context.getString(R.string.window_reorder_hint)
        items.forEach { item ->
            showModeOverlay(item, if (value) hint else null)
        }
    }

    private fun persistOrder() {
        onOrderChanged?.invoke(items.map { it.binding.appWindowHost.currentPackageName })
    }

    private fun isQuickLaunchIndex(index: Int): Boolean =
        index == items.lastIndex &&
                items.getOrNull(index)?.binding?.appWindowHost?.currentPackageName == null

    /**
     * “猜你喜欢”只允许出现在最后一个固定窗口，其余新开窗口保持空白提示。
     */
    private fun updateQuickLaunchVisibility() {
        val lastIndex = items.lastIndex
        items.forEachIndexed { index, item ->
            item.binding.appWindowHost.setQuickLaunchEnabled(index == lastIndex)
        }
    }

    fun isWindowLandscape(index: Int): Boolean = items.getOrNull(index)?.landscape == true

    fun setWindowLandscape(index: Int, landscape: Boolean) {
        val item = items.getOrNull(index) ?: return
        val target = landscape && item.packageName != null && index != items.lastIndex
        if (item.landscape == target) return
        item.landscape = target
        item.binding.appWindowHost.setWindowLandscape(target)
        recycler.requestLayout()
        recycler.invalidateItemDecorations()
        AppLog.logI(
            "WindowBoardView 应用方向变化 index=$index landscape=$target " +
                    "packageName=${item.packageName}"
        )
    }

    fun enableWindowShadows() {
        if (windowShadowsEnabled) return
        windowShadowsEnabled = true
        recycler.invalidateItemDecorations()
    }

    private fun deferWindowShadows() {
        if (!windowShadowsEnabled) return
        removeCallbacks(showWindowShadowsRunnable)
        if (!windowShadowsSuspended) {
            windowShadowsSuspended = true
            recycler.invalidateItemDecorations()
        }
        postDelayed(showWindowShadowsRunnable, PAGE_SHADOW_DELAY_MS)
    }

    /** 窗口板滚动 / 演示位移后，磨砂玻璃需要按新的窗口位置重新裁剪。 */
    private fun invalidateWindowGlasses() {
        items.forEach { it.binding.windowGlass.invalidate() }
    }

    private fun updateDragHandleVisibility(item: WindowItem) {
        val empty = item.binding.appWindowHost.currentPackageName == null
        item.binding.windowDragHandle.visibility = if (empty) View.GONE else View.VISIBLE
        // 窗口不再叠加磨砂 / 半透明背景，直接完整展示应用画面。
        item.binding.root.setCardBackgroundColor(Color.TRANSPARENT)
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())
    private fun dpFloat(value: Float): Float = DisplayUtils.dip2pxF(value)

    private inner class WindowLayoutManager : RecyclerView.LayoutManager() {
        override fun generateDefaultLayoutParams(): RecyclerView.LayoutParams =
            RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.MATCH_PARENT
            )

        override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
            if (state.itemCount == 0) {
                detachAndScrapAttachedViews(recycler)
                return
            }
            val availableWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
            val availableHeight = (height - paddingTop - paddingBottom).coerceAtLeast(1)
            detachAndScrapAttachedViews(recycler)

            val targetIndex = fullscreenIndex
            if (targetIndex != null) {
                pendingGuideIndex = null
                if (targetIndex !in 0 until state.itemCount) return
                val view = recycler.getViewForPosition(targetIndex)
                addView(view)
                measureExact(view, availableWidth, availableHeight)
                layoutDecoratedWithMargins(
                    view,
                    paddingLeft,
                    paddingTop,
                    paddingLeft + availableWidth,
                    paddingTop + availableHeight
                )
                return
            }

            val normalized = normalize(ratios, state.itemCount)
            val uniform = normalized.all { kotlin.math.abs(it - normalized[0]) < 0.001f }
            val gap = dp(6)
            // 窗口高度由用户设置决定；宽度按同一个高度基准换算，保持宽高比。
            val windowHeight = (availableHeight * windowHeightRatio)
                .roundToInt()
                .coerceIn(1, availableHeight)
            val windowTop = paddingTop + (availableHeight - windowHeight) / 2
            val defaultWidth =
                (windowHeight * WindowLayoutSpec.DEFAULT_WIDTH_RATIO).roundToInt()
            val useDefaultWidths = uniform && !ratiosCustomized
            val maxWindowWidth = (windowHeight * WindowLayoutSpec.MAX_WIDTH_RATIO).toInt()
            val minWindowWidth = (windowHeight * WindowLayoutSpec.MIN_WIDTH_RATIO).toInt()
            val widths = IntArray(state.itemCount)
            val starts = IntArray(state.itemCount)
            var cursor = 0
            for (index in 0 until state.itemCount) {
                starts[index] = cursor
                val lastEmpty = index == state.itemCount - 1 &&
                        items.getOrNull(index)?.binding?.appWindowHost?.currentPackageName == null
                val portraitWidth = if (useDefaultWidths || lastEmpty) {
                    defaultWidth
                } else {
                    // ratios 保存的是“完整可用宽度”的比例；高度缩小时宽度也同步缩小，
                    // 这样用户调整窗口高度后每个窗口的宽高比保持不变。
                    (availableWidth * normalized[index] * windowHeightRatio)
                        .roundToInt()
                        .coerceIn(minWindowWidth, maxWindowWidth)
                }
                val landscape = !lastEmpty && items.getOrNull(index)?.landscape == true
                // 横屏时高度保持竖屏高度不变，宽度按竖屏比例倒置：
                // landscapeWidth / landscapeHeight = portraitHeight / portraitWidth
                widths[index] = if (landscape) {
                    val invertedWidth = (
                            windowHeight.toLong() * windowHeight /
                                    portraitWidth.coerceAtLeast(1)
                            ).toInt()
                    invertedWidth.coerceAtMost(availableWidth)
                } else {
                    portraitWidth
                }
                cursor += widths[index] + gap
            }
            pageStarts = starts
            pageWidths = widths
            lastLaidOutWindowHeight = windowHeight
            val contentEnd = if (state.itemCount > 0) {
                starts[state.itemCount - 1] + widths[state.itemCount - 1]
            } else {
                0
            }
            val maxOffset = (contentEnd - availableWidth).coerceAtLeast(0)
            val pendingWindow = pendingVisibleWindow
            if (pendingWindow != null) {
                if (pendingWindow in starts.indices) {
                    val start = starts[pendingWindow]
                    val width = widths[pendingWindow]
                    scrollOffset = when {
                        width >= availableWidth -> start
                        scrollOffset > start -> start
                        scrollOffset + availableWidth < start + width ->
                            start + width - availableWidth

                        else -> scrollOffset
                    }
                }
                pendingVisibleWindow = null
            }
            scrollOffset = scrollOffset.coerceIn(0, maxOffset)
            for (index in 0 until state.itemCount) {
                val view = recycler.getViewForPosition(index)
                addView(view)
                val childWidth = widths[index]
                val childHeight = windowHeight
                measureExact(view, childWidth, childHeight)
                val left = paddingLeft + starts[index] - scrollOffset - demoOffset
                val top = windowTop
                layoutDecoratedWithMargins(
                    view,
                    left,
                    top,
                    left + childWidth,
                    top + childHeight
                )
            }

            // 新增窗口在屏幕外或被裁切时，提示用户可用三指左右滑动查看。
            val guideIndex = pendingGuideIndex
            pendingGuideIndex = null
            val guideWidth = guideIndex?.let { pageWidths.getOrNull(it) }
            if (guideIndex != null &&
                guideIndex in items.indices &&
                guideWidth != null &&
                guideWidth <= viewportWidth() &&
                // 只露出几像素时窗口实际等同完整显示，提示和演示都会
                // 因为没有滚动空间而显得“窗口不动”，这里加最小隐藏宽度。
                hiddenWidthOf(guideIndex) >= dp(GUIDE_MIN_HIDDEN_DP)
            ) {
                post { onWindowPartiallyVisible?.invoke(guideIndex) }
            }

            // 滚动空间消失（例如窗口被关闭后已能全部显示）时通知上层收起引导。
            val hasRoom = maxOffset > 0
            if (hasRoom != lastScrollRoom) {
                lastScrollRoom = hasRoom
                post { onScrollRoomChanged?.invoke(hasRoom) }
            }
        }

        private fun measureExact(view: View, width: Int, height: Int) {
            view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
        }

        override fun canScrollVertically(): Boolean = false

        override fun canScrollHorizontally(): Boolean = false

        override fun scrollToPosition(position: Int) {
            requestLayout()
        }
    }

    private inner class WindowAdapter : RecyclerView.Adapter<WindowViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WindowViewHolder {
            val container = FrameLayout(parent.context).apply {
                clipChildren = false
                clipToPadding = false
            }
            container.layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.MATCH_PARENT
            )
            return WindowViewHolder(container)
        }

        override fun getItemCount(): Int = items.size

        override fun getItemId(position: Int): Long = items[position].id

        override fun onBindViewHolder(holder: WindowViewHolder, position: Int) {
            val item = items[position]
            val root = item.binding.root
            (root.parent as? ViewGroup)?.removeView(root)
            holder.container.removeAllViews()
            holder.container.addView(
                root,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            holder.container.layoutParams =
                (holder.container.layoutParams as? RecyclerView.LayoutParams
                    ?: RecyclerView.LayoutParams(0, 0))
        }

        fun moveItem(from: Int, to: Int) {
            val item = items.removeAt(from)
            items.add(to, item)
            if (from in ratios.indices && to in ratios.indices) {
                val ratio = ratios[from]
                if (from < to) {
                    for (index in from until to) ratios[index] = ratios[index + 1]
                } else if (from > to) {
                    for (index in from downTo to + 1) ratios[index] = ratios[index - 1]
                }
                ratios[to] = ratio
            }
            updateQuickLaunchVisibility()
            notifyItemMoved(from, to)
            recycler.requestLayout()
        }
    }

    private class WindowViewHolder(val container: FrameLayout) :
        RecyclerView.ViewHolder(container)

    private inner class DragCallback : ItemTouchHelper.Callback() {
        override fun isLongPressDragEnabled(): Boolean = false

        override fun getMovementFlags(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder
        ): Int {
            if (isQuickLaunchIndex(viewHolder.bindingAdapterPosition)) return 0
            val drag = if (orientationVertical) {
                ItemTouchHelper.UP or ItemTouchHelper.DOWN
            } else {
                ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
            }
            return makeMovementFlags(drag, 0)
        }

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder
        ): Boolean {
            val from = viewHolder.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
            if (isQuickLaunchIndex(from) || isQuickLaunchIndex(to)) return false
            windowAdapter.moveItem(from, to)
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                setDragging(true)
            } else if (actionState == ItemTouchHelper.ACTION_STATE_IDLE) {
                setDragging(false)
            }
        }

        override fun clearView(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder
        ) {
            super.clearView(recyclerView, viewHolder)
            setDragging(false)
            persistOrder()
            onRatiosChanged?.invoke(ratios.copyOf(), true)
            recycler.requestLayout()
        }
    }

    private inner class ResizeDecoration : RecyclerView.ItemDecoration() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val cardPath = Path()

        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            if (fullscreenIndex != null || parent.childCount == 0) return
            if (!windowShadowsEnabled || windowShadowsSuspended) return
            val radius = dpFloat(14f)
            val blur = dpFloat(5f)
            for (index in 0 until parent.childCount) {
                val child = parent.getChildAt(index) ?: continue
                val position = parent.getChildAdapterPosition(child)
                if (position == RecyclerView.NO_POSITION) continue
                val item = items.getOrNull(position) ?: continue
                if (item.binding.appWindowHost.currentPackageName == null) continue
                if (child.right <= 0 || child.left >= parent.width) continue
                val left = child.left.toFloat()
                val top = child.top.toFloat()
                val right = child.right.toFloat()
                val bottom = child.bottom.toFloat()
                cardPath.reset()
                cardPath.addRoundRect(
                    RectF(left, top, right, bottom),
                    radius,
                    radius,
                    Path.Direction.CW
                )
                c.save()
                c.clipOutPath(cardPath)
                for (step in SHADOW_STEPS downTo 1) {
                    val grow = blur * step / SHADOW_STEPS
                    shadowPaint.color = Color.BLACK
                    shadowPaint.alpha = SHADOW_ALPHA * (SHADOW_STEPS - step + 1) / SHADOW_STEPS
                    c.drawRoundRect(
                        RectF(left - grow, top - grow, right + grow, bottom + grow),
                        radius + grow,
                        radius + grow,
                        shadowPaint
                    )
                }
                c.restore()
            }
        }

        override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            if (fullscreenIndex != null || parent.childCount == 0) return
            val gap = dpFloat(6f)
            val length = min(
                (if (orientationVertical) parent.width else parent.height) * 0.32f,
                dpFloat(52f)
            )
            for (index in 0 until parent.childCount - 1) {
                val child = parent.getChildAt(index) ?: continue
                val position = parent.getChildAdapterPosition(child)
                if (position == RecyclerView.NO_POSITION) continue
                if (items.getOrNull(position)?.landscape == true) continue
                val active = resizingIndex == index
                if (active) {
                    paint.style = Paint.Style.FILL
                    paint.strokeWidth = dpFloat(1f)
                    paint.color = ContextCompat.getColor(context, R.color.accent_red)
                    paint.alpha = 255
                } else {
                    paint.style = Paint.Style.FILL
                    paint.strokeWidth = dpFloat(0.4f)
                    paint.color = ContextCompat.getColor(context, R.color.text_secondary)
                    paint.alpha = 255
                }
                val thickness = dpFloat(4f)
                if (orientationVertical) {
                    val x = parent.width / 2f
                    val y = (child.bottom + gap / 2f).coerceAtMost(parent.height - dpFloat(2f))
                    c.drawRoundRect(
                        RectF(
                            x - thickness / 2f,
                            y - length / 2f,
                            x + thickness / 2f,
                            y + length / 2f
                        ),
                        thickness / 2f,
                        thickness / 2f,
                        paint
                    )
                } else {
                    val x = (child.right + gap / 2f).coerceAtMost(parent.width - dpFloat(2f))
                    val y = (child.top + child.bottom) / 2f
                    c.drawRoundRect(
                        RectF(
                            x - thickness / 2f,
                            y - length / 2f,
                            x + thickness / 2f,
                            y + length / 2f
                        ),
                        thickness / 2f,
                        thickness / 2f,
                        paint
                    )
                }
            }
        }

        fun findResizeIndex(x: Float, y: Float): Int {
            if (fullscreenIndex != null) return -1
            val gap = dpFloat(6f)
            val hit = dpFloat(6f)
            val length = min(
                (if (orientationVertical) recycler.width else recycler.height) * 0.32f,
                dpFloat(52f)
            )
            for (index in 0 until recycler.childCount - 1) {
                val child = recycler.getChildAt(index) ?: continue
                val position = recycler.getChildAdapterPosition(child)
                if (position == RecyclerView.NO_POSITION) continue
                if (items.getOrNull(position)?.landscape == true) continue
                if (orientationVertical) {
                    val handleY =
                        (child.bottom + gap / 2f).coerceAtMost(recycler.height - dpFloat(2f))
                    if (abs(y - handleY) <= hit &&
                        abs(x - recycler.width / 2f) <= length / 2f
                    ) return index
                } else {
                    val handleX =
                        (child.right + gap / 2f).coerceAtMost(recycler.width - dpFloat(2f))
                    val handleY = (child.top + child.bottom) / 2f
                    if (abs(x - handleX) <= hit &&
                        abs(y - handleY) <= length / 2f
                    ) return index
                }
            }
            return -1
        }
    }

    private inner class ResizeTouchListener : RecyclerView.OnItemTouchListener {
        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            if (e.actionMasked != MotionEvent.ACTION_DOWN || dragging) return false
            val index = resizeDecoration.findResizeIndex(e.x, e.y)
            if (index < 0) return false
            resizePendingIndex = index
            resizeStartX = e.x
            resizeStartY = e.y
            val runnable = Runnable {
                if (resizePendingIndex == index) activateResize(index)
            }
            resizeLongPress = runnable
            rv.postDelayed(runnable, 420L)
            rv.parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (resizingIndex < 0) {
                        val dx = e.x - resizeStartX
                        val dy = e.y - resizeStartY
                        if (dx * dx + dy * dy > dpFloat(8f) * dpFloat(8f)) {
                            resizeLongPress?.let { rv.removeCallbacks(it) }
                            resizeLongPress = null
                            resizePendingIndex = -1
                        }
                        return
                    }
                    val available = if (orientationVertical) {
                        (rv.height - rv.paddingTop - rv.paddingBottom).coerceAtLeast(1)
                    } else {
                        (rv.width - rv.paddingLeft - rv.paddingRight).coerceAtLeast(1)
                    }.toFloat()
                    val delta = if (orientationVertical) e.y - resizeStartY else e.x - resizeStartX
                    val start = resizeStartRatios[resizingIndex]
                    val viewHeight = (rv.height - rv.paddingTop - rv.paddingBottom).toFloat()
                    val minRatio = (viewHeight * WindowLayoutSpec.MIN_WIDTH_RATIO) / available
                    val maxRatio = (viewHeight * WindowLayoutSpec.MAX_WIDTH_RATIO) / available
                    // ratios 以完整可用宽度为基准，显示宽度额外乘以高度比例。
                    val ratioBase = (available * windowHeightRatio).coerceAtLeast(1f)
                    ratios[resizingIndex] = (start + delta / ratioBase)
                        .coerceIn(minRatio, maxRatio.coerceAtLeast(minRatio))
                    recycler.requestLayout()
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    rv.parent?.requestDisallowInterceptTouchEvent(false)
                    finishResize()
                }
            }
        }

        override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit
    }

    private fun normalize(values: FloatArray, count: Int): FloatArray {
        val fallback = 1f / count.coerceAtLeast(1)
        val safe = FloatArray(count) { index ->
            values.getOrElse(index) { fallback }.coerceAtLeast(0.02f)
        }
        return safe
    }

    private companion object {
        const val MIN_WINDOWS = 3
        const val MIN_HORIZONTAL_WINDOW_WIDTH_DP = 260
        const val PAGE_SHADOW_DELAY_MS = 200L
        const val PAGE_SNAP_DURATION_MS = 220L
        const val THREE_FINGER_DEMO_DURATION_MS = 2400L
        const val SHADOW_STEPS = 6
        const val SHADOW_ALPHA = 9

        /** 顶部三个点左右滑动触发返回的最小水平距离（dp）。 */
        const val SWIPE_BACK_THRESHOLD_DP = 14

        /** 窗口被裁切超过该宽度（dp）才展示三指滑动引导，避免为几像素的边角弹提示。 */
        const val GUIDE_MIN_HIDDEN_DP = 12
    }
}
