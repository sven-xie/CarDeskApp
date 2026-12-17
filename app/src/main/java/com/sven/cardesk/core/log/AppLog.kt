package com.sven.cardesk.core.log

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.sven.cardesk.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

object AppLog {

    private const val TAG = "xie"
    private const val KEEP_DAYS_MS = 3L * 24L * 60L * 60L * 1000L

    /** 待写入日志上限，避免异常刷屏时无限占用内存。 */
    private const val MAX_PENDING_LINES = 2_000

    private data class LogEntry(val level: String, val message: String)

    private val lock = Any()
    private val pendingLock = Any()
    private val pendingLines = ArrayDeque<LogEntry>()
    private var writerThread: HandlerThread? = null
    @Volatile
    private var writerHandler: Handler? = null
    private var flushScheduled = false

    /** 只在日志写入线程中使用，避免多线程格式化开销与线程安全问题。 */
    private val fileDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val lineDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())

    @Volatile
    private var logDir: File? = null

    /** 旧版日志目录：/storage/emulated/0/Android/data/com.sven.cardesk/files/log，只读兼容。 */
    @Volatile
    private var legacyLogDir: File? = null

    /**
     * 共享日志目录：/storage/emulated/0/Android/media/com.sven.cardesk/log
     *
     * <p>Android 11+ 分区存储禁止其他 APP（包括 MANAGE_EXTERNAL_STORAGE 和系统签名 APP）
     * 访问 `/Android/data/<其他包名>`，但 `/Android/media` 属于共享存储：
     * 业务 APP 可通过 getExternalMediaDirs() 直接读写自己的目录，SuperServer APP
     * 持有 MANAGE_EXTERNAL_STORAGE 时可读写同一目录，root/shell 进程也可直接写入。
     * 这样 APP 日志与 SuperServer 日志统一落盘，反馈上报可以直接打包。</p>
     */
    @Suppress("DEPRECATION")
    fun init(context: Context) {
        val mediaRoot = context.externalMediaDirs
            ?.filterNotNull()
            ?.firstOrNull()
            ?: File(
                Environment.getExternalStorageDirectory(),
                "Android/media/${context.packageName}"
            )
        val myDir = File(mediaRoot, "log")
        if ((!myDir.isDirectory && !myDir.mkdirs()) || !myDir.canWrite()) {
            Log.w(TAG, "AppLog 无法使用共享日志目录：${myDir.absolutePath}")
            // 极端情况下退回 APP 自身外部目录，至少保证 APP 日志不丢。
            val fallbackRoot = context.getExternalFilesDir(null) ?: return
            val fallbackDir = File(fallbackRoot, "log")
            if ((!fallbackDir.isDirectory && !fallbackDir.mkdirs()) || !fallbackDir.canWrite()) {
                Log.w(TAG, "AppLog 无法创建日志目录：${fallbackDir.absolutePath}")
                return
            }
            logDir = fallbackDir
            cleanOldLogs(fallbackDir)
            logI("AppLog 日志目录（回退）：${fallbackDir.absolutePath}")
            return
        }
        logDir = myDir
        legacyLogDir = context.getExternalFilesDir(null)
            ?.let { File(it, "log") }
            ?.takeIf { it.absolutePath != myDir.absolutePath }
        cleanOldLogs(myDir)
        logI("AppLog 共享日志目录：${myDir.absolutePath}")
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
        val files = ArrayList<File>()
        val dirs = listOfNotNull(logDir, legacyLogDir)
        dirs.forEach { dir ->
            runCatching {
                dir.listFiles { file -> file.isFile && file.name.endsWith(".log", true) }
            }.getOrNull()?.forEach { files.add(it) }
        }
        // 新共享目录优先，旧目录同名日志忽略；旧目录里独有的历史日志仍参与上报。
        return files
            .distinctBy { it.name }
            .sortedByDescending { it.lastModified() }
    }

    /**
     * 日志写入改为后台串行队列：调用线程只负责入队，文件 IO 与时间格式化全部在
     * AppLogWriter 线程完成，避免主线程因日志刷屏产生卡顿。
     */
    private fun write(level: String, message: String) {
        when (level) {
            "E" -> Log.e(TAG, message)
            "W" -> Log.w(TAG, message)
            else -> Log.i(TAG, message)
        }
        if (logDir == null) return
        val handler = ensureWriter() ?: return
        synchronized(pendingLock) {
            if (pendingLines.size >= MAX_PENDING_LINES) {
                pendingLines.pollFirst()
            }
            pendingLines.addLast(LogEntry(level, message))
            if (flushScheduled) return
            flushScheduled = true
        }
        handler.post { drainPending() }
    }

    private fun ensureWriter(): Handler? {
        synchronized(pendingLock) {
            writerHandler?.let { return it }
            val thread = HandlerThread("AppLogWriter").apply { start() }
            writerThread = thread
            return Handler(thread.looper).also { writerHandler = it }
        }
    }

    private fun drainPending() {
        val batch = StringBuilder()
        val dir = logDir
        var date = ""
        synchronized(pendingLock) {
            if (pendingLines.isEmpty()) {
                flushScheduled = false
                return
            }
            val now = Date()
            date = fileDateFormat.format(now)
            while (pendingLines.isNotEmpty()) {
                val entry = pendingLines.pollFirst() ?: break
                batch.append(lineDateFormat.format(now))
                    .append(' ')
                    .append(entry.level)
                    .append(' ')
                    .append(entry.message)
                    .append('\n')
                // 单批限制大小，避免异常刷屏时一次写盘过久。
                if (batch.length > 64 * 1024) break
            }
            flushScheduled = false
        }
        if (dir != null && batch.isNotEmpty()) {
            synchronized(lock) {
                runCatching {
                    File(dir, "app-$date.log").appendText(batch.toString())
                }
            }
        }
        // 本批次达到大小上限或期间又有新日志入队时，继续下一批。
        val scheduleNext = synchronized(pendingLock) {
            if (pendingLines.isNotEmpty() && !flushScheduled) {
                flushScheduled = true
                true
            } else {
                false
            }
        }
        if (scheduleNext) {
            writerHandler?.post { drainPending() }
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
