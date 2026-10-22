package com.sven.cardesk.core.log

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CrashHandler {

    private const val TAG = "CarDeskCrash"
    private const val CRASH_DIR = "crash"
    private val timeFormat = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault())

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { saveCrash(appContext, thread, throwable) }
                .onFailure { Log.w(TAG, "Unable to save crash log", it) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun crashDirectory(context: Context): File {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, CRASH_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun crashFiles(context: Context): List<File> {
        return crashDirectory(context).listFiles { file -> file.isFile }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    fun clearReported(context: Context, files: List<File>) {
        files.forEach { runCatching { it.delete() } }
    }

    private fun saveCrash(context: Context, thread: Thread, throwable: Throwable) {
        val dir = crashDirectory(context)
        val file = File(dir, "crash-${timeFormat.format(Date())}.log")
        file.writeText(
            buildString {
                appendLine("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())}")
                appendLine("线程：${thread.name}")
                appendLine(AppLog.deviceInfo(context))
                appendLine()
                appendLine(Log.getStackTraceString(throwable))
            }
        )
        AppLog.e("Uncaught exception on ${thread.name}", throwable)
    }
}
