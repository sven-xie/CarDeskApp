package com.sven.cardesk.dialog

import android.app.Dialog
import android.content.DialogInterface
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.method.LinkMovementMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import androidx.fragment.app.DialogFragment
import com.sven.cardesk.R
import com.sven.cardesk.databinding.DialogAppConfirmBinding
import kotlin.math.min

/**
 * 全局提示弹窗。
 *
 * 全屏透明容器 + 居中卡片，支持：
 * - 自定义宽高、背景色；
 * - 点击外部 / 返回键是否关闭；
 * - 一个或两个按钮，文案为空时自动隐藏；
 * - 正文支持 Spannable / 超链接，内容过长自动滚动；
 * - 可通过 [AppDialogManager.showCustom] 注入自定义内容（列表、输入框等）。
 */
class AppDialogFragment : DialogFragment() {

    private var _binding: DialogAppConfirmBinding? = null
    private val binding: DialogAppConfirmBinding
        get() = _binding ?: error("AppDialogFragment view is not created")

    val dialogToken: String
        get() = requireArguments().getString(ARG_TOKEN).orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = requireArguments().getBoolean(ARG_DISMISS_ON_BACK, true)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        return Dialog(requireContext(), R.style.Theme_MyCarDesk_Dialog)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogAppConfirmBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = requireArguments()
        val title = args.getCharSequence(ARG_TITLE)
        val message = args.getCharSequence(ARG_MESSAGE)
        val cancelText = args.getCharSequence(ARG_CANCEL_TEXT)
        val confirmText = args.getCharSequence(ARG_CONFIRM_TEXT)
        val dismissOnTouchOutside = args.getBoolean(ARG_DISMISS_ON_TOUCH_OUTSIDE, true)
        val backgroundColor = args.getInt(ARG_BACKGROUND_COLOR, 0)

        applySize(
            widthDp = args.getInt(ARG_WIDTH_DP, 0),
            heightDp = args.getInt(ARG_HEIGHT_DP, 0)
        )
        applyBackground(backgroundColor)
        bindTexts(title, message)
        bindButtons(cancelText, confirmText)
        bindCustomContent()

        binding.appDialogRoot.setOnClickListener {
            if (dismissOnTouchOutside) {
                dismissAllowingStateLoss()
            }
        }
        binding.appDialogCard.setOnClickListener { }
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.5f)
        }
        // 全屏窗口下点击外部由根布局处理，避免系统默认的 outside 判定失效。
        dialog?.setCanceledOnTouchOutside(false)
        syncSystemBarsWithHost()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (_binding == null) return
        val args = requireArguments()
        applySize(
            widthDp = args.getInt(ARG_WIDTH_DP, 0),
            heightDp = args.getInt(ARG_HEIGHT_DP, 0)
        )
        syncSystemBarsWithHost()
    }

    /**
     * 弹窗是独立的 Window，不会自动继承 Activity 的沉浸式状态。
     * 这里同步宿主的系统栏可见性，避免全屏 Activity 弹出弹窗时状态栏突然出现。
     */
    private fun syncSystemBarsWithHost() {
        val hostActivity = activity ?: return
        val dialogWindow = dialog?.window ?: return
        val hostWindow = hostActivity.window

        WindowCompat.setDecorFitsSystemWindows(dialogWindow, false)
        // 与宿主保持相同的状态栏 / 导航栏底色。
        dialogWindow.statusBarColor = hostWindow.statusBarColor
        dialogWindow.navigationBarColor = hostWindow.navigationBarColor

        val dialogController =
            WindowCompat.getInsetsController(dialogWindow, dialogWindow.decorView)
        dialogController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        val hostInsets = ViewCompat.getRootWindowInsets(hostWindow.decorView)
        if (hostInsets == null) {
            // 拿不到宿主 insets 时，直接复制宿主的沉浸式标记作为兜底。
            dialogWindow.decorView.systemUiVisibility =
                hostWindow.decorView.systemUiVisibility
            return
        }
        if (hostInsets.isVisible(WindowInsetsCompat.Type.statusBars())) {
            dialogController.show(WindowInsetsCompat.Type.statusBars())
        } else {
            dialogController.hide(WindowInsetsCompat.Type.statusBars())
        }
        if (hostInsets.isVisible(WindowInsetsCompat.Type.navigationBars())) {
            dialogController.show(WindowInsetsCompat.Type.navigationBars())
        } else {
            dialogController.hide(WindowInsetsCompat.Type.navigationBars())
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        AppDialogManager.onDialogDismissed(dialogToken)
    }

    // ---------------------------------------------------------------- 布局与样式

    private fun applySize(widthDp: Int, heightDp: Int) {
        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels
        val screenHeight = metrics.heightPixels
        val horizontalMargin = dp(24)
        val verticalMargin = dp(24)

        val defaultMaxWidth = min(dp(620), (screenWidth * 0.75f).toInt())
        val width = when {
            widthDp > 0 -> dp(widthDp)
            else -> defaultMaxWidth
        }.coerceIn(dp(180), (screenWidth - horizontalMargin * 2).coerceAtLeast(dp(180)))

        val card = binding.appDialogCard
        val cardParams = card.layoutParams
        cardParams.width = width
        if (heightDp > 0) {
            cardParams.height = dp(heightDp)
                .coerceIn(dp(120), (screenHeight - verticalMargin * 2).coerceAtLeast(dp(120)))
            val containerParams = binding.appDialogContainer.layoutParams
            containerParams.height = ViewGroup.LayoutParams.MATCH_PARENT
            binding.appDialogContainer.layoutParams = containerParams
            binding.appDialogMessageScroll.layoutParams =
                (binding.appDialogMessageScroll.layoutParams as LinearLayout.LayoutParams).apply {
                    height = 0
                    weight = 1f
                }
        } else {
            cardParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
            binding.appDialogMessageScroll.maxHeight = (screenHeight * 0.72f).toInt()
            // 平板高度较小时，标题 + 正文 + 自定义内容 + 按钮可能超出屏幕，
            // 布局完成后按剩余空间重新限制正文滚动区，保证底部按钮始终可见。
            binding.appDialogCard.doOnLayout {
                val availableHeight = binding.appDialogRoot.height.takeIf { it > 0 }
                    ?: screenHeight
                clampAutoHeightToScreen(availableHeight, verticalMargin)
            }
        }
        card.layoutParams = cardParams
    }

    /**
     * 自动高度模式下，把正文滚动区高度限制在「可用高度 - 其他固定内容高度」内，
     * 避免按钮被挤出屏幕。
     */
    private fun clampAutoHeightToScreen(availableHeight: Int, verticalMargin: Int) {
        if (_binding == null) return
        val scroll = binding.appDialogMessageScroll
        if (scroll.visibility != View.VISIBLE) return
        val container = binding.appDialogContainer

        var fixedHeight = container.paddingTop + container.paddingBottom
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            if (child === scroll || child.visibility == View.GONE) continue
            val params = child.layoutParams as? LinearLayout.LayoutParams
            fixedHeight += child.measuredHeight +
                    (params?.topMargin ?: 0) + (params?.bottomMargin ?: 0)
        }
        // 滚动区自身的外边距也要计入固定高度。
        (scroll.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            fixedHeight += params.topMargin + params.bottomMargin
        }

        val maxCardHeight = (availableHeight - verticalMargin * 2).coerceAtLeast(dp(120))
        val maxMessageHeight = (maxCardHeight - fixedHeight).coerceAtLeast(dp(48))
        if (maxMessageHeight < scroll.maxHeight) {
            scroll.maxHeight = maxMessageHeight
        }
    }

    private fun applyBackground(@ColorInt backgroundColor: Int) {
        val resolved = if (backgroundColor != 0) {
            backgroundColor
        } else {
            ContextCompat.getColor(requireContext(), R.color.card_surface)
        }
        val dark = ColorUtils.calculateLuminance(resolved) < 0.5
        binding.appDialogCard.setCardBackgroundColor(resolved)
        binding.appDialogTitle.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (dark) R.color.white else R.color.text_primary
            )
        )
        binding.appDialogMessage.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (dark) R.color.white_70 else R.color.text_secondary
            )
        )
        binding.appDialogCancel.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (dark) R.color.white else R.color.text_primary
            )
        )
        binding.appDialogCancel.strokeColor = ContextCompat.getColorStateList(
            requireContext(),
            if (dark) R.color.white_30 else R.color.card_stroke
        )
    }

    private fun bindTexts(title: CharSequence?, message: CharSequence?) {
        val titleVisible = !title.isNullOrEmpty()
        binding.appDialogTitle.visibility = if (titleVisible) View.VISIBLE else View.GONE
        if (titleVisible) {
            binding.appDialogTitle.text = title
        }

        val messageVisible = !message.isNullOrEmpty()
        binding.appDialogMessageScroll.visibility =
            if (messageVisible) View.VISIBLE else View.GONE
        if (messageVisible) {
            binding.appDialogMessage.text = message
            binding.appDialogMessage.movementMethod = LinkMovementMethod.getInstance()
        }

        val messageParams =
            binding.appDialogMessageScroll.layoutParams as LinearLayout.LayoutParams
        messageParams.topMargin = if (titleVisible) dp(14) else 0
        binding.appDialogMessageScroll.layoutParams = messageParams
    }

    private fun bindButtons(cancelText: CharSequence?, confirmText: CharSequence?) {
        val cancelVisible = !cancelText.isNullOrEmpty()
        val confirmVisible = !confirmText.isNullOrEmpty()
        val buttonHeight = dp(44)

        binding.appDialogCancel.visibility = if (cancelVisible) View.VISIBLE else View.GONE
        binding.appDialogConfirm.visibility = if (confirmVisible) View.VISIBLE else View.GONE

        if (cancelVisible) {
            binding.appDialogCancel.text = cancelText
            binding.appDialogCancel.setOnClickListener {
                AppDialogManager.onDialogCancel(dialogToken)
                dismissAllowingStateLoss()
            }
        }
        if (confirmVisible) {
            binding.appDialogConfirm.text = confirmText
            binding.appDialogConfirm.setOnClickListener {
                AppDialogManager.onDialogConfirm(dialogToken)
                dismissAllowingStateLoss()
            }
        }

        when {
            cancelVisible && confirmVisible -> {
                binding.appDialogButtons.visibility = View.VISIBLE
                binding.appDialogCancel.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    buttonHeight
                )
                binding.appDialogConfirm.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    buttonHeight
                ).apply { marginStart = dp(10) }
            }

            cancelVisible -> {
                binding.appDialogButtons.visibility = View.VISIBLE
                binding.appDialogCancel.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    buttonHeight
                )
            }

            confirmVisible -> {
                binding.appDialogButtons.visibility = View.VISIBLE
                binding.appDialogConfirm.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    buttonHeight
                )
            }

            else -> {
                binding.appDialogButtons.visibility = View.GONE
            }
        }
    }

    private fun bindCustomContent() {
        val content = AppDialogManager.obtainContentView(
            dialogToken,
            layoutInflater,
            binding.appDialogContent
        ) ?: return
        binding.appDialogContent.addView(
            content,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        binding.appDialogContent.visibility = View.VISIBLE
        val params = binding.appDialogContent.layoutParams as LinearLayout.LayoutParams
        val hasText = binding.appDialogTitle.visibility == View.VISIBLE ||
                binding.appDialogMessageScroll.visibility == View.VISIBLE
        params.topMargin = if (hasText) dp(14) else 0
        binding.appDialogContent.layoutParams = params
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        internal const val ARG_TITLE = "title"
        internal const val ARG_MESSAGE = "message"
        internal const val ARG_CANCEL_TEXT = "cancelText"
        internal const val ARG_CONFIRM_TEXT = "confirmText"
        internal const val ARG_WIDTH_DP = "widthDp"
        internal const val ARG_HEIGHT_DP = "heightDp"
        internal const val ARG_BACKGROUND_COLOR = "backgroundColor"
        internal const val ARG_DISMISS_ON_TOUCH_OUTSIDE = "dismissOnTouchOutside"
        internal const val ARG_DISMISS_ON_BACK = "dismissOnBack"
        internal const val ARG_TOKEN = "token"

        fun newInstance(config: AppDialogConfig, token: String): AppDialogFragment {
            val fragment = AppDialogFragment()
            fragment.arguments = Bundle().apply {
                putCharSequence(ARG_TITLE, config.title)
                putCharSequence(ARG_MESSAGE, config.message)
                putCharSequence(ARG_CANCEL_TEXT, config.cancelText)
                putCharSequence(ARG_CONFIRM_TEXT, config.confirmText)
                putInt(ARG_WIDTH_DP, config.widthDp)
                putInt(ARG_HEIGHT_DP, config.heightDp)
                putInt(ARG_BACKGROUND_COLOR, config.backgroundColor)
                putBoolean(ARG_DISMISS_ON_TOUCH_OUTSIDE, config.dismissOnTouchOutside)
                putBoolean(ARG_DISMISS_ON_BACK, config.dismissOnBack)
                putString(ARG_TOKEN, token)
            }
            return fragment
        }
    }
}
