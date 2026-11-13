package com.sven.cardesk.core.log

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import com.sven.cardesk.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLog {

    private const val TAG = "xie"
    private const val KEEP_DAYS_MS = 3L * 24L * 60L * 60L * 1000L

    /** MySuperServer 服务端在 APP 外部文件目录不可写时的回退日志目录。 */
    private const val FALLBACK_LOG_DIR = "/data/local/tmp/carDesk/log"

    private val lock = Any()
    private val fileDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val lineDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())

    @Volatile
    private var logDir: File? = null

    /** APP 外部文件目录等回退日志目录（MySuperServer 可能写在这里）。 */
    @Volatile
    private var extraLogDirs: List<File> = emptyList()

    fun init(context: Context) {
        // 先记录附加目录：即使公共 Documents 目录创建失败，
        // 也要能收集 superServer 写在 APP 外部文件目录里的日志。
        extraLogDirs = buildList {
            context.getExternalFilesDir(null)?.let { add(File(it, "log")) }
            add(File(FALLBACK_LOG_DIR))
        }
        val documentsDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "carDesk"
        )
        if (!documentsDir.exists() && !documentsDir.mkdirs()) {
            Log.w(TAG, "AppLog 无法创建日志目录1：${documentsDir.absolutePath}")
            return
        }
        val myDir = File(documentsDir, "log")
        if (!myDir.exists() && !myDir.mkdirs()) {
            Log.w(TAG, "AppLog 无法创建日志目录2：${myDir.absolutePath}")
            return
        }
        logDir = myDir
        cleanOldLogs(myDir)
        extraLogDirs.forEach { cleanOldLogs(it) }
        logI(
            "AppLog 日志目录：${myDir.absolutePath}；" +
                    "附加目录：${extraLogDirs.joinToString { it.absolutePath }}"
        )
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
     * 收集主日志目录与回退目录下的全部 .log 文件。
     *
     * APP 自身日志写在公共 Documents 目录；superServer 日志默认写在 APP 外部
     * files/log（分区存储下 APP 才能读取），历史版本可能写在公共 Documents
     * 目录或 /data/local/tmp/carDesk/log。上报时必须统一扫描这些目录，
     * 否则 superServer 的日志不会被打进日志压缩包。
     */
    private fun collectLogFiles(): List<File> {
        val dirs = buildList {
            logDir?.let(::add)
            addAll(extraLogDirs)
        }.distinctBy { it.absolutePath }
        return dirs.asSequence()
            .flatMap { dir ->
                val files = runCatching {
                    dir.listFiles { file -> file.isFile && file.name.endsWith(".log", true) }
                }.getOrNull()
                files?.asSequence().orEmpty()
            }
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
