package com.sven.cardesk.core.log

import android.content.Context
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.userservice.UserServiceClient
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object LogReporter {

    /** APP 日志与 superServer 日志分别最多上报最近 6 个。 */
    private const val MAX_FILES_PER_TYPE = 6

    /** 单个日志文件最多打包 32MB，避免异常大文件导致内存溢出。 */
    private const val MAX_LOG_BYTES = 32 * 1024 * 1024

    data class SendResult(
        val success: Boolean,
        val file: File?,
        val error: String? = null
    ) : BaseBean()

    suspend fun send(context: Context, summary: String, contact: String): SendResult {
        AppLog.logI("LogReporter 开始上报日志反馈")
        val report = withContext(Dispatchers.IO) {
            buildReport(context, summary, contact)
        } ?: return SendResult(false, null, "日志整理失败")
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
            val appLogs = AppLog.appLogFiles().take(MAX_FILES_PER_TYPE)
            val superLogs = AppLog.superServerLogFiles().take(MAX_FILES_PER_TYPE)
            AppLog.logI(
                "LogReporter 收集日志：APP ${appLogs.size} 个，superServer ${superLogs.size} 个"
            )

            val failedLogs = mutableListOf<String>()
            val usedEntryNames = mutableSetOf<String>()
            ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                (appLogs + superLogs).forEach { file ->
                    val entryName = uniqueEntryName(file.name, usedEntryNames)
                    if (!zipLogFile(context, zip, "log/$entryName", file)) {
                        failedLogs += file.name
                    }
                }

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
                    appendLine("APP 日志：")
                    if (appLogs.isEmpty()) {
                        appendLine("- 无")
                    } else {
                        appLogs.forEach { appendLine("- ${it.name}") }
                    }
                    appendLine("superServer 日志：")
                    if (superLogs.isEmpty()) {
                        appendLine("- 无")
                    } else {
                        superLogs.forEach { appendLine("- ${it.name}") }
                    }
                    if (failedLogs.isNotEmpty()) {
                        appendLine()
                        appendLine("未能读取的日志：")
                        failedLogs.forEach { appendLine("- $it") }
                    }
                    appendLine()
                    append(AppLog.deviceInfo(context))
                }
                zip.putNextEntry(ZipEntry("report.txt"))
                zip.write(info.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            // 复制到缓存目录的日志已经打进压缩包，及时清理避免占用空间。
            File(context.cacheDir, "logs").listFiles()?.forEach { copy ->
                runCatching { copy.delete() }
            }
            zipFile
        }.onFailure { AppLog.logE("LogReporter 日志压缩包生成失败：${it.message}", it) }.getOrNull()
    }

    private fun uniqueEntryName(name: String, used: MutableSet<String>): String {
        if (used.add(name)) return name
        var index = 2
        while (true) {
            val candidate = "$index-$name"
            if (used.add(candidate)) return candidate
            index++
        }
    }

    private fun zipLogFile(
        context: Context,
        zip: ZipOutputStream,
        entryName: String,
        file: File
    ): Boolean {
        val bytes = runCatching {
            openLogStream(context, file)?.use { readLogBytes(it) }
        }.getOrNull()
        if (bytes == null) {
            AppLog.logW("LogReporter 日志不可读，已跳过：${file.absolutePath}")
            return false
        }
        return runCatching {
            zip.putNextEntry(ZipEntry(entryName))
            zip.write(bytes)
            zip.closeEntry()
            true
        }.getOrElse {
            AppLog.logW("LogReporter 打包日志失败：${file.name} ${it.message}")
            false
        }
    }

    private fun readLogBytes(input: InputStream): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (output.size() < MAX_LOG_BYTES) {
            val read = input.read(chunk)
            if (read < 0) break
            output.write(chunk, 0, minOf(read, MAX_LOG_BYTES - output.size()))
        }
        return output.toByteArray()
    }

    /**
     * 读取日志文件。root / app_process 生成的 superServer 日志权限可能只允许
     * 其自身读取，此时通过已连接的 UserService 以 root/shell 身份复制一份到
     * APP 缓存目录后再读取，保证 superServer 日志能一起上报。
     */
    private fun openLogStream(context: Context, file: File): InputStream? {
        val direct = runCatching { file.inputStream() }
        direct.getOrNull()?.let { return it }
        AppLog.logW(
            "LogReporter 直接读取日志失败：${file.name} ${direct.exceptionOrNull()?.message}"
        )
        val copied = copyLogWithUserService(context, file) ?: return null
        return runCatching { copied.inputStream() }.getOrNull()
    }

    private fun copyLogWithUserService(context: Context, file: File): File? {
        // 只复用已经建立的 UserService，避免上报流程主动拉起服务端导致卡顿。
        val service = UserServiceClient.get() ?: return null
        val targetDir = File(context.cacheDir, "logs").apply { mkdirs() }
        val target = File(targetDir, file.name)
        val command = "cat ${shellQuote(file.absolutePath)} > ${shellQuote(target.absolutePath)}" +
                " && chmod 644 ${shellQuote(target.absolutePath)}"
        val result = runCatching { service.execShell(command) }.getOrNull()
        if (result == null || result.startsWith("failed:")) {
            AppLog.logW("LogReporter 复制日志失败：${file.name} $result")
            return null
        }
        return target.takeIf { it.isFile && it.length() > 0 }
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
