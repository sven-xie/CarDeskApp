package com.sven.cardesk.dialog

import androidx.annotation.ColorInt
import com.sven.cardesk.data.BaseBean
import java.util.UUID

/**
 * 全局提示弹窗的配置。
 *
 * 参考 CarPhoneExtention 的 CarConfirmFloatManager，但改为 DialogFragment 实现：
 * 全屏透明浮层 + 居中卡片，适合桌面、全屏应用以及多窗口场景。
 */
data class AppDialogConfig(
    /** 标题；为空时隐藏。 */
    val title: CharSequence? = null,
    /** 正文；支持 Spannable / ClickableSpan，为空时隐藏。 */
    val message: CharSequence? = null,
    /** 取消按钮文案；为空时隐藏该按钮。 */
    val cancelText: CharSequence? = null,
    /** 确认按钮文案；为空时隐藏该按钮。 */
    val confirmText: CharSequence? = null,
    /**
     * 弹窗宽度，单位 dp。
     * - 0：自动宽度（最大 620dp，且不超过屏幕宽度 75%）
     * - >0：固定宽度（仍会受屏幕边距限制）
     */
    val widthDp: Int = 0,
    /**
     * 弹窗高度，单位 dp。
     * - 0：按内容自适应（正文超出时内部滚动，最大约屏幕高度 80%）
     * - >0：固定高度，正文区域自动占满剩余空间
     */
    val heightDp: Int = 0,
    /** 卡片背景色；0 表示使用应用默认卡片色。 */
    @ColorInt val backgroundColor: Int = 0,
    /** 点击弹窗外部是否关闭。 */
    val dismissOnTouchOutside: Boolean = true,
    /** 返回键是否关闭。 */
    val dismissOnBack: Boolean = true,
    val token: String = UUID.randomUUID().toString(),
) : BaseBean()
