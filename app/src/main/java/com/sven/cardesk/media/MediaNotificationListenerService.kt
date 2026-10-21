package com.sven.cardesk.media

import android.service.notification.NotificationListenerService

/**
 * Optional fallback for non-platform builds. On the system image CarDesk uses
 * MEDIA_CONTENT_CONTROL directly; if notification access is granted instead,
 * MediaSessionManager can use this component to observe media sessions.
 */
class MediaNotificationListenerService : NotificationListenerService()
