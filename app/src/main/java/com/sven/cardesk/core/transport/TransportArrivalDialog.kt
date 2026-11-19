package com.sven.cardesk.core.transport

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.databinding.ItemTransportArrivalBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.widget.MaxHeightScrollView

/**
 * 航班 / 列车到站信息弹窗。
 *
 * 由语音快捷指令在拿到服务端数据后调用；使用全局 [AppDialogManager]，
 * 因此桌面、设置页等任意前台页面都能展示。
 */
object TransportArrivalDialog {

    fun show(context: Context, data: TransportArrivalData, city: String) {
        val items = data.items.orEmpty().take(MAX_ITEMS)
        if (items.isEmpty()) return
        val isFlight = data.type == TransportArrivalRepository.TYPE_FLIGHT
        // 服务端会返回实际查询的机场 / 车站（上海浦东、厦门北站），优先展示它。
        val place = data.placeName?.takeIf { it.isNotBlank() }
            ?: data.airportName?.takeIf { it.isNotBlank() }
            ?: data.city?.takeIf { it.isNotBlank() }
            ?: city
        val title = context.getString(
            when {
                isFlight && data.boardType == BOARD_TYPE_ARRIVALS ->
                    R.string.transport_arrival_flight_board_title
                isFlight -> R.string.transport_arrival_flight_title
                else -> R.string.transport_arrival_train_title
            },
            place
        )
        AppLog.logI("TransportArrivalDialog 展示${if (isFlight) "航班" else "列车"}到站信息，共 ${items.size} 条")

        AppDialogManager.showCustom(
            AppDialogConfig(
                title = title,
                cancelText = context.getString(R.string.apps_close),
                widthDp = 620
            ),
            content = { inflater, _ ->
                val scroll = MaxHeightScrollView(context).apply {
                    overScrollMode = View.OVER_SCROLL_NEVER
                    maxHeight =
                        (context.resources.displayMetrics.heightPixels * MAX_HEIGHT_RATIO).toInt()
                }
                val container = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.START
                }
                items.forEachIndexed { index, item ->
                    val row = ItemTransportArrivalBinding.inflate(inflater, container, false)
                    row.transportItemTitle.text = item.title.orEmpty()
                    row.transportItemArrivalTime.text = item.arrivalTime.orEmpty()
                    row.transportItemSubtitle.text = item.subtitle.orEmpty()
                    row.transportItemStatus.text = item.status.orEmpty()
                    row.transportItemStatus.visibility =
                        if (item.status.isNullOrBlank()) View.GONE else View.VISIBLE
                    row.transportItemStatus.setTextColor(
                        ContextCompat.getColor(
                            context,
                            statusColor(item.statusCode, item.delayedMinutes)
                        )
                    )
                    row.transportItemDetail.text = item.detail.orEmpty()
                    row.transportItemDetail.visibility =
                        if (item.detail.isNullOrBlank()) View.GONE else View.VISIBLE
                    container.addView(
                        row.root,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    )
                    if (index < items.lastIndex) {
                        container.addView(
                            View(context).apply {
                                setBackgroundColor(
                                    ContextCompat.getColor(context, R.color.divider)
                                )
                            },
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                (context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
                            )
                        )
                    }
                }
                scroll.addView(container)
                scroll
            }
        )
    }

    /** 接口异常时同样用弹窗给出明确反馈，避免只有语音播报。 */
    fun showError(context: Context, isFlight: Boolean, city: String, message: String) {
        val title = context.getString(
            if (isFlight) R.string.transport_arrival_flight_title
            else R.string.transport_arrival_train_title,
            city
        )
        AppDialogManager.showConfirm(
            AppDialogConfig(
                title = title,
                message = message,
                confirmText = context.getString(R.string.about_ok)
            )
        )
    }

    /** 大屏状态颜色：取消红、已到达绿、延误橙、其余青色。 */
    private fun statusColor(statusCode: String?, delayedMinutes: Int?): Int = when {
        statusCode == "cancelled" -> R.color.accent_red
        statusCode == "landed" -> R.color.order_status_green
        (delayedMinutes ?: 0) > 0 -> R.color.accent_orange
        else -> R.color.accent_cyan
    }

    private const val BOARD_TYPE_ARRIVALS = "arrivals"
    private const val MAX_ITEMS = 12
    private const val MAX_HEIGHT_RATIO = 0.65f
}
