package com.sven.cardesk.superserver

import com.sven.cardesk.core.log.AppLog
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * 极小的 root shell 封装，只用于部署固定路径的 MySuperServer 启动脚本。
 *
 * <p>执行内容全部来自本工程常量，不接受外部输入拼接，避免把任意命令注入
 * 到 root shell。root 权限仅用于安装/更新 `/data/adb/mycardesk` 下的服务端
 * 文件和看护脚本；业务能力仍然通过 MySuperServer 的 Binder 接口暴露。</p>
 */
internal object RootShell {

    private const val TAG = "RootShell"
    private const val DEFAULT_TIMEOUT_MS = 20_000L
    private const val ROOT_RETRY_INTERVAL_MS = 30_000L

    private val outputLock = Any()

    data class Result(val exitCode: Int, val output: String) {
        val success: Boolean get() = exitCode == 0
    }

    @Volatile
    private var available: Boolean = false

    @Volatile
    private var suBinary: String? = null

    /** root 不可用时缓存失败结果，避免每次重启都依次尝试 5 个 su 路径。 */
    @Volatile
    private var unavailableAtElapsedMs: Long = 0L

    /** Magisk / KernelSU / 其它 root 实现的常见 su 路径。 */
    private val suCandidates = listOf(
        "su",
        "/system/bin/su",
        "/product/bin/su",
        "/debug_ramdisk/su",
        "/sbin/su"
    )

    /** root 可用后缓存结果；失败结果也短暂缓存，过期后重新检测。 */
    /** 只读取已缓存的 root 判定结果，不触发 su 进程，供 UI 层快速判断是否隐藏 ADB 设置。 */
    fun isAvailableCached(): Boolean = available

    fun isAvailable(): Boolean {
        if (available) {
            return true
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - unavailableAtElapsedMs < ROOT_RETRY_INTERVAL_MS) {
            return false
        }
        val result = exec("id")
        val granted = result.success && result.output.contains("uid=0")
        if (granted) {
            available = true
            unavailableAtElapsedMs = 0L
            AppLog.logI("$TAG root 权限可用：${result.output.trim()}")
        } else {
            unavailableAtElapsedMs = now
            AppLog.logW("$TAG root 权限不可用：exit=${result.exitCode} output=${result.output.trim()}")
        }
        return granted
    }

    fun exec(command: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Result {
        return runSu(arrayOf("-c", command), null, timeoutMs)
    }

    fun execScript(script: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Result {
        return runSu(
            arrayOf("-c", "sh"),
            script.toByteArray(Charsets.UTF_8),
            timeoutMs
        )
    }

    /**
     * 以 root 身份写二进制文件。
     *
     * <p>不使用 shell 重定向拼接二进制内容，而是把 stdin 直接交给 `cat`，
     * 避免 base64 / 转义带来的体积和兼容性问题。</p>
     */
    fun writeFile(
        path: String,
        bytes: ByteArray,
        mode: String = "644",
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): Result {
        val quotedPath = shellQuote(path)
        return runSu(
            arrayOf(
                "-c",
                "mkdir -p ${shellQuote(path.substringBeforeLast('/'))} && " +
                        "cat > $quotedPath && chmod $mode $quotedPath"
            ),
            bytes,
            timeoutMs
        )
    }

    /**
     * 依次尝试常见 su 路径。首次成功后缓存实际路径，避免每次都在
     * Magisk / KernelSU 的不同目录布局上试错。
     */
    private fun runSu(
        arguments: Array<String>,
        stdin: ByteArray?,
        timeoutMs: Long
    ): Result {
        val candidates = suBinary?.let { listOf(it) } ?: suCandidates
        var last = Result(-1, "no su binary")
        for (candidate in candidates) {
            val result = runProcess(
                command = arrayOf(candidate) + arguments,
                stdin = stdin,
                timeoutMs = timeoutMs
            )
            if (result.exitCode != -1) {
                // su 可执行并返回了退出码（包括命令自身失败 / 被拒绝授权）；
                // 后续命令继续使用同一个路径，避免每次重复试错。
                suBinary = candidate
                return result
            }
            last = result
        }
        return last
    }

    fun writeTextFile(
        path: String,
        text: String,
        mode: String = "644",
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): Result = writeFile(path, text.toByteArray(Charsets.UTF_8), mode, timeoutMs)

    private fun runProcess(
        command: Array<String>,
        stdin: ByteArray?,
        timeoutMs: Long
    ): Result {
        var process: Process? = null
        try {
            process = ProcessBuilder(*command)
                .redirectErrorStream(true)
                .start()
            val stdout = ByteArrayOutputStream()
            val reader = Thread({
                runCatching {
                    process.inputStream.use { input ->
                        val buffer = ByteArray(8 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) {
                                break
                            }
                            synchronized(outputLock) {
                                stdout.write(buffer, 0, read)
                            }
                        }
                    }
                }
            }, "RootShellReader").apply {
                isDaemon = true
                start()
            }

            if (stdin != null) {
                runCatching {
                    process.outputStream.use { it.write(stdin) }
                }.onFailure {
                    AppLog.logW("$TAG 写入 root 进程 stdin 失败：${it.message}")
                }
            } else {
                runCatching { process.outputStream.close() }
            }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                AppLog.logW("$TAG root 命令超时：${command.joinToString(" ")}")
                runCatching { process.destroyForcibly() }
                process.waitFor(1, TimeUnit.SECONDS)
            }
            reader.join(1_000L)

            val output = synchronized(outputLock) {
                stdout.toString(Charsets.UTF_8.name())
            }
            val exitCode = if (finished) process.exitValue() else -1
            if (exitCode != 0) {
                AppLog.logW("$TAG root 命令失败 exit=$exitCode output=${output.trim()}")
            }
            return Result(exitCode, output)
        } catch (throwable: Throwable) {
            AppLog.logW("$TAG root 命令异常：${throwable.message}")
            return Result(-1, throwable.toString())
        } finally {
            runCatching { process?.destroy() }
        }
    }

    private fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }
}
