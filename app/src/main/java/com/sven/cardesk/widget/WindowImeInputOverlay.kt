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
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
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
 *
 * <p>悬浮输入条里的 EditText 只是本地镜像：输入法发出的删除 / 回车按键必须
 * 通过 [OverlayEditText] 的 InputConnection 直接转成目标 display 的按键事件。
 * 仅依赖 TextWatcher 差分时，本地镜像为空（目标输入框已有内容、或已经删完本次
 * 输入的字）按删除键不会触发任何回调，表现为键盘删除键无效。</p>
 */
@SuppressLint("StaticFieldLeak")
object WindowImeInputOverlay {

    private const val TAG = "WindowImeInputOverlay"

    /** 与服务端 KEYCODE_INPUT_TEXT 保持一致（见 MyUserService）。 */
    private const val KEYCODE_INPUT_TEXT = -2
    private const val KEYCODE_DEL = 67
    private const val KEYCODE_FORWARD_DEL = 112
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

        val edit = OverlayEditText(context).apply {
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

            isComposingProvider = { hasActiveComposing(text) }
            suppressLocalWatcher = { block -> withSuppressedWatcher(block) }
            onDeleteBefore = { count -> forwardKeyTap(context, KEYCODE_DEL, count) }
            onDeleteAfter = { count -> forwardKeyTap(context, KEYCODE_FORWARD_DEL, count) }
            onEnterKey = { forwardKeyTap(context, KEYCODE_ENTER) }
        }
        val backspace = actionLabel(context, "⌫", dp(6)).apply {
            contentDescription = context.getString(com.sven.cardesk.R.string.window_ime_backspace)
            setOnClickListener {
                if (suppressWatcher) return@setOnClickListener
                val current = edit.text?.toString().orEmpty()
                if (hasActiveComposing(edit.text)) {
                    // 组词期间退格只修改本地拼音，不能把删除键发给目标应用。
                    if (current.isNotEmpty()) {
                        withSuppressedWatcher {
                            edit.text?.delete(current.length - 1, current.length)
                            edit.setSelection(edit.text.length)
                        }
                    }
                    return@setOnClickListener
                }
                if (current.isNotEmpty()) {
                    val deleteStart = lastCodePointStart(current)
                    withSuppressedWatcher {
                        edit.text?.delete(deleteStart, current.length)
                        edit.setSelection(edit.text.length)
                    }
                }
                // 本地镜像为空时仍然发 DEL：目标输入框里可能有用户原本输入的内容。
                forwardKeyTap(context, KEYCODE_DEL)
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
                forwardKeyTap(context, KEYCODE_ENTER)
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
                if (hasActiveComposing(s)) return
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
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            // 贴在屏幕顶部：系统键盘在主屏底部弹出，输入条不会被键盘遮住。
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
                    "sdk=${Build.VERSION.SDK_INT} width=$width"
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
     * 删除由 [OverlayEditText] 的 InputConnection 直接按删除键转发，避免本地
     * 镜像为空时静默丢键。目标输入框的已有内容不会被本地镜像覆盖。</p>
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
        if (removed > 0) {
            forwardKeyTap(context, KEYCODE_DEL, removed)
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

    /** 向目标 display 发送按键；shell / root 模式下由 MyUserService 直接注入。 */
    private fun forwardKeyTap(context: Context, keyCode: Int, repeatCount: Int = 1) {
        val displayId = targetDisplayId
        if (displayId <= 0) return
        val count = repeatCount.coerceAtLeast(1)
        repeat(count) {
            UserServiceClient.keyboardInput(context, "", keyCode, displayId)
        }
        AppLog.logI(
            "$TAG forwardKey displayId=$displayId keyCode=$keyCode count=$count " +
                    "localLength=${editText?.text?.length ?: 0}"
        )
    }

    private fun showIme(edit: EditText?) {
        edit ?: return
        val imm = edit.context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? InputMethodManager ?: return
        imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
    }

    /**
     * 在抑制 TextWatcher 的情况下修改本地镜像，修改后同步 [lastText]，
     * 避免差分逻辑重复发送删除 / 插入。
     */
    private fun withSuppressedWatcher(block: () -> Unit) {
        val previous = suppressWatcher
        suppressWatcher = true
        try {
            block()
        } finally {
            suppressWatcher = previous
            if (!previous) {
                lastText = editText?.text?.toString().orEmpty()
            }
        }
    }

    private fun hasActiveComposing(text: CharSequence?): Boolean {
        val spannable = text as? Spannable ?: return false
        val composingStart = BaseInputConnection.getComposingSpanStart(spannable)
        val composingEnd = BaseInputConnection.getComposingSpanEnd(spannable)
        return composingStart >= 0 && composingEnd >= 0 && composingStart != composingEnd
    }

    private fun lastCodePointStart(text: String): Int {
        if (text.length >= 2 &&
            Character.isSurrogatePair(text[text.length - 2], text[text.length - 1])
        ) {
            return text.length - 2
        }
        return text.length - 1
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

    /**
     * 悬浮输入条的 EditText：拦截输入法的删除 / 回车操作。
     *
     * <p>输入法按退格时通常走 {@code deleteSurroundingText} 或 {@code sendKeyEvent}，
     * 只有本地 EditText 真的删掉了字符才会触发 TextWatcher；本地镜像为空时目标
     * 输入框里已有的内容就永远收不到 DEL。这里在 InputConnection 层直接捕获这些
     * 按键并转发给目标 display，本地镜像只做同步展示。</p>
     */
    private class OverlayEditText(context: Context) : EditText(context) {

        var isComposingProvider: (() -> Boolean)? = null
        var suppressLocalWatcher: ((() -> Unit) -> Unit)? = null
        var onDeleteBefore: ((Int) -> Unit)? = null
        var onDeleteAfter: ((Int) -> Unit)? = null
        var onEnterKey: (() -> Unit)? = null

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val delegate = super.onCreateInputConnection(outAttrs) ?: return null
            return object : InputConnectionWrapper(delegate, true) {
                override fun deleteSurroundingText(
                    beforeLength: Int,
                    afterLength: Int
                ): Boolean {
                    if (isComposingProvider?.invoke() == true) {
                        return delegate.deleteSurroundingText(beforeLength, afterLength)
                    }
                    val guard = suppressLocalWatcher
                    if (guard != null) {
                        guard {
                            delegate.deleteSurroundingText(beforeLength, afterLength)
                        }
                    } else {
                        delegate.deleteSurroundingText(beforeLength, afterLength)
                    }
                    if (beforeLength > 0) onDeleteBefore?.invoke(beforeLength)
                    if (afterLength > 0) onDeleteAfter?.invoke(afterLength)
                    return true
                }

                override fun deleteSurroundingTextInCodePoints(
                    beforeLength: Int,
                    afterLength: Int
                ): Boolean {
                    if (isComposingProvider?.invoke() == true) {
                        return delegate.deleteSurroundingTextInCodePoints(
                            beforeLength, afterLength
                        )
                    }
                    val guard = suppressLocalWatcher
                    if (guard != null) {
                        guard {
                            delegate.deleteSurroundingTextInCodePoints(
                                beforeLength, afterLength
                            )
                        }
                    } else {
                        delegate.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                    }
                    if (beforeLength > 0) onDeleteBefore?.invoke(beforeLength)
                    if (afterLength > 0) onDeleteAfter?.invoke(afterLength)
                    return true
                }

                override fun sendKeyEvent(event: KeyEvent?): Boolean {
                    event ?: return false
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> {
                            if (isComposingProvider?.invoke() == true) {
                                return delegate.sendKeyEvent(event)
                            }
                            if (event.action == KeyEvent.ACTION_DOWN) {
                                // 本地镜像同步删除，但不触发 TextWatcher 差分。
                                val guard = suppressLocalWatcher
                                if (guard != null) {
                                    guard { delegate.sendKeyEvent(event) }
                                } else {
                                    delegate.sendKeyEvent(event)
                                }
                                if (event.keyCode == KeyEvent.KEYCODE_DEL) {
                                    onDeleteBefore?.invoke(1)
                                } else {
                                    onDeleteAfter?.invoke(1)
                                }
                            }
                            return true
                        }

                        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            if (event.action == KeyEvent.ACTION_DOWN) {
                                onEnterKey?.invoke()
                            }
                            return true
                        }

                        else -> return delegate.sendKeyEvent(event)
                    }
                }

                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    // 部分输入法回车键不是走 performEditorAction，而是提交换行符；
                    // 单行 EditText 会吞掉或替换它，这里直接转成目标应用的 ENTER。
                    if (!text.isNullOrEmpty() &&
                        isLineBreaksOnly(text) &&
                        isComposingProvider?.invoke() != true
                    ) {
                        onEnterKey?.invoke()
                        return true
                    }
                    return delegate.commitText(text, newCursorPosition)
                }
            }
        }

        private fun isLineBreaksOnly(text: CharSequence): Boolean =
            text.all { it == '\n' || it == '\r' }
    }
}
