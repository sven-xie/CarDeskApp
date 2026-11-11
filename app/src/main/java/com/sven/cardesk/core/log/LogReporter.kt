package com.sven.cardesk.core.log

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.sven.cardesk.data.BaseBean

object LogReporter {

    private const val MAX_FILES_PER_TYPE = 6

    data class SendResult(
        val success: Boolean,
        val file: File?,
        val error: String? = null
    ) : BaseBean()

    suspend fun send(context: Context, summary: String, contact: String): SendResult {
        AppLog.logI("LogReporter 开始上报日志反馈")
        val report = buildReport(context, summary, contact)
            ?: return SendResult(false, null, "日志整理失败")
        val body = buildString {
            appendLine(summary)
            if (contact.isNotBlank()) {
                appendLine("联系方式：$contact")
            }
            appendLine()
            append(AppLog.deviceInfo(context))
        }
        val result = AutoMailSender.send("车小伴日志上报", body, listOf(report))
        result.onSuccess {
            runCatching { report.delete() }
            AppLog.logI("LogReporter 日志上报成功")
            AnalyticsTracker.track("log_mail_sent")
        }.onFailure {
            AppLog.logE("LogReporter 日志上报失败：${it.message}", it)
            AnalyticsTracker.track("log_mail_failed")
        }
        return SendResult(
            success = result.isSuccess,
            file = report,
            error = result.exceptionOrNull()?.message
        )
    }

    fun buildReport(context: Context, summary: String, contact: String): File? {
        return runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
            val reportDir = File(context.cacheDir, "reports").apply { mkdirs() }
            val zipFile = File(reportDir, "car-desk-log-$stamp.zip")
            ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                val info = buildString {
                    appendLine("车小伴日志上报")
                    appendLine(
                        "时间：${
                            SimpleDateFormat(
                                "yyyy-MM-dd HH:mm:ss",
                                Locale.getDefault()
                            ).format(Date())
                        }"
                    )
                    if (contact.isNotBlank()) {
                        appendLine("联系方式：$contact")
                    }
                    appendLine()
                    appendLine("反馈内容：")
                    appendLine(summary)
                    appendLine()
                    append(AppLog.deviceInfo(context))
                }
                zip.putNextEntry(ZipEntry("report.txt"))
                zip.write(info.toByteArray(Charsets.UTF_8))
                zip.closeEntry()

                AppLog.logFiles().take(MAX_FILES_PER_TYPE).forEach { file ->
                    zip.putNextEntry(ZipEntry("log/${file.name}"))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            zipFile
        }.onFailure { AppLog.logE("LogReporter 日志压缩包生成失败：${it.message}", it) }.getOrNull()
    }
}
