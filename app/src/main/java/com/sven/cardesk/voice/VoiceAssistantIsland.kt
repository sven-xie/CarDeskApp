package com.sven.cardesk.voice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.annotation.StringRes
import com.sven.cardesk.R
import com.sven.cardesk.core.base.CommonUtils
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.databinding.ViewVoiceAssistantIslandBinding

/**
 * 语音助手“灵动岛”悬浮窗。
 *
 * 采用全局 WindowManager 悬浮窗，所有应用之上展示：
 * - 紧凑胶囊：唤醒应答 / 聆听状态；
 * - 展开形态：实时识别文本与最终结果；
 * - 出现 / 收起带缩放淡入淡出，宽度在紧凑与展开之间平滑过渡。
 */
class VoiceAssistantIsland(
    context: Context,
    /** 点击灵动岛：取消当前识别 / 思考 / 播报。 */
    private val onTap: (() -> Unit)? = null
) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    private var binding: ViewVoiceAssistantIslandBinding? = null
    private var params: WindowManager.LayoutParams? = null
    private var attached = false
    private var widthAnimator: ValueAnimator? = null

    fun showReplying() {
        render(
            title = R.string.voice_assistant_title_listening,
            badge = R.string.voice_assistant_badge_awake,
            content = null,
            expanded = false,
            status = 0,
        )
    }

    fun showListening() {
        render(
            title = R.string.voice_assistant_title_listening,
            badge = R.string.voice_assistant_badge_listening,
            content = null,
            expanded = false,
            status = 0,
        )
    }

    fun showPartial(text: String) {
        render(
            title = R.string.voice_assistant_title_listening,
            badge = R.string.voice_assistant_badge_listening,
            content = text,
            expanded = true,
            status = 0,
        )
    }

    fun showResult(text: String) {
        render(
            title = R.string.voice_assistant_hint_result,
            badge = R.string.voice_assistant_badge_done,
            content = text,
            expanded = true,
            status = 1,
        )
    }

    /** 调用 AI 接口期间：左侧三点呼吸动画 + “正在思考中...”。 */
    fun showThinking() {
        render(
            title = R.string.voice_assistant_title_thinking,
            badge = R.string.voice_assistant_badge_thinking,
            content = null,
            expanded = false,
            status = 3,
        )
    }

    /** AI 回答：展示文案，左侧变为绿色圆点。 */
    fun showAiResult(text: String) {
        render(
            title = R.string.voice_assistant_title_result,
            badge = R.string.voice_assistant_badge_done,
            content = text,
            expanded = true,
            status = 1,
        )
    }

    fun showNoSpeech() {
        render(
            title = R.string.voice_assistant_hint_no_speech,
            badge = R.string.voice_assistant_badge_done,
            content = null,
            expanded = false,
            status = 2,
        )
    }

    fun showError(message: String) {
        render(
            title = R.string.voice_assistant_hint_no_speech,
            badge = R.string.voice_assistant_badge_done,
            content = message,
            expanded = true,
            status = 2,
        )
    }

    fun showUnavailable(message: String) {
        render(
            title = R.string.voice_assistant_hint_error,
            badge = R.string.voice_assistant_badge_done,
            content = message,
            expanded = true,
            status = 2,
        )
    }

    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hide() }
            return
        }
        val view = binding ?: return
        if (!attached) {
            view.voiceWave.stop()
            return
        }
        widthAnimator?.cancel()
        view.root.animate().cancel()
        view.root.animate()
            .alpha(0f)
            .scaleX(0.96f)
            .scaleY(0.96f)
            .setDuration(160L)
            .withEndAction {
                view.voiceWave.stop()
                if (attached) {
                    runCatching { windowManager?.removeView(view.root) }
                    attached = false
                }
            }
            .start()
    }

    fun release() {
        mainHandler.post {
            widthAnimator?.cancel()
            widthAnimator = null
            val view = binding
            binding = null
            params = null
            if (view != null && attached) {
                view.voiceWave.stop()
                runCatching { windowManager?.removeView(view.root) }
            }
            attached = false
        }
    }

    private fun render(
        @StringRes title: Int,
        @StringRes badge: Int,
        content: String?,
        expanded: Boolean,
        status: Int,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { render(title, badge, content, expanded, status) }
            return
        }
        val existed = attached
        val view = ensureView() ?: return
        if (existed) {
            // 收起动画可能还在进行，重新展示时需要恢复到完全不透明状态。
            view.root.animate().cancel()
            view.root.alpha = 1f
            view.root.scaleX = 1f
            view.root.scaleY = 1f
        }
        view.voiceIslandTitle.setText(title)
        view.voiceIslandBadge.setText(badge)
        if (!content.isNullOrEmpty()) {
            view.voiceIslandTitle.text = content
        }
        // 单行显示；文字超长时靠 selected 状态启动跑马灯。
        view.voiceIslandTitle.isSelected = false
        view.voiceIslandTitle.isSelected = true
        when (status) {
            0 -> {
                view.voiceWave.visibility = View.VISIBLE
                view.voiceWave.setMode(VoiceWaveIndicator.Mode.WAVE)
                view.asrFinished.visibility = View.GONE
                view.asrFinished.background = null
            }

            1 -> {
                view.voiceWave.visibility = View.GONE
                view.asrFinished.visibility = View.VISIBLE
                view.asrFinished.background =
                    CommonUtils.getDrawable(R.drawable.bg_asr_complete_green)
            }

            2 -> {
                view.voiceWave.visibility = View.GONE
                view.asrFinished.visibility = View.VISIBLE
                view.asrFinished.background =
                    CommonUtils.getDrawable(R.drawable.bg_asr_complete_red)
            }

            3 -> {
                view.voiceWave.visibility = View.VISIBLE
                view.voiceWave.setMode(VoiceWaveIndicator.Mode.THINKING)
                view.asrFinished.visibility = View.GONE
                view.asrFinished.background = null
            }

            else -> {}
        }
        // 只在指示器可见时启动 60fps 无限动画；结果 / 错误状态已经隐藏它，
        // 继续跑动画会让主线程和 Choreographer 无谓地持续唤醒。
        if (view.voiceWave.visibility == View.VISIBLE) {
            view.voiceWave.start()
        } else {
            view.voiceWave.stop()
        }
//        animateWidth(
//            if (expanded) VoiceAssistantConfig.ISLAND_EXPANDED_WIDTH_DP
//            else VoiceAssistantConfig.ISLAND_COMPACT_WIDTH_DP
//        )
    }

    private fun ensureView(): ViewVoiceAssistantIslandBinding? {
        binding?.let { if (attached) return it }
        val manager = windowManager ?: run {
            AppLog.logW("VoiceAssistantIsland 无法获取 WindowManager")
            return null
        }
        val inflated = ViewVoiceAssistantIslandBinding.inflate(
            LayoutInflater.from(appContext)
        )
        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 去掉 FLAG_NOT_TOUCHABLE：灵动岛需要支持点击取消当前轮次；
            // 保留 NOT_TOUCH_MODAL，点击灵动岛以外的区域仍然透传给下层应用。
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(VoiceAssistantConfig.ISLAND_TOP_MARGIN_DP)
            title = "VoiceAssistantIsland"
        }
        val added = runCatching {
            manager.addView(inflated.root, layoutParams)
        }.onFailure {
            AppLog.logW("VoiceAssistantIsland 添加悬浮窗失败：${it.message}")
        }.isSuccess
        if (!added) return null
        binding = inflated
        params = layoutParams
        attached = true
        inflated.root.setOnClickListener {
            AppLog.logI("VoiceAssistantIsland 点击取消当前语音轮次")
            onTap?.invoke()
        }
        inflated.root.alpha = 0f
        inflated.root.scaleX = 0.92f
        inflated.root.scaleY = 0.92f
        inflated.root.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(220L)
            .start()
        return inflated
    }

    private fun animateWidth(targetDp: Int) {
        val layoutParams = params ?: return
        val manager = windowManager ?: return
        val view = binding?.root ?: return
        val target = dp(targetDp)
        if (layoutParams.width == target) return
        widthAnimator?.cancel()
        widthAnimator = ValueAnimator.ofInt(layoutParams.width, target).apply {
            duration = 240L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animation ->
                layoutParams.width = animation.animatedValue as Int
                if (attached) {
                    runCatching { manager.updateViewLayout(view, layoutParams) }
                }
            }
            start()
        }
    }

    private fun dp(value: Int): Int =
        (value * appContext.resources.displayMetrics.density).toInt()
}
