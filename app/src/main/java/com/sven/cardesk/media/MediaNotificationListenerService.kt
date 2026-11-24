package com.sven.cardesk.media

import android.service.notification.NotificationListenerService
import com.sven.cardesk.core.log.AppLog

/**
 * 面向非平台签名构建的可选回退方案。在系统镜像上 CarDesk 直接使用
 * MEDIA_CONTENT_CONTROL；如果改为授予通知使用权，
 * MediaSessionManager 即可通过该组件观察媒体会话。
 */
class MediaNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        AppLog.logI("MediaNotificationListenerService 通知监听已连接")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance === this) {
            instance = null
        }
        AppLog.logI("MediaNotificationListenerService 通知监听已断开")
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    companion object {
        /** 当前已连接的通知监听实例，退出 APP 时用于主动解绑。 */
        @Volatile
        var instance: MediaNotificationListenerService? = null
            private set
    }
}
