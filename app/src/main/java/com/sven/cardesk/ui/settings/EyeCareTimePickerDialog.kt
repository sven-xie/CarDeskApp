package com.sven.cardesk.ui.settings

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.eyecare.EyeCareController
import com.sven.cardesk.databinding.DialogEyeCareTimeBinding
import com.sven.cardesk.utils.ToastUtils
import kotlin.math.min

/**
 * 护眼模式的日出 / 日落时间选择弹窗。
 *
 * 参考 CarPhoneExtention 的时间滚轮交互：上下滑动选择小时和分钟，
 * 点击“确认”后回调；时间不在允许范围内时保持弹窗打开并提示。
 */
class EyeCareTimePickerDialog(
    context: Context,
    private val title: CharSequence,
    initialTime: String,
    private val validate: (hour: Int, minute: Int) -> Boolean,
    private val invalidMessage: CharSequence,
    private val onConfirm: (String) -> Unit
) : Dialog(context, R.style.Theme_MyCarDesk_Dialog_Progress) {

    private lateinit var binding: DialogEyeCareTimeBinding

    private val initialHour = EyeCareController.parseHour(initialTime)
    private val initialMinute = EyeCareController.parseMinute(initialTime)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogEyeCareTimeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setCanceledOnTouchOutside(true)

        binding.eyeCareTimeTitle.text = title
        binding.eyeCareTimePicker.setIs24HourView(true)
        binding.eyeCareTimePicker.hour = initialHour
        binding.eyeCareTimePicker.minute = initialMinute

        binding.eyeCareTimeCancel.setOnClickListener { dismiss() }
        binding.eyeCareTimeConfirm.setOnClickListener { confirm() }
        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismiss()
                true
            } else {
                false
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val metrics = context.resources.displayMetrics
        window?.apply {
            setLayout(
                min((metrics.widthPixels * 0.9f).toInt(), dp(420)),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            setGravity(Gravity.CENTER)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.5f)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowCompat.getInsetsController(this, decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    private fun confirm() {
        val hour = binding.eyeCareTimePicker.hour
        val minute = binding.eyeCareTimePicker.minute
        if (!validate(hour, minute)) {
            ToastUtils.show(context, invalidMessage)
            return
        }
        onConfirm(EyeCareController.formatTime(hour, minute))
        dismiss()
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
