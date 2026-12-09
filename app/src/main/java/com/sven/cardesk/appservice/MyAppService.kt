package com.sven.cardesk.appservice

import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.WindowAppSleepEvent
import com.sven.cardesk.data.WindowTopActivityEvent
import com.sven.cardesk.media.MediaKeyRouter
import org.greenrobot.eventbus.EventBus
import org.json.JSONObject

/**
 * APP 进程暴露给 MySuperServer 的 Binder。
 *
 * <p>服务端通过 {@code IMyAppService.sendMsg(jsonStr)} 主动通知 APP，
 * 例如检测到某个窗口的第三方应用进程被系统强制回收。所有消息统一走
 * jsonStr，方便后续扩展事件类型而不改 AIDL。</p>
 */
object MyAppService : IMyAppService.Stub() {
    private const val TYPE_WINDOW_APP_SLEEP = "window_app_sleep"
    private const val TYPE_WINDOW_TOP_ACTIVITY = "window_top_activity"
    private const val TYPE_MEDIA_KEY_ACTION = "media_key_action"

    override fun sendMsg(jsonStr: String?) {
        if (jsonStr.isNullOrBlank()) return
        AppLog.logI("MyAppService 收到服务端消息：$jsonStr")
        runCatching {
            val json = JSONObject(jsonStr)
            when (val type = json.optString("type")) {
                TYPE_WINDOW_APP_SLEEP -> {
                    val packageName = json.optString("packageName")
                    if (packageName.isBlank()) return@runCatching
                    EventBus.getDefault().post(
                        WindowAppSleepEvent(
                            packageName = packageName,
                            displayId = json.optInt("displayId", -1)
                        )
                    )
                }

                TYPE_WINDOW_TOP_ACTIVITY -> {
                    EventBus.getDefault().post(
                        WindowTopActivityEvent(
                            packageName = json.optString("packageName"),
                            displayId = json.optInt("displayId", -1),
                            topActivity = json.optString("topActivity")
                                .takeIf { it.isNotBlank() }
                        )
                    )
                }

                TYPE_MEDIA_KEY_ACTION -> {
                    MediaKeyRouter.handleRemoteAction(json.optString("action"))
                }

                else -> AppLog.logW("MyAppService 未知消息类型：$type")
            }
        }.onFailure {
            AppLog.logW("MyAppService 解析消息失败：${it.message}")
        }
    }
}
