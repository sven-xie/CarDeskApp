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
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ViewFloatingAppBubbleBinding
import com.sven.cardesk.ui.MainActivity
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils

/**
 * 桌面悬浮球。
 *
 * APP 完全退到后台（平板上显示的是系统桌面）时，通过全局 WindowManager
 * 悬浮窗显示一个磨玻璃质感的圆形 APP Logo 按钮：
 * - 点击后隐藏悬浮球并回到 APP 首页；
 * - APP 重新回到前台时自动隐藏；
 * - 需要 SYSTEM_ALERT_WINDOW 权限，未授权时静默跳过。
 */
object AppFloatingBubble {

    private const val TAG = "AppFloatingBubble"
    private const val EDGE_MARGIN_DP = 18
    private const val BLUR_RADIUS_DP = 22
    private const val SHOW_ANIMATION_MS = 200L
    private const val HIDE_ANIMATION_MS = 140L

    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubble: ViewFloatingAppBubbleBinding? = null
    private var attached = false

    /** 用户主动退出 APP 时置为 true，避免退出后又在桌面弹出悬浮球。 */
    @Volatile
    private var suppressed = false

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
            val logoSize = DisplayUtils.dip2pxF(36f)
            inflated.floatingBubbleLogo.setImageDrawable(
                IconUtils.rounded(context, drawable, logoSize * 0.24f)
            )
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = DisplayUtils.dip2px(EDGE_MARGIN_DP.toFloat())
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
            AppLog.logI("$TAG 点击悬浮球，返回 APP 首页")
            hide()
            openHome(context)
        }
        inflated.root.alpha = 0f
        inflated.root.scaleX = 0.85f
        inflated.root.scaleY = 0.85f
        inflated.root.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(SHOW_ANIMATION_MS)
            .start()
        AppLog.logI("$TAG 显示悬浮球")
    }

    private fun removeView(binding: ViewFloatingAppBubbleBinding) {
        val windowManager = binding.root.context
            .getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { windowManager?.removeView(binding.root) }
    }

    private fun openHome(context: Context) {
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
