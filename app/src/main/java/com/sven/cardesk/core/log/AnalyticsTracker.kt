package com.sven.cardesk.core.log

object AnalyticsTracker {

    fun track(event: String, params: Map<String, Any?> = emptyMap()) {
        AppLog.event(event, params)
    }
}
