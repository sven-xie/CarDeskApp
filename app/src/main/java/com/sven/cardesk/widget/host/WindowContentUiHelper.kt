package com.sven.cardesk.widget.host

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.View
import android.widget.LinearLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.databinding.ViewAppWindowContentBinding
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils
import com.sven.cardesk.widget.QuickLaunchAdapter

/**
 * 窗口内容层的 UI 状态管理。
 *
 * <p>只负责“窗口里显示什么”：加载态、空窗口占位、猜你喜欢、启动失败提示。
 * 不关心虚拟屏、启动流程和触摸注入，便于和 [AppLaunchCoordinator]、
 * [WindowDisplayController] 分开维护。</p>
 */
class WindowContentUiHelper(
    private val context: Context,
    private val hostView: View,
    val binding: ViewAppWindowContentBinding,
    private val onQuickLaunchApp: (AppInfo) -> Unit,
    private val onAllAppsClick: () -> Unit,
) {

    private val packageManager: PackageManager = context.packageManager
    private val quickLaunchAdapter = QuickLaunchAdapter(onClick = { app -> onQuickLaunchApp(app) })
    private var quickLaunchApps: List<AppInfo> = emptyList()
    private var quickLaunchEnabled = true

    /** 当前是否已经挂载了应用（用于区分“空窗口”和“应用内容”）。 */
    private var appBound = false

    /** 是否正在显示“应用打开中”的加载态。 */
    var launchInProgress = false
        private set

    /** 最近一次启动是否已经失败（失败页会隐藏猜你喜欢）。 */
    var appLaunchFailed = false
        private set

    /** 本次加载态开始的时间。 */
    var launchLoadingStartedAt = 0L
        private set

    /** 是否正在展示“窗口应用被系统强制休眠”的恢复提示。 */
    var isShowingSleepPrompt = false
        private set

    val textureView get() = binding.appTexture

    val isQuickLaunchEnabled: Boolean
        get() = quickLaunchEnabled

    init {
        binding.allAppsRow.defaultFocusHighlightEnabled = false
        binding.quickLaunchList.defaultFocusHighlightEnabled = false
        binding.appPlaceholder.defaultFocusHighlightEnabled = false
        binding.allAppsRow.setOnClickListener { onAllAppsClick() }
        binding.orderAssistantStatusBar.setOnClickListener {
            runCatching {
                val intent = Intent(context, SettingsActivity::class.java)
                // Activity 上下文直接压入当前任务栈，避免设置页被当成新任务；
                // 非 Activity 上下文才需要 NEW_TASK。
                if (context !is Activity) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }
        binding.quickLaunchList.layoutManager = LinearLayoutManager(
            context,
            RecyclerView.HORIZONTAL,
            false
        )
        binding.quickLaunchList.adapter = quickLaunchAdapter
        binding.quickLaunchList.itemAnimator = null
        binding.quickLaunchList.isNestedScrollingEnabled = false
    }

    // ------------------------------------------------------------------ 猜你喜欢

    fun setQuickLaunchApps(apps: List<AppInfo>) {
        binding.quickLaunchList.post {
            quickLaunchApps = apps.take(3)
            quickLaunchAdapter.submit(quickLaunchApps)
            updateQuickLaunchLayout()
        }
    }

    /**
     * 是否允许在空窗口中展示“猜你喜欢”。窗口板只对最后一个固定窗口开启，
     * 其余新开的空窗口只显示选择应用提示。
     */
    fun setQuickLaunchEnabled(enabled: Boolean) {
        if (quickLaunchEnabled == enabled) return
        quickLaunchEnabled = enabled
        if (!launchInProgress && !appBound && !appLaunchFailed && !isShowingSleepPrompt) {
            if (enabled) showQuickLaunch() else showEmptyWindowPlaceholder()
        }
    }

    fun updateQuickLaunchLayout() {
        // 应用正在打开时保持加载动画，尺寸变化 / 快捷应用刷新不得切回占位。
        if (launchInProgress) return
        if (isShowingSleepPrompt) return
        if (!appBound && !quickLaunchEnabled && !appLaunchFailed) {
            showEmptyWindowPlaceholder()
            return
        }
        val compact = hostView.height < DisplayUtils.dip2px(210f) ||
                hostView.width < DisplayUtils.dip2px(260f)
        val horizontalPadding = DisplayUtils.dip2px(if (compact) 8f else 24f)
        binding.appPlaceholder.setPadding(
            horizontalPadding,
            DisplayUtils.dip2px(if (compact) 6f else 24f),
            horizontalPadding,
            DisplayUtils.dip2px(if (compact) 6f else 24f)
        )
//        binding.quickLaunchTitle.visibility = if (compact) View.GONE else View.VISIBLE
        (binding.quickLaunchList.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            params.topMargin = DisplayUtils.dip2px(if (compact) 4f else 14f)
            binding.quickLaunchList.layoutParams = params
        }
        (binding.allAppsRow.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            params.topMargin = DisplayUtils.dip2px(if (compact) 16f else 30f)
            params.height = DisplayUtils.dip2px(if (compact) 38f else 44f)
            binding.allAppsRow.setPadding(
                DisplayUtils.dip2px(if (compact) 16f else 26f),
                0,
                DisplayUtils.dip2px(if (compact) 16f else 26f),
                0
            )
            binding.allAppsRow.layoutParams = params
        }

        if (appLaunchFailed) {
            binding.llLikeMaybeContainer.visibility = View.GONE
            binding.quickLaunchTitle.visibility = View.GONE
            binding.quickLaunchList.visibility = View.GONE
            binding.quickLaunchEmpty.visibility = View.GONE
            binding.allAppsRow.visibility = View.GONE
            return
        }
        binding.allAppsRow.visibility = View.GONE
        binding.placeholderAppIcon.visibility = View.GONE
        val empty = quickLaunchApps.isEmpty()
        if (empty) {
            // 没有可推荐应用时也保留“猜你想要”占位，避免空窗口看起来什么都没有。
            binding.llLikeMaybeContainer.visibility = View.VISIBLE
            binding.quickLaunchTitle.visibility = View.VISIBLE
            binding.quickLaunchList.visibility = View.GONE
            binding.quickLaunchEmpty.visibility = View.VISIBLE
            return
        }
        binding.llLikeMaybeContainer.visibility = View.VISIBLE
        binding.quickLaunchTitle.visibility = View.VISIBLE
        binding.quickLaunchList.visibility = View.VISIBLE
        binding.quickLaunchEmpty.visibility = View.GONE

        // 按“猜你喜欢”容器实际可用宽度分配 item，保证所有应用完整显示。
        val containerWidth = binding.llLikeMaybeContainer.width
        val availableWidth = (if (containerWidth > 0) {
            containerWidth
        } else {
            hostView.measuredWidth - horizontalPadding * 2
        }).coerceAtLeast(DisplayUtils.dip2px(20f))
        val count = quickLaunchApps.size.coerceAtLeast(1)
        val gap = DisplayUtils.dip2px(if (compact) 6f else 10f)
        val itemPadding = DisplayUtils.dip2px(if (compact) 4f else 6f)
        val cellWidth = ((availableWidth - gap * (count - 1)) / count)
            .coerceAtLeast(DisplayUtils.dip2px(24f))
        val iconByWidth = (cellWidth - itemPadding * 2).coerceAtLeast(DisplayUtils.dip2px(20f))
        // 垂直方向预留标题、间距等空间，避免列表超出窗口。
        val iconByHeight = (hostView.height * 0.22f).toInt()
            .coerceAtLeast(DisplayUtils.dip2px(24f))
        // 图标跟随窗口宽度自适应，但限制在 26–50dp；窗口足够宽时不再继续放大，
        // 避免“猜你想要”的 item 占满窗口、显得过大。
        val iconSize = minOf(iconByWidth, iconByHeight).coerceIn(
            DisplayUtils.dip2px(26f),
            DisplayUtils.dip2px(45f)
        )
        // item 宽度同样收紧到“图标 + 内边距”，再把整组应用水平居中，
        // 不再让每个 item 均分整行宽度。
        val itemWidth = minOf(cellWidth, iconSize + itemPadding * 2)
        val contentWidth = itemWidth * count + gap * (count - 1)
        val sidePadding = ((availableWidth - contentWidth) / 2).coerceAtLeast(0)
        if (binding.quickLaunchList.paddingLeft != sidePadding ||
            binding.quickLaunchList.paddingRight != sidePadding
        ) {
            binding.quickLaunchList.setPadding(sidePadding, 0, sidePadding, 0)
        }
        quickLaunchAdapter.updateMetrics(iconSize, itemWidth, itemPadding, gap)
    }

    // ------------------------------------------------------------------ 加载 / 占位

    /** 应用内容已经可见：只保留 TextureView，去掉所有占位。 */
    fun showAppContent() {
        hideSleepPrompt()
        appBound = true
        appLaunchFailed = false
        binding.appTexture.visibility = View.VISIBLE
        binding.appPlaceholder.visibility = View.GONE
        binding.placeholderStatus.visibility = View.GONE
        binding.placeholderAppIcon.visibility = View.GONE
    }

    /**
     * 显示“正在打开中”加载态。
     *
     * <p>打开第三方应用期间隐藏“猜你喜欢 / 全部应用”占位，只保留
     * TextureView 与加载动画，避免用户看到错误的应用选择占位。</p>
     */
    fun showLaunchLoading(startedAt: Long) {
        hideSleepPrompt()
        launchLoadingStartedAt = startedAt
        launchInProgress = true
        appBound = false
        appLaunchFailed = false
        binding.appTexture.visibility = View.VISIBLE
        binding.appPlaceholder.visibility = View.GONE
        binding.placeholderStatus.visibility = View.GONE
        binding.placeholderAppIcon.visibility = View.GONE
        binding.launchLoadingText.text = context.getString(R.string.window_opening)
        binding.launchLoading.visibility = View.VISIBLE
    }

    /** MySuperServer 断开后等待服务恢复的占位态。 */
    fun showWaitingForServer() {
        hideSleepPrompt()
        launchInProgress = true
        appBound = false
        appLaunchFailed = false
        binding.appTexture.visibility = View.VISIBLE
        binding.appPlaceholder.visibility = View.GONE
        binding.placeholderStatus.visibility = View.GONE
        binding.placeholderAppIcon.visibility = View.GONE
        binding.launchLoadingText.text = context.getString(R.string.window_waiting_server)
        binding.launchLoading.visibility = View.VISIBLE
    }

    fun hideLaunchLoading() {
        launchInProgress = false
        binding.launchLoading.visibility = View.GONE
    }

    fun showQuickLaunch() {
        hideSleepPrompt()
        hideLaunchLoading()
        appBound = false
        appLaunchFailed = false
        binding.appTexture.visibility = View.GONE
        binding.appPlaceholder.visibility = View.VISIBLE
        binding.appPlaceholder.isClickable = false
        binding.appPlaceholder.setOnClickListener(null)
        binding.placeholderStatus.visibility = View.GONE
        binding.placeholderAppIcon.visibility = View.GONE
        binding.allAppsRow.visibility = View.GONE
        binding.quickLaunchEmpty.visibility = View.GONE
        updateQuickLaunchLayout()
    }

    /**
     * 非最后一个窗口的空白状态：不展示“猜你喜欢”，只提示点击选择应用。
     */
    fun showEmptyWindowPlaceholder() {
        hideSleepPrompt()
        hideLaunchLoading()
        appBound = false
        appLaunchFailed = false
        binding.appTexture.visibility = View.GONE
        binding.appPlaceholder.visibility = View.VISIBLE
        binding.placeholderStatus.visibility = View.GONE
        binding.llLikeMaybeContainer.visibility = View.GONE
        binding.quickLaunchTitle.visibility = View.GONE
        binding.quickLaunchList.visibility = View.GONE
        binding.allAppsRow.visibility = View.GONE
        binding.appPlaceholder.isClickable = true
        binding.appPlaceholder.setOnClickListener { onAllAppsClick() }
    }

    /**
     * 展示“窗口应用被系统强制休眠”的提示和恢复按钮。
     *
     * <p>用户点击恢复后由调用方重新打开应用；提示本身不参与启动流程。</p>
     */
    fun showWindowSleeping(
        packageName: String,
        label: String?,
        onRecover: () -> Unit
    ) {
        hideSleepPrompt()
        hideLaunchLoading()
        appBound = false
        appLaunchFailed = false
        isShowingSleepPrompt = true
        binding.appTexture.visibility = View.GONE
        binding.appPlaceholder.visibility = View.VISIBLE
        binding.appPlaceholder.isClickable = true
        binding.appPlaceholder.setOnClickListener(null)
        binding.llLikeMaybeContainer.visibility = View.GONE
        binding.quickLaunchTitle.visibility = View.GONE
        binding.quickLaunchList.visibility = View.GONE
        binding.quickLaunchEmpty.visibility = View.GONE
        binding.allAppsRow.visibility = View.GONE
        showPlaceholderIcon(packageName)
        binding.placeholderStatus.text =
            context.getString(R.string.window_app_sleep_message)
        binding.placeholderStatus.visibility = View.VISIBLE
        binding.recoverWindowButton.visibility = View.VISIBLE
        binding.recoverWindowButton.setOnClickListener { onRecover() }
    }

    private fun hideSleepPrompt() {
        if (!isShowingSleepPrompt && binding.recoverWindowButton.visibility != View.VISIBLE) {
            return
        }
        isShowingSleepPrompt = false
        binding.recoverWindowButton.setOnClickListener(null)
        binding.recoverWindowButton.visibility = View.GONE
    }

    private fun showPlaceholderIcon(packageName: String) {
        val icon = runCatching {
            IconUtils.roundedForDisplay(
                context,
                packageManager.getApplicationIcon(packageName)
            )
        }.getOrNull()
        binding.placeholderAppIcon.setImageDrawable(icon)
        binding.placeholderAppIcon.imageTintList = null
        binding.placeholderAppIcon.visibility = if (icon != null) View.VISIBLE else View.GONE
    }

    /** 启动失败页：展示应用图标和失败原因，不再显示猜你喜欢。 */
    fun showLaunchError(packageName: String?, label: String?, titleRes: Int) {
        hideSleepPrompt()
        hideLaunchLoading()
        appBound = false
        appLaunchFailed = true
        binding.appTexture.visibility = View.GONE
        binding.appPlaceholder.visibility = View.VISIBLE
        binding.llLikeMaybeContainer.visibility = View.GONE
        binding.quickLaunchTitle.visibility = View.GONE
        binding.quickLaunchList.visibility = View.GONE
        binding.quickLaunchEmpty.visibility = View.GONE
        binding.allAppsRow.visibility = View.GONE
        val displayLabel = label
            ?: packageName?.let { resolveLabel(it) }
            ?: context.getString(R.string.window_empty_title)
        val icon = packageName?.let { pkg ->
            runCatching {
                IconUtils.roundedForDisplay(
                    context,
                    packageManager.getApplicationIcon(pkg)
                )
            }.getOrNull()
        }
        binding.placeholderAppIcon.setImageDrawable(icon)
        binding.placeholderAppIcon.imageTintList = null
        binding.placeholderAppIcon.visibility = if (icon != null) View.VISIBLE else View.GONE
        binding.placeholderStatus.text = context.getString(titleRes)
        binding.placeholderStatus.visibility = View.VISIBLE
    }

    private fun resolveLabel(packageName: String): String = runCatching {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)
}
