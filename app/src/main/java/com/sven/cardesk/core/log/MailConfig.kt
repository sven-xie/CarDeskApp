package com.sven.cardesk.core.log

import com.sven.cardesk.BuildConfig

object MailConfig {

    val host: String = BuildConfig.MAIL_SMTP_HOST
    val port: String = BuildConfig.MAIL_SMTP_PORT
    val from: String = BuildConfig.MAIL_FROM
    val password: String = BuildConfig.MAIL_PASSWORD
    val recipients: List<String> = BuildConfig.MAIL_TO
        .split(',')
        .map { it.trim() }
        .filter { it.isNotBlank() }

    val configured: Boolean
        get() = host.isNotBlank() &&
                port.isNotBlank() &&
                from.isNotBlank() &&
                password.isNotBlank() &&
                recipients.isNotEmpty()
}
