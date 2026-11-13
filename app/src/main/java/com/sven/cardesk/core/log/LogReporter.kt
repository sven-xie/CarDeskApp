package com.sven.cardesk.core.log

import android.content.Context
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.userservice.UserServiceClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object LogReporter {

    /**
     * 上报日志总大小上限：20MB。
     *
     * 超过上限时按文件修改时间从新到旧挑选；若最新一个文件自身就超过剩余额度，
     * 只截取该文件的最新（末尾）内容，确保压缩包内日志总大小不超过 20MB。
     */
    private const val MAX_TOTAL_LOG_BYTES = 20L * 1024L * 1024L

    data class SendResult(
        val success: Boolean,
        val file: File?,
        val error: String? = null
    ) : BaseBean()

    /** 参与上报的日志文件及其截取范围。 */
    private data class SelectedLog(
        val file: File,
        val totalSize: Long,
        val startOffset: Long,
        val length: Int
    ) {
        val truncated: Boolean get() = startOffset > 0L
        val includedSize: Long get() = length.toLong()
    }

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
            val allLogs = AppLog.logFiles()
            val selected = selectLogs(allLogs)
            val appLogs = selected.filterNot { it.file.name.startsWith("super") }
            val superLogs = selected.filter { it.file.name.startsWith("super") }
            val skippedCount = allLogs.size - selected.size
            val includedBytes = selected.sumOf { it.includedSize }
            AppLog.logI(
                "LogReporter 收集日志：共 ${allLogs.size} 个，上报 ${selected.size} 个" +
                        "（APP ${appLogs.size} 个，superServer ${superLogs.size} 个），" +
                        "大小 ${formatSize(includedBytes)}"
            )

            val failedLogs = mutableListOf<String>()
            val usedEntryNames = mutableSetOf<String>()
            ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                selected.forEach { item ->
                    val entryName = uniqueEntryName(item.file.name, usedEntryNames)
                    if (!zipLogFile(context, zip, "log/$entryName", item)) {
                        failedLogs += item.file.name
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
                    appendLogList("APP 日志", appLogs)
                    appendLogList("superServer 日志", superLogs)
                    appendLine(
                        "日志总大小：${formatSize(includedBytes)}" +
                                "（上限 ${formatSize(MAX_TOTAL_LOG_BYTES)}）"
                    )
                    if (skippedCount > 0) {
                        appendLine("超出 20MB，已省略 $skippedCount 个较早日志文件")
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

    private fun StringBuilder.appendLogList(
        title: String,
        logs: List<SelectedLog>
    ) {
        appendLine("$title：")
        if (logs.isEmpty()) {
            appendLine("- 无")
            return
        }
        logs.forEach { item ->
            if (item.truncated) {
                appendLine(
                    "- ${item.file.name}（仅保留最新 ${formatSize(item.includedSize)}，" +
                            "原文件 ${formatSize(item.totalSize)}）"
                )
            } else {
                appendLine("- ${item.file.name}（${formatSize(item.totalSize)}）")
            }
        }
    }

    /**
     * 按修改时间从新到旧选择日志，累计不超过 20MB。
     * 跨过上限的文件只取末尾最新内容，再往前的旧文件直接省略。
     */
    private fun selectLogs(files: List<File>): List<SelectedLog> {
        val selected = mutableListOf<SelectedLog>()
        var remaining = MAX_TOTAL_LOG_BYTES
        files.sortedByDescending { it.lastModified() }.forEach { file ->
            if (remaining <= 0L) return@forEach
            val size = runCatching { file.length() }.getOrDefault(0L)
            if (size <= 0L) return@forEach
            if (size <= remaining) {
                selected += SelectedLog(
                    file = file,
                    totalSize = size,
                    startOffset = 0L,
                    length = size.toInt()
                )
                remaining -= size
            } else {
                // 只保留文件末尾（最新）的内容。
                selected += SelectedLog(
                    file = file,
                    totalSize = size,
                    startOffset = size - remaining,
                    length = remaining.toInt()
                )
                remaining = 0L
            }
        }
        return selected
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
        item: SelectedLog
    ): Boolean {
        val bytes = readLogBytes(context, item) ?: run {
            AppLog.logW("LogReporter 日志不可读，已跳过：${item.file.absolutePath}")
            return false
        }
        return runCatching {
            zip.putNextEntry(ZipEntry(entryName))
            zip.write(bytes)
            zip.closeEntry()
            true
        }.getOrElse {
            AppLog.logW("LogReporter 打包日志失败：${item.file.name} ${it.message}")
            false
        }
    }

    private fun readLogBytes(context: Context, item: SelectedLog): ByteArray? {
        val source = readableFile(context, item.file) ?: return null
        return runCatching {
            RandomAccessFile(source, "r").use { raf ->
                raf.seek(item.startOffset)
                val output = ByteArrayOutputStream(item.length)
                val chunk = ByteArray(8 * 1024)
                var remaining = item.length
                while (remaining > 0) {
                    val read = raf.read(chunk, 0, minOf(chunk.size, remaining))
                    if (read < 0) break
                    output.write(chunk, 0, read)
                    remaining -= read
                }
                output.toByteArray()
            }
        }.getOrElse {
            AppLog.logW("LogReporter 读取日志失败：${item.file.name} ${it.message}")
            null
        }
    }

    /** 直接读取；失败时通过已连接的 UserService 复制到缓存目录再读取。 */
    private fun readableFile(context: Context, file: File): File? {
        val probe = runCatching { file.inputStream().use { it.read() } }
        if (probe.isSuccess) return file
        AppLog.logW(
            "LogReporter 直接读取日志失败：${file.name} ${probe.exceptionOrNull()?.message}"
        )
        return copyLogWithUserService(context, file)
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

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) {
            return String.format(Locale.US, "%.1f KB", kb)
        }
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }
}
