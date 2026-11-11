package com.sven.cardesk.widget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.PopupWindow
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.databinding.DialogWindowActionsBinding
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.data.BaseBean
import kotlin.math.min

data class WindowAction(
    val label: String,
    val iconRes: Int,
    val iconColorRes: Int,
    val onClick: () -> Unit
) : BaseBean()

/**
 * 浮动窗口手柄使用的小型锚定弹窗。
 * 当前应用显示为头部，操作项在 RecyclerView 中渲染为
 * 圆形图标，下方带文字标签。
 */
class WindowActionPopup(
    private val context: Context,
    private val anchor: View,
    private val windowWidthPx: Int,
    private val appIcon: Drawable?,
    private val appLabel: String?,
    private val actions: List<WindowAction>
) {

    private val popupWidth = min(
        windowWidthPx.takeIf { it > 0 } ?: DisplayUtils.dip2px(230f),
        DisplayUtils.dip2px(230f)
    ).coerceAtLeast(DisplayUtils.dip2px(200f))

    fun show() {
        val binding = DialogWindowActionsBinding.inflate(LayoutInflater.from(context))
        bindAppHeader(binding.windowMenuAppIcon, binding.windowMenuAppLabel)

        val popup = PopupWindow(
            binding.root,
            popupWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        )
        popup.isOutsideTouchable = true
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.elevation = DisplayUtils.dip2pxF(12f)

        val widthDp = DisplayUtils.px2dip(popupWidth.toFloat())
        val maxColumns = when {
            widthDp < 240 -> 2
            widthDp < 360 -> 2
            else -> 3
        }
        val columns = min(maxColumns, actions.size.coerceAtLeast(1))
        binding.windowMenuActions.layoutManager = GridLayoutManager(context, columns)
        binding.windowMenuActions.isNestedScrollingEnabled = false
        binding.windowMenuActions.adapter = WindowActionAdapter(actions) { action ->
            AppLog.logI("WindowActionPopup 触发窗口操作 ${action.label}")
            popup.dismiss()
            action.onClick()
        }

        val offsetX = (anchor.width - popupWidth) / 2
        popup.showAsDropDown(
            anchor,
            offsetX,
            DisplayUtils.dip2px(6f)
        )
        AppLog.logI("WindowActionPopup 显示窗口操作菜单，应用=$appLabel，操作数=${actions.size}")
    }

    private fun bindAppHeader(iconView: ImageView, labelView: android.widget.TextView) {
        if (appIcon != null) {
            iconView.setImageDrawable(appIcon)
            iconView.imageTintList = null
        } else {
            iconView.setImageResource(R.drawable.ic_apps)
            iconView.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(context, R.color.text_secondary)
            )
        }
//        labelView.text = appLabel?.takeIf { it.isNotBlank() }
//            ?: context.getString(R.string.quick_launch_title)
        labelView.gravity = Gravity.CENTER_VERTICAL
    }
}
