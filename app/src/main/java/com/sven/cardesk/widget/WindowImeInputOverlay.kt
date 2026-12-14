package com.sven.cardesk.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.Spannable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.privileged.SystemPrivilege
import com.sven.cardesk.userservice.UserDisplayHelper
import com.sven.cardesk.userservice.UserServiceClient
import kotlin.math.min

/**
 * adb shell 非 root 模式下的窗口输入法兜底。
 *
 * <p>Android 12 起 WindowManagerService 只允许 <b>trusted virtual display</b> 设置
 * {@code DISPLAY_IME_POLICY_LOCAL}。adb shell（uid=2000）在多数非 AOSP ROM 上没有
 * {@code ADD_TRUSTED_DISPLAY}（华为等 ROM 是 signature-only），窗口所在的虚拟屏
 * 无法 trusted，系统输入法不会跟随到窗口。</p>
 *
 * <p>做法参考 CarPhoneExtention 的 <code>MyImeInputFloatManager</code>：在主屏显示
 * 一个可获焦的悬浮输入条，让系统键盘正常显示在主屏；每次文本变化通过
 * [UserServiceClient.keyboardInput] 在 shell 进程执行
 * {@code input -d <displayId> text/keyevent}，把内容注入窗口里的应用。</p>
 */
@SuppressLint("StaticFieldLeak")
object WindowImeInputOverlay {

    private const val TAG = "WindowImeInputOverlay"

    /** 与服务端 KEYCODE_INPUT_TEXT 保持一致（见 MyUserService）。 */
    private const val KEYCODE_INPUT_TEXT = -2
    private const val KEYCODE_DEL = 67
    private const val KEYCODE_ENTER = 66

    /** android.view.Display.FLAG_TRUSTED（隐藏常量，数值固定为 1 << 7）。 */
    private const val DISPLAY_FLAG_TRUSTED = 1 shl 7

    private val mainHandler = Handler(Looper.getMainLooper())

    private var panelView: View? = null
    private var editText: EditText? = null
    private var targetDisplayId = -1
    private var targetPackageName = ""
    private var lastText = ""
    private var suppressWatcher = false
    private var lastDismissedAt = 0L

    /** 当前是否已经有悬浮输入条。 */
    fun isShowing(): Boolean = panelView != null

    /** 是否刚刚被用户关闭；避免同一个输入框立刻又自动弹出。 */
    fun isRecentlyDismissed(cooldownMs: Long = 2500L): Boolean =
        lastDismissedAt > 0 && System.currentTimeMillis() - lastDismissedAt < cooldownMs

    /** 当前悬浮输入条是否正指向指定显示器。 */
    fun isShowingFor(displayId: Int): Boolean =
        panelView != null && targetDisplayId == displayId

    /**
     * 该显示器的系统输入法是否应该由悬浮输入条接管。
     *
     * <p>trusted 虚拟屏（root / system 创建）继续使用系统输入法；只有 untrusted
     * 虚拟屏才需要兜底。</p>
     */
    fun shouldUseOverlay(context: Context, displayId: Int): Boolean {
        if (displayId <= 0) return false
        // 系统签名模式下 MyUserService 与桌面同进程，可以精确读取
        // setDisplayImePolicy 是否真的生效：trusted 屏但策略设置失败时也要
        // 弹出悬浮输入条，否则窗口里的输入框完全无法输入。
        if (SystemPrivilege.isEnabled(context)) {
            return !UserDisplayHelper.isImePolicyLocalApplied(displayId)
        }
        return runCatching {
            val displayManager = context.getSystemService(Context.DISPLAY_SERVICE)
                    as? android.hardware.display.DisplayManager ?: return@runCatching false
            val display = displayManager.getDisplay(displayId) ?: return@runCatching false
            (display.flags and DISPLAY_FLAG_TRUSTED) == 0
        }.getOrDefault(false)
    }

    /** 自动触发：目标应用里的输入框获得焦点、且虚拟屏不是 trusted 时调用。 */
    fun onEditableFocused(context: Context, displayId: Int, packageName: String) {
        if (displayId <= 0) return
        if (packageName == context.packageName) return
        mainHandler.post {
            if (isShowingFor(displayId)) return@post
            if (!shouldUseOverlay(context, displayId)) return@post
            show(context.applicationContext, displayId, packageName)
        }
    }

    /** 手动触发（窗口菜单里的“键盘输入”），不判断 trusted。 */
    fun showManual(context: Context, displayId: Int, packageName: String) {
        if (displayId <= 0) return
        mainHandler.post {
            if (isShowingFor(displayId)) {
                editText?.requestFocus()
                editText?.postDelayed({ showIme(editText) }, 80)
                return@post
            }
            show(context.applicationContext, displayId, packageName)
        }
    }

    /** 窗口虚拟屏释放时关闭，避免输入条指向已经销毁的 display。 */
    fun onDisplayReleased(displayId: Int) {
        if (displayId > 0 && displayId == targetDisplayId) {
            mainHandler.post { dismiss() }
        }
    }

    /** 主界面离开前台时关闭，避免悬浮输入条残留在桌面上。 */
    fun dismissNow() {
        mainHandler.post { dismiss() }
    }

    private fun show(context: Context, displayId: Int, packageName: String) {
        if (panelView != null) dismiss()
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE)
                as? WindowManager ?: return
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        targetDisplayId = displayId
        targetPackageName = packageName
        lastText = ""
        suppressWatcher = false

        val edit = EditText(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            hint = context.getString(com.sven.cardesk.R.string.window_ime_input_hint)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(Color.WHITE)
            setHintTextColor(0x8AFFFFFF.toInt())
            textSize = 16f
            background = null
            isFocusable = true
            isFocusableInTouchMode = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        val backspace = actionLabel(context, "⌫", dp(6)).apply {
            contentDescription = context.getString(com.sven.cardesk.R.string.window_ime_backspace)
            setOnClickListener {
                if (suppressWatcher) return@setOnClickListener
                val current = edit.text?.toString().orEmpty()
                if (current.isNotEmpty()) {
                    // 本地镜像同步删除，避免 TextWatcher 再发一次 DEL。
                    suppressWatcher = true
                    edit.setText(current.substring(0, current.length - 1))
                    edit.setSelection(edit.text.length)
                    lastText = edit.text.toString()
                    suppressWatcher = false
                }
                // 本地镜像为空时仍然发 DEL：目标输入框里可能有用户原本输入的内容。
                UserServiceClient.keyboardInput(context, "", KEYCODE_DEL, targetDisplayId)
            }
        }
        val close = actionLabel(context, "关闭", dp(2)).apply {
            contentDescription = context.getString(com.sven.cardesk.R.string.window_ime_close)
            setOnClickListener { dismiss() }
        }
        edit.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) showIme(edit)
        }
        edit.setOnEditorActionListener { _, actionId, event ->
            val action = event?.action
            val enter = actionId == EditorInfo.IME_ACTION_DONE ||
                    actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_SEND ||
                    (event != null && action == KeyEvent.ACTION_UP &&
                            event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (enter) {
                UserServiceClient.keyboardInput(context, "", KEYCODE_ENTER, targetDisplayId)
                true
            } else {
                false
            }
        }
        edit.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismiss()
                true
            } else {
                false
            }
        }
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) =
                Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (suppressWatcher || s == null) return
                // 中文 / 拼音输入法在组词期间会不断修改 EditText，必须等 composing
                // 区间结束后再发送，否则会把拼音字母也注入到目标应用。
                val spannable = s as? Spannable
                if (spannable != null) {
                    val composingStart = BaseInputConnection.getComposingSpanStart(spannable)
                    val composingEnd = BaseInputConnection.getComposingSpanEnd(spannable)
                    if (composingStart >= 0 && composingEnd >= 0 && composingStart != composingEnd) {
                        return
                    }
                }
                sendDiff(context, s.toString())
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0xF01C1C1E.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(12).toFloat()
            addView(edit)
            addView(backspace)
            addView(close)
        }

        val screenWidth = context.resources.displayMetrics.widthPixels
        val width = min((screenWidth * 0.64f).toInt(), dp(760))
        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            // 贴在屏幕顶部：系统键盘在主屏底部弹出，输入条不会被键盘遮住。
//            y = dp(96)
            y = 0
            title = "MyCarDeskImeInput"
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        }

        val added = runCatching { windowManager.addView(panel, params) }
            .onFailure { AppLog.logW("$TAG addView failed: ${it.message}") }
            .isSuccess
        if (!added) {
            targetDisplayId = -1
            targetPackageName = ""
            return
        }
        panelView = panel
        editText = edit
        edit.requestFocusFromTouch()
        // 系统键盘可能已经绑定在虚拟屏的输入框上（FALLBACK 模式显示在主屏），
        // 窗口焦点切换存在延迟，多请求几次把输入连接切到悬浮输入条。
        edit.postDelayed({
            edit.requestFocusFromTouch()
            edit.performClick()
            showIme(edit)
        }, 120)
        edit.postDelayed({
            edit.requestFocusFromTouch()
            edit.performClick()
            showIme(edit)
        }, 500)
        AppLog.logI(
            "$TAG 显示悬浮输入条 displayId=$displayId pkg=$packageName " +
                    "sdk=${Build.VERSION.SDK_INT}"
        )
    }

    private fun actionLabel(context: Context, text: String, endPaddingDp: Int): TextView {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()
        return TextView(context).apply {
            this.text = text
            setTextColor(0xFF5AD7E8.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(8 + endPaddingDp), dp(8))
            isClickable = true
            isFocusable = false
        }
    }

    /**
     * 把 EditText 的增量同步到目标应用。
     *
     * <p>插入走 {@code input -d <id> text}（ASCII）或剪贴板 + 粘贴（中文）；
     * 删除按删除字符数补发 DEL。目标输入框的已有内容不会被本地镜像覆盖。</p>
     */
    private fun sendDiff(context: Context, newText: String) {
        val oldText = lastText
        if (newText == oldText) return
        var prefix = 0
        while (prefix < oldText.length && prefix < newText.length &&
            oldText[prefix] == newText[prefix]
        ) {
            prefix++
        }
        var suffix = 0
        while (suffix < oldText.length - prefix && suffix < newText.length - prefix &&
            oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
        ) {
            suffix++
        }
        val removed = oldText.length - prefix - suffix
        val inserted = newText.substring(prefix, newText.length - suffix)
        lastText = newText
        repeat(removed) {
            UserServiceClient.keyboardInput(context, "", KEYCODE_DEL, targetDisplayId)
        }
        if (inserted.isNotEmpty()) {
            UserServiceClient.keyboardInput(
                context, inserted, KEYCODE_INPUT_TEXT, targetDisplayId
            )
        }
        AppLog.logI(
            "$TAG sendDiff displayId=$targetDisplayId removed=$removed " +
                    "inserted=${inserted.length} chars"
        )
    }

    private fun showIme(edit: EditText?) {
        edit ?: return
        val imm = edit.context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? InputMethodManager ?: return
        imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun dismiss() {
        val panel = panelView ?: return
        val edit = editText
        val context = panel.context
        runCatching {
            if (edit != null) {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE)
                        as? InputMethodManager
                imm?.hideSoftInputFromWindow(edit.windowToken, 0)
            }
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE)
                    as? WindowManager
            windowManager?.removeViewImmediate(panel)
        }.onFailure {
            AppLog.logW("$TAG dismiss failed: ${it.message}")
        }
        AppLog.logI(
            "$TAG 关闭悬浮输入条 displayId=$targetDisplayId pkg=$targetPackageName"
        )
        panelView = null
        editText = null
        targetDisplayId = -1
        targetPackageName = ""
        lastText = ""
        suppressWatcher = false
        lastDismissedAt = System.currentTimeMillis()
    }
}
