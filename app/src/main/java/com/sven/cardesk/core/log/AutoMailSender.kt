package com.sven.cardesk.core.log

import java.io.File
import java.util.Properties
import javax.activation.CommandMap
import javax.activation.DataHandler
import javax.activation.FileDataSource
import javax.activation.MailcapCommandMap
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart
import javax.mail.internet.MimeUtility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object AutoMailSender {

    init {
        (CommandMap.getDefaultCommandMap() as? MailcapCommandMap)?.apply {
            addMailcap("text/plain;; x-java-content-handler=com.sun.mail.handlers.text_plain")
            addMailcap("text/html;; x-java-content-handler=com.sun.mail.handlers.text_html")
            addMailcap("multipart/*;; x-java-content-handler=com.sun.mail.handlers.multipart_mixed")
            addMailcap("message/rfc822;; x-java-content-handler=com.sun.mail.handlers.message_rfc822")
        }
    }

    suspend fun send(
        subject: String,
        content: String,
        attachments: List<File>
    ): Result<Unit> = withContext(Dispatchers.IO) {
        AppLog.logI("AutoMailSender 开始发送邮件，附件 ${attachments.size} 个")
        runCatching {
            check(MailConfig.configured) { "邮件服务未配置" }
            val properties = Properties().apply {
                put("mail.smtp.host", MailConfig.host)
                put("mail.smtp.port", MailConfig.port)
                put("mail.smtp.auth", "true")
                put("mail.smtp.connectiontimeout", "30000")
                put("mail.smtp.timeout", "30000")
                if (MailConfig.port == "465") {
                    put("mail.smtp.socketFactory.port", MailConfig.port)
                    put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory")
                    put("mail.smtp.socketFactory.fallback", "false")
                    put("mail.smtp.ssl.enable", "true")
                } else {
                    put("mail.smtp.starttls.enable", "true")
                    put("mail.smtp.starttls.required", "true")
                }
            }
            val session = Session.getInstance(
                properties,
                object : Authenticator() {
                    override fun getPasswordAuthentication(): PasswordAuthentication {
                        return PasswordAuthentication(MailConfig.from, MailConfig.password)
                    }
                }
            )
            val message = MimeMessage(session).apply {
                setFrom(InternetAddress(MailConfig.from, "车小伴", "UTF-8"))
                setRecipients(
                    Message.RecipientType.TO,
                    MailConfig.recipients.map { InternetAddress(it) }.toTypedArray()
                )
                this.subject = subject
                val multipart = MimeMultipart()
                multipart.addBodyPart(MimeBodyPart().apply {
                    setText(content, "UTF-8")
                })
                attachments.forEach { file ->
                    multipart.addBodyPart(MimeBodyPart().apply {
                        dataHandler = DataHandler(FileDataSource(file))
                        fileName = MimeUtility.encodeText(file.name)
                    })
                }
                setContent(multipart)
                saveChanges()
            }
            Transport.send(message)
            AppLog.logI("AutoMailSender 邮件发送成功")
        }.onFailure {
            AppLog.logE("AutoMailSender 邮件发送失败：${it.message}", it)
        }
    }
}
