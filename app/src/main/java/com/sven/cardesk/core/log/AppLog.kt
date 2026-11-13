package com.sven.cardesk.core.log

import android.content.Context
import android.os.Build
import android.util.Log
import com.sven.cardesk.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLog {

    private const val TAG = "xie"
    private const val KEEP_DAYS_MS = 3L * 24L * 60L * 60L * 1000L

    private val lock = Any()
    private val fileDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val lineDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())

    @Volatile
    private var logDir: File? = null

    /**
     * APP 日志与 MySuperServer 日志统一写入 APP 外部文件目录：
     * /storage/emulated/0/Android/data/com.sven.cardesk/files/log
     *
     * 该目录属于 APP 自身，分区存储下 APP 可以直接读取 superServer 生成的日志；
     * 不再使用公共 Documents 目录，也不做目录回退。
     */
    fun init(context: Context) {
        val externalRoot = context.getExternalFilesDir(null)
        if (externalRoot == null) {
            Log.w(TAG, "AppLog 无法获取 APP 外部文件目录")
            return
        }
        val myDir = File(externalRoot, "log")
        if (!myDir.exists() && !myDir.mkdirs()) {
            Log.w(TAG, "AppLog 无法创建日志目录：${myDir.absolutePath}")
            return
        }
        logDir = myDir
        cleanOldLogs(myDir)
        logI("AppLog 日志目录：${myDir.absolutePath}")
    }

    fun i(message: String) {
        if (BuildConfig.DEBUG) {
            Log.i(TAG, message)
        }
    }

    fun e(message: String) {
        if (BuildConfig.DEBUG) {
            Log.e(TAG, message)
        }
    }


    fun logI(message: String) = write("I", message)

    fun logW(message: String) = write("W", message)

    fun logE(message: String, throwable: Throwable? = null) {
        write("E", message)
        if (throwable != null) {
            write("E", Log.getStackTraceString(throwable))
        }
    }

    fun event(name: String, params: Map<String, Any?> = emptyMap()) {
        val detail = if (params.isEmpty()) {
            name
        } else {
            name + " " + params.entries.joinToString(" ") { "${it.key}=${it.value}" }
        }
        write("EVENT", detail)
    }

    fun logFiles(): List<File> = collectLogFiles()

    /** APP 自身写入的 app-yyyy-MM-dd.log。 */
    fun appLogFiles(): List<File> = collectLogFiles().filterNot { it.name.startsWith("super") }

    /** MySuperServer / UserService 写入的 super_yyyyMMdd.log 等日志。 */
    fun superServerLogFiles(): List<File> =
        collectLogFiles().filter { it.name.startsWith("super") }

    fun logDirectory(): File? = logDir

    /**
     * 收集日志目录下的全部 .log 文件（含 APP 与 superServer 日志）。
     */
    private fun collectLogFiles(): List<File> {
        val dir = logDir ?: return emptyList()
        val files = runCatching {
            dir.listFiles { file -> file.isFile && file.name.endsWith(".log", true) }
        }.getOrNull()
        return files?.asSequence().orEmpty()
            .distinctBy { it.absolutePath }
            .sortedByDescending { it.lastModified() }
            .toList()
    }

    private fun write(level: String, message: String) {
        when (level) {
            "E" -> Log.e(TAG, message)
            "W" -> Log.w(TAG, message)
            else -> Log.i(TAG, message)
        }
        val dir = logDir ?: return
        synchronized(lock) {
            runCatching {
                val file = File(dir, "app-${fileDateFormat.format(Date())}.log")
                file.appendText("${lineDateFormat.format(Date())} $level $message\n")
            }
        }
    }

    private fun cleanOldLogs(dir: File) {
        val cutoff = System.currentTimeMillis() - KEEP_DAYS_MS
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }

    fun deviceInfo(context: Context): String {
        val packageInfo = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
        return buildString {
            appendLine("品牌：${Build.BRAND}")
            appendLine("厂商：${Build.MANUFACTURER}")
            appendLine("型号：${Build.MODEL}")
            appendLine("系统：Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("APP 版本：${packageInfo?.versionName ?: "unknown"} (${packageInfo?.longVersionCode ?: 0})")
            append("包名：${context.packageName}")
        }
    }
}
