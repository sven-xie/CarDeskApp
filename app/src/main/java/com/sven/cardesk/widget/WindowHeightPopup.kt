package com.sven.cardesk.widget

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.databinding.DialogWindowHeightAdjustBinding
import kotlin.math.roundToInt

/**
 * 窗口高度调节浮层。
 *
 * <p>全屏显示并隐藏系统状态栏；屏幕左侧显示竖向滑杆，拖动时只做窗口尺寸预览，
 * 点击“确认”后才回调 [onConfirm] 生效并缓存，点击“取消”/返回键 / 页面 onPause
 * 回调 [onCancel] 恢复打开前的高度。</p>
 */
class WindowHeightPopup(
    private val context: Context,
    initialRatio: Float,
    private val onPreview: (Float) -> Unit,
    private val onConfirm: (Float) -> Unit,
    private val onCancel: () -> Unit,
    private val onDismissed: () -> Unit
) {

    private var dialog: Dialog? = null
    private var finished = false
    private var ratio = initialRatio.coerceIn(
        WindowLayoutSpec.MIN_HEIGHT_RATIO,
        WindowLayoutSpec.MAX_HEIGHT_RATIO
    )

    fun show() {
        if (dialog != null) return
        val binding = DialogWindowHeightAdjustBinding.inflate(LayoutInflater.from(context))

        binding.windowHeightSlider.setRange(
            WindowLayoutSpec.MIN_HEIGHT_RATIO,
            WindowLayoutSpec.MAX_HEIGHT_RATIO
        )
        binding.windowHeightSlider.setRatio(ratio)
        binding.windowHeightSlider.onRatioChanged = { value ->
            ratio = value
            onPreview(value)
            updateValueText(binding)
        }
        updateValueText(binding)

        binding.windowHeightConfirm.setOnClickListener { confirm() }
        binding.windowHeightCancel.setOnClickListener { cancel() }

        val popup = Dialog(context, R.style.Theme_MyCarDesk_Dialog_Fullscreen)
        popup.setContentView(binding.root)
        popup.setCancelable(true)
        popup.setCanceledOnTouchOutside(false)
        popup.setOnCancelListener { cancel() }
        popup.setOnDismissListener {
            if (!finished) {
                finished = true
                onCancel()
            }
            dialog = null
            onDismissed()
        }
        popup.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.FILL)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0f)
            addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            WindowCompat.setDecorFitsSystemWindows(this, false)
        }
        dialog = popup
        runCatching {
            popup.show()
            popup.window?.let { hideSystemBars(it) }
        }.onFailure {
            AppLog.logW("WindowHeightPopup 显示失败：${it.message}")
            cancel()
            dialog = null
            onDismissed()
            return
        }
        AppLog.logI(
            "WindowHeightPopup 显示窗口高度调节，当前=${(ratio * 100).roundToInt()}%"
        )
    }

    /** 返回键 / 页面离开时按“取消”处理，恢复打开前的高度。 */
    fun dismiss() {
        cancel()
    }

    private fun confirm() {
        if (finished) return
        finished = true
        onConfirm(ratio)
        dialog?.dismiss()
    }

    private fun cancel() {
        if (finished) return
        finished = true
        onCancel()
        dialog?.dismiss()
    }

    private fun hideSystemBars(window: android.view.Window) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun updateValueText(binding: DialogWindowHeightAdjustBinding) {
        binding.windowHeightValue.text = context.getString(
            R.string.window_height_value,
            (ratio * 100f).roundToInt()
        )
    }
}
