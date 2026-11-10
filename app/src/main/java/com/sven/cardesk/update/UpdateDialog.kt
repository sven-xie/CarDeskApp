package com.sven.cardesk.update

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.sven.cardesk.R
import com.sven.cardesk.databinding.DialogUpdatePromptBinding
import java.util.Locale
import kotlin.math.min

/**
 * 升级弹窗：版本信息、下载进度、错误提示、按钮全部在同一个弹窗内完成。
 *
 * 状态：
 * - IDLE：展示更新内容与“立即更新 / 稍后更新”；
 * - DOWNLOADING：显示下载进度，普通更新可取消；
 * - PERMISSION：需要“安装未知应用”权限，红色提示 + “去设置”；
 * - INSTALLING：显示“正在安装…”；
 * - ERROR：红色错误信息 + “重试 / 关闭”。
 */
class UpdateDialog(
    context: Context,
    private val dialogTitle: CharSequence,
    private val dialogMessage: CharSequence,
    private val force: Boolean,
    private val callbacks: Callbacks
) : Dialog(context, R.style.Theme_MyCarDesk_Dialog_Progress) {

    enum class State { IDLE, DOWNLOADING, PERMISSION, INSTALLING, ERROR }

    interface Callbacks {
        fun onLater()
        fun onDownload()
        fun onCancelDownload()
        fun onOpenPermissionSettings()
        fun onRetry()
        fun onClose()
    }

    private lateinit var binding: DialogUpdatePromptBinding
    private var state = State.IDLE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogUpdatePromptBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setCanceledOnTouchOutside(false)
        setCancelable(false)

        binding.updateDialogTitle.text = dialogTitle
        binding.updateDialogMessage.text = dialogMessage

        binding.updateDialogCancel.setOnClickListener { handleCancelButton() }
        binding.updateDialogConfirm.setOnClickListener { handleConfirmButton() }
        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                handleBack()
                true
            } else {
                false
            }
        }

        renderIdle()
    }

    override fun onStart() {
        super.onStart()
        val metrics = context.resources.displayMetrics
        window?.apply {
            setLayout(
                min((metrics.widthPixels * 0.9f).toInt(), dp(620)),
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

    fun renderIdle() {
        state = State.IDLE
        binding.updateProgressSection.visibility = View.GONE
        binding.updateDialogError.visibility = View.GONE
        binding.updateDialogCancel.visibility = if (force) View.GONE else View.VISIBLE
        binding.updateDialogCancel.text = context.getString(R.string.update_later)
        binding.updateDialogConfirm.visibility = View.VISIBLE
        binding.updateDialogConfirm.text = context.getString(R.string.update_now)
    }

    fun renderDownloading() {
        state = State.DOWNLOADING
        binding.updateProgressSection.visibility = View.VISIBLE
        binding.updateDialogError.visibility = View.GONE
        binding.updateProgressStatus.text = context.getString(R.string.update_download_title)
        binding.updateProgressBar.progress = 0
        binding.updateProgressPercent.text = "0%"
        binding.updateProgressSize.text = "0 B / 未知"
        binding.updateDialogCancel.visibility = if (force) View.GONE else View.VISIBLE
        binding.updateDialogCancel.text = context.getString(R.string.update_cancel_download)
        binding.updateDialogConfirm.visibility = View.GONE
    }

    fun setProgress(downloaded: Long, total: Long, percent: Int) {
        if (state != State.DOWNLOADING) return
        val safePercent = percent.coerceIn(0, 100)
        binding.updateProgressBar.progress = safePercent
        binding.updateProgressPercent.text = "$safePercent%"
        binding.updateProgressSize.text = buildString {
            append(formatSize(downloaded))
            append(" / ")
            append(if (total > 0) formatSize(total) else "未知")
        }
    }

    fun renderPermissionNeeded(message: CharSequence? = null) {
        state = State.PERMISSION
        binding.updateProgressSection.visibility = View.GONE
        binding.updateDialogError.visibility = View.VISIBLE
        binding.updateDialogError.text = message
            ?: context.getString(R.string.update_permission_message)
        binding.updateDialogCancel.visibility = if (force) View.GONE else View.VISIBLE
        binding.updateDialogCancel.text = context.getString(R.string.update_later)
        binding.updateDialogConfirm.visibility = View.VISIBLE
        binding.updateDialogConfirm.text = context.getString(R.string.update_permission_go)
    }

    fun renderError(message: CharSequence, retryText: CharSequence? = null) {
        state = State.ERROR
        binding.updateProgressSection.visibility = View.GONE
        binding.updateDialogError.visibility = View.VISIBLE
        binding.updateDialogError.text = message
        binding.updateDialogCancel.visibility = if (force) View.GONE else View.VISIBLE
        binding.updateDialogCancel.text = context.getString(R.string.update_close)
        binding.updateDialogConfirm.visibility = View.VISIBLE
        binding.updateDialogConfirm.text =
            retryText ?: context.getString(R.string.update_retry)
    }

    fun renderInstalling() {
        state = State.INSTALLING
        binding.updateProgressSection.visibility = View.VISIBLE
        binding.updateProgressStatus.text = context.getString(R.string.update_installing)
        binding.updateProgressBar.progress = 100
        binding.updateProgressPercent.text = "100%"
        binding.updateDialogError.visibility = View.GONE
        binding.updateDialogCancel.visibility = View.GONE
        binding.updateDialogConfirm.visibility = View.GONE
    }

    fun dismissSafely() {
        if (isShowing) {
            runCatching { dismiss() }
        }
    }

    private fun handleCancelButton() {
        when (state) {
            State.DOWNLOADING -> callbacks.onCancelDownload()
            State.IDLE -> callbacks.onLater()
            State.PERMISSION, State.ERROR -> callbacks.onClose()
            State.INSTALLING -> Unit
        }
    }

    private fun handleConfirmButton() {
        when (state) {
            State.IDLE -> callbacks.onDownload()
            State.PERMISSION -> callbacks.onOpenPermissionSettings()
            State.ERROR -> callbacks.onRetry()
            State.DOWNLOADING, State.INSTALLING -> Unit
        }
    }

    private fun handleBack() {
        if (force) return
        when (state) {
            State.DOWNLOADING -> callbacks.onCancelDownload()
            State.IDLE -> callbacks.onLater()
            State.PERMISSION, State.ERROR -> callbacks.onClose()
            State.INSTALLING -> Unit
        }
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024 * 1024 ->
                String.format(Locale.CHINA, "%.2f GB", bytes / 1024.0 / 1024 / 1024)

            bytes >= 1024L * 1024 ->
                String.format(Locale.CHINA, "%.1f MB", bytes / 1024.0 / 1024)

            bytes >= 1024L ->
                String.format(Locale.CHINA, "%.1f KB", bytes / 1024.0)

            else -> "$bytes B"
        }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
