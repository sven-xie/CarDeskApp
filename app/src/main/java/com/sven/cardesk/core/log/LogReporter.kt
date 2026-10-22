package com.sven.cardesk.core.log

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object LogReporter {

    private const val SUPPORT_EMAIL = "734959704@qq.com"
    private const val MAX_FILES_PER_TYPE = 5

    data class ReportResult(
        val file: File?,
        val launched: Boolean
    )

    fun share(context: Context, summary: String, contact: String): ReportResult {
        val report = buildReport(context, summary, contact) ?: return ReportResult(null, false)
        return ReportResult(report, shareReport(context, report, summary, contact))
    }

    fun shareReport(
        context: Context,
        report: File,
        summary: String,
        contact: String
    ): Boolean {
        val uri = runCatching {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                report
            )
        }.getOrNull() ?: return false

        val body = buildString {
            appendLine(summary)
            if (contact.isNotBlank()) {
                appendLine("联系方式：$contact")
            }
            appendLine()
            append(AppLog.deviceInfo(context))
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(SUPPORT_EMAIL))
            putExtra(Intent.EXTRA_SUBJECT, "车小伴日志上报")
            putExtra(Intent.EXTRA_TEXT, body)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(Intent.createChooser(intent, "选择邮件应用发送日志"))
            true
        }.getOrDefault(false)
    }

    fun buildReport(context: Context, summary: String, contact: String): File? {
        return runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
            val reportDir = File(context.cacheDir, "reports").apply { mkdirs() }
            val zipFile = File(reportDir, "car-desk-log-$stamp.zip")
            ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                val info = buildString {
                    appendLine("车小伴日志上报")
                    appendLine("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())}")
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

                val logFiles = AppLog.logFiles().take(MAX_FILES_PER_TYPE)
                logFiles.forEach { file ->
                    zip.putNextEntry(ZipEntry("log/${file.name}"))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                CrashHandler.crashFiles(context).take(MAX_FILES_PER_TYPE).forEach { file ->
                    zip.putNextEntry(ZipEntry("crash/${file.name}"))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            zipFile
        }.onFailure { AppLog.e("Unable to build log report", it) }.getOrNull()
    }
}
