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
        AppLog.logI("MediaNotificationListenerService 通知监听已连接")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        AppLog.logI("MediaNotificationListenerService 通知监听已断开")
    }
}
