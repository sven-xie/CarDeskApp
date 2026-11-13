package com.sven.cardesk.ui.helper

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ViewFloatingAppBubbleBinding
import com.sven.cardesk.ui.MainActivity
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils
import kotlin.math.abs

/**
 * 桌面悬浮球。
 *
 * APP 完全退到后台（平板上显示的是系统桌面）时，通过全局 WindowManager
 * 悬浮窗显示一个 APP Logo 配色的圆形按钮：
 * - 默认出现在 Dock 最左侧 APP Logo 按钮的屏幕坐标；
 * - 支持拖动，松手后记忆位置，下次显示直接使用记忆坐标；
 * - 点击后隐藏悬浮球并回到 APP 首页；
 * - APP 重新回到前台时自动隐藏；
 * - 需要 SYSTEM_ALERT_WINDOW 权限，未授权时静默跳过。
 */
object AppFloatingBubble {

    private const val TAG = "AppFloatingBubble"
    private const val ANCHOR_UNSET = Int.MIN_VALUE
    private const val BLUR_RADIUS_DP = 22
    private const val SHOW_ANIMATION_MS = 200L
    private const val HIDE_ANIMATION_MS = 140L

    // 与 view_floating_app_bubble.xml 尺寸保持一致。
    private const val ROOT_WIDTH_DP = 84
    private const val ROOT_HEIGHT_DP = 90
    private const val BUTTON_WIDTH_DP = 60
    private const val BUTTON_LEFT_IN_ROOT_DP = 12
    private const val BUTTON_TOP_IN_ROOT_DP = 6

    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubble: ViewFloatingAppBubbleBinding? = null
    private var attached = false

    /** Dock 最左侧 APP Logo 的屏幕中心坐标，作为悬浮球的默认位置。 */
    @Volatile
    private var anchorX = ANCHOR_UNSET

    @Volatile
    private var anchorY = ANCHOR_UNSET

    /** 用户主动退出 APP 时置为 true，避免退出后又在桌面弹出悬浮球。 */
    @Volatile
    private var suppressed = false

    /** 由 MainActivity 在离开前台前更新 Dock Logo 的屏幕坐标。 */
    fun updateAnchor(x: Int, y: Int) {
        anchorX = x
        anchorY = y
    }

    fun show(context: Context) {
        val appContext = context.applicationContext
        runOnMain {
            if (suppressed || attached) return@runOnMain
            if (!DesktopPreferences(appContext).privacyAgreed) return@runOnMain
            if (!isDeviceInteractive(appContext)) return@runOnMain
            if (!Settings.canDrawOverlays(appContext)) {
                AppLog.logW("$TAG 未授予悬浮窗权限，跳过显示悬浮球")
                return@runOnMain
            }
            attach(appContext)
        }
    }

    fun hide() {
        runOnMain {
            val current = bubble ?: return@runOnMain
            bubble = null
            if (!attached) {
                removeView(current)
                return@runOnMain
            }
            attached = false
            current.root.animate().cancel()
            current.root.animate()
                .alpha(0f)
                .scaleX(0.85f)
                .scaleY(0.85f)
                .setDuration(HIDE_ANIMATION_MS)
                .withEndAction { removeView(current) }
                .start()
            AppLog.logI("$TAG 隐藏悬浮球")
        }
    }

    /** 主动退出 APP 时调用：立即移除悬浮球并禁止再次自动弹出。 */
    fun suppress() {
        suppressed = true
        hide()
    }

    /** APP 回到前台时恢复自动弹出能力。 */
    fun allow() {
        suppressed = false
    }

    private fun attach(context: Context) {
        val windowManager =
            context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (windowManager == null) {
            AppLog.logW("$TAG 无法获取 WindowManager")
            return
        }
        val inflated = ViewFloatingAppBubbleBinding.inflate(LayoutInflater.from(context))
        ContextCompat.getDrawable(context, R.mipmap.ic_launcher)?.let { drawable ->
            val logoSize = DisplayUtils.dip2pxF(35f)
            inflated.floatingBubbleLogo.setImageDrawable(
                IconUtils.rounded(context, drawable, logoSize * 0.24f)
            )
        }
        val position = resolvePosition(context)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = position.first
            y = position.second
            title = TAG
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // 系统支持时叠加窗口级毛玻璃，进一步提升磨玻璃质感；
                // 不支持或厂商裁剪时由背景 drawable 兜底。
                flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                runCatching {
                    setBlurBehindRadius(DisplayUtils.dip2px(BLUR_RADIUS_DP.toFloat()))
                }
            }
        }

        val added = runCatching { windowManager.addView(inflated.root, params) }
            .onFailure { AppLog.logW("$TAG 添加悬浮球失败：${it.message}") }
            .isSuccess
        if (!added) return

        bubble = inflated
        attached = true
        inflated.floatingBubbleButton.setOnClickListener {
            if (bubble !== inflated) return@setOnClickListener
            AppLog.logI("$TAG 点击悬浮球，返回 APP 首页")
            hide()
            openHome(context)
        }
        setupTouch(context, inflated, params, windowManager)
        inflated.root.alpha = 0f
        inflated.root.scaleX = 0.85f
        inflated.root.scaleY = 0.85f
        inflated.root.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(SHOW_ANIMATION_MS)
            .start()
        AppLog.logI("$TAG 显示悬浮球：x=${params.x} y=${params.y}")
    }

    /**
     * 悬浮球触摸：短按回 APP 首页，超过触摸阈值的移动视为拖动；
     * 拖动结束后把窗口左上角坐标写入缓存。
     */
    private fun setupTouch(
        context: Context,
        binding: ViewFloatingAppBubbleBinding,
        params: WindowManager.LayoutParams,
        windowManager: WindowManager
    ) {
        val preferences = DesktopPreferences(context)
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false

        binding.floatingBubbleButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    view.isPressed = true
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging &&
                        (abs(dx) > touchSlop || abs(dy) > touchSlop)
                    ) {
                        dragging = true
                    }
                    if (dragging) {
                        val clamped = clampPosition(context, startX + dx.toInt(), startY + dy.toInt())
                        params.x = clamped.first
                        params.y = clamped.second
                        runCatching { windowManager.updateViewLayout(binding.root, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    if (dragging) {
                        preferences.setFloatingBubblePosition(params.x, params.y)
                        AppLog.logI("$TAG 悬浮球位置已记忆：x=${params.x} y=${params.y}")
                    } else {
                        view.performClick()
                    }
                    dragging = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    if (dragging) {
                        preferences.setFloatingBubblePosition(params.x, params.y)
                    }
                    dragging = false
                    true
                }

                else -> false
            }
        }
    }

    /** 优先使用记忆位置；没有记忆时对齐 Dock 最左侧 APP Logo。 */
    private fun resolvePosition(context: Context): Pair<Int, Int> {
        val saved = DesktopPreferences(context).floatingBubblePosition()
        if (saved != null) {
            return clampPosition(context, saved.first, saved.second)
        }
        val anchorCenterX = anchorX
        val anchorCenterY = anchorY
        if (anchorCenterX != ANCHOR_UNSET && anchorCenterY != ANCHOR_UNSET) {
            val buttonCenterX = DisplayUtils.dip2px(
                (BUTTON_LEFT_IN_ROOT_DP + BUTTON_WIDTH_DP / 2f)
            )
            val buttonCenterY = DisplayUtils.dip2px(
                (BUTTON_TOP_IN_ROOT_DP + BUTTON_WIDTH_DP / 2f).toFloat()
            )
            return clampPosition(
                context,
                anchorCenterX - buttonCenterX,
                anchorCenterY - buttonCenterY
            )
        }
        // 没有 Dock 坐标时的兜底：屏幕右侧居中。
        val metrics = context.resources.displayMetrics
        val rootWidth = DisplayUtils.dip2px(ROOT_WIDTH_DP.toFloat())
        val rootHeight = DisplayUtils.dip2px(ROOT_HEIGHT_DP.toFloat())
        return clampPosition(
            context,
            metrics.widthPixels - rootWidth - DisplayUtils.dip2px(18f),
            (metrics.heightPixels - rootHeight) / 2
        )
    }

    /** 以悬浮球按钮本身为边界做屏幕内约束，允许阴影在屏幕边缘被裁剪。 */
    private fun clampPosition(context: Context, x: Int, y: Int): Pair<Int, Int> {
        val metrics = context.resources.displayMetrics
        val buttonSize = DisplayUtils.dip2px(BUTTON_WIDTH_DP.toFloat())
        val buttonLeft = DisplayUtils.dip2px(BUTTON_LEFT_IN_ROOT_DP.toFloat())
        val buttonTop = DisplayUtils.dip2px(BUTTON_TOP_IN_ROOT_DP.toFloat())
        val minX = -buttonLeft
        val maxX = metrics.widthPixels - buttonLeft - buttonSize
        val minY = -buttonTop
        val maxY = metrics.heightPixels - buttonTop - buttonSize
        return x.coerceIn(minX, maxX) to y.coerceIn(minY, maxY)
    }

    private fun removeView(binding: ViewFloatingAppBubbleBinding) {
        val windowManager = binding.root.context
            .getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { windowManager?.removeView(binding.root) }
    }

    private fun openHome(context: Context) {
        AppLog.logI("$TAG 拉回 APP 任务并打开首页")
        // 先把 APP 任务整体拉回前台，再以 singleTask 首页清掉其上方的设置页等页面。
        val activityManager = context.getSystemService(ActivityManager::class.java)
        val taskId = runCatching {
            activityManager?.appTasks?.firstOrNull()?.taskInfo?.id
        }.getOrNull()
        if (taskId != null) {
            runCatching { activityManager?.moveTaskToFront(taskId, 0) }
                .onFailure { AppLog.logW("$TAG 拉回 APP 任务失败：${it.message}") }
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }
        runCatching { context.startActivity(intent) }
            .onFailure { AppLog.logW("$TAG 打开 APP 首页失败：${it.message}") }
    }

    /** 锁屏或息屏时不需要悬浮球。 */
    private fun isDeviceInteractive(context: Context): Boolean {
        val powerManager = context.getSystemService(PowerManager::class.java)
        if (powerManager?.isInteractive == false) return false
        val keyguardManager = context.getSystemService(KeyguardManager::class.java)
        return keyguardManager?.isKeyguardLocked != true
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
