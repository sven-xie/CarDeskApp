package com.sven.cardesk.superserver

import android.content.Context
import android.os.Process
import com.sven.cardesk.adb.AdbConnection
import com.sven.cardesk.adb.AdbCrypto
import com.sven.cardesk.adb.AdbStream
import com.sven.cardesk.adb.MyAdbBase64
import com.sven.cardesk.adb.Push
import com.sven.cardesk.adb.TcpChannel
import com.sven.cardesk.core.log.AppLog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 通过 127.0.0.1:5555 连接设备 adbd 的最小 ADB Host 客户端。
 *
 * <p>参考 CarPhoneExtention 的 adbServer 启动方式：</p>
 * 1. 使用本地 RSA key 与 adbd 认证；
 * 2. 通过 `echo` 探针 + `shell:` 通道确认 ADB 连接真实可用；
 * 3. 未启动时先 push Jar 到 `/data/local/tmp`，再在受控 shell 流中
 *    `exec app_process` 托管启动服务端，并持续读取输出；
 * 4. 连接失效时自动断开重连；APP 进程退出时 shell 流关闭，服务端随之退出。
 */
internal class LocalAdbClient(private val context: Context) {

    private companion object {
        const val TAG = "LocalAdbClient"
        const val ADB_HOST = "127.0.0.1"
        const val ADB_PORT = 5555
        const val ADB_CONNECT_TIMEOUT_MS = 8_000L
        const val SHELL_TIMEOUT_MS = 8_000L
        const val PUSH_TIMEOUT_MS = 60_000L
        const val HEALTH_PROBE_TIMEOUT_MS = 3_000L
        const val HEALTH_MARKER = "MYCAR_ADB_OK"
        const val MAX_START_OUTPUT_BYTES = 4 * 1024
    }

    private val lock = Any()
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "LocalAdbClient").apply { isDaemon = true }
    }

    private var connection: AdbConnection? = null
    private var serverSocket: Socket? = null
    private var serverShell: AdbStream? = null
    private var adbCrypto: AdbCrypto? = null

    /** 最近一次托管启动的 shell 输出，用于启动失败时诊断。 */
    @Volatile
    var lastStartOutput: String = ""
        private set

    fun isConnected(): Boolean = connection?.isConnected == true

    /**
     * 确保 ADB 连接不仅“看起来已连接”，而且 shell 通道真的可用。
     *
     * <p>adbd 重启、无线调试端口变化或 socket 半关闭后，[AdbConnection.isConnected]
     * 可能仍为 true，但后续 shell 命令会静默丢失。这里用 echo 探针确认，
     * 无响应时主动断开并重新认证。</p>
     */
    fun ensureHealthyConnection(): Boolean {
        if (!isConnected() && !connect()) {
            return false
        }
        val probe = runShell("echo $HEALTH_MARKER", HEALTH_PROBE_TIMEOUT_MS)
        if (probe.contains(HEALTH_MARKER)) {
            return true
        }
        AppLog.logW("$TAG ADB shell 无响应，重新建立连接")
        close()
        return connect()
    }

    fun connect(): Boolean {
        synchronized(lock) {
            if (isConnected()) {
                return true
            }
            closeLocked()
            try {
                val crypto = loadOrCreateCrypto()
                val socket = Socket()
                socket.connect(
                    InetSocketAddress(ADB_HOST, ADB_PORT),
                    ADB_CONNECT_TIMEOUT_MS.toInt()
                )
                socket.tcpNoDelay = true

                val newConnection = AdbConnection.create(TcpChannel(socket), crypto)
                val future = executor.submit { newConnection.connect() }
                try {
                    future.get(ADB_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (timeout: TimeoutException) {
                    runCatching { newConnection.close() }
                    throw IOException("ADB connect timeout", timeout)
                } catch (error: Throwable) {
                    runCatching { newConnection.close() }
                    throw error
                }

                if (!newConnection.isConnected) {
                    runCatching { newConnection.close() }
                    throw IOException("ADB connect failed")
                }

                connection = newConnection
                serverSocket = socket
                AppLog.logI("$TAG 已连接 ADB $ADB_HOST:$ADB_PORT")
                return true
            } catch (error: Throwable) {
                AppLog.logW(
                    "$TAG 连接 ADB $ADB_HOST:$ADB_PORT 失败：" + error.message +
                            "；请确认设备已开启网络 ADB 并授权本应用密钥"
                )
                closeLocked()
                return false
            }
        }
    }

    /**
     * 判断 MySuperServer 是否已经启动。已启动时不再重复启动。
     */
    fun isSuperServerRunning(): Boolean {
        val pid = runShell("pidof ${SuperServerConstants.PROCESS_NAME} 2>/dev/null").trim()
        if (pid.isNotEmpty() && pid != "0") {
            AppLog.logI("$TAG MySuperServer 已运行，pid=$pid")
            return true
        }
        val byClass = runShell(
            "ps -A -o NAME,ARGS 2>/dev/null | grep ${SuperServerConstants.SERVER_CLASS} " +
                    "| grep -v grep | grep -v CLASSPATH | grep -v nohup"
        )
        if (byClass.contains(SuperServerConstants.SERVER_CLASS)) {
            AppLog.logI("$TAG MySuperServer 已运行（class 检测）")
            return true
        }
        val ps = runShell(
            "ps -A | grep ${SuperServerConstants.PROCESS_NAME} | grep -v grep"
        )
        val running = ps.contains(SuperServerConstants.PROCESS_NAME)
        if (running) {
            AppLog.logI("$TAG MySuperServer 已运行（ps 检测）去停止，重启MySuperServer")
        }
        return running
    }

    /**
     * 确保设备上的服务端 Jar 存在。文件名包含 versionCode 和内容哈希，
     * APP 升级或服务端 Jar 变化后都会重新推送。
     */
    fun ensureServerJar(versionCode: Long, inputFactory: () -> InputStream): String? {
        synchronized(lock) {
            val jarBytes = runCatching { inputFactory().use { it.readBytes() } }.getOrElse {
                AppLog.logW("$TAG 读取本地 superserver.jar 失败：${it.message}")
                return null
            }
            val hash = jarHash(jarBytes)
            val remotePath =
                SuperServerConstants.REMOTE_JAR_PREFIX + versionCode + "_" + hash + ".jar"
            val exists = runShell("ls $remotePath 2>/dev/null").contains(remotePath)
            if (exists) {
                AppLog.logI("$TAG MySuperServer Jar 已存在：$remotePath")
                return remotePath
            }

            AppLog.logI("$TAG 推送 MySuperServer Jar 到 $remotePath")
            runShell("rm -f ${SuperServerConstants.REMOTE_JAR_PREFIX}*.jar")
            val pushed = runCatching {
                val conn = connection ?: throw IOException("ADB not connected")
                val future = executor.submit<Boolean> {
                    Push(conn, ByteArrayInputStream(jarBytes), remotePath).execute()
                    true
                }
                future.get(PUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }.onFailure {
                AppLog.logW("$TAG 推送 MySuperServer Jar 失败：${it.message}")
            }.getOrDefault(false)

            if (!pushed) {
                // Push 失败可能让 sync 流处于异常状态；关闭连接，下次重新建立。
                closeLocked()
                return null
            }
            val verified = runShell("ls $remotePath 2>/dev/null").contains(remotePath)
            AppLog.logI("$TAG Jar 推送完成，verified=$verified，path=$remotePath")
            return if (verified) remotePath else null
        }
    }

    private fun jarHash(bytes: ByteArray): String {
        return runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(12)
        }.getOrDefault("unknown")
    }

    /**
     * 启动 MySuperServer。调用方必须先通过 [isSuperServerRunning] 判断，
     * 已启动时不要重复调用。
     *
     * <p>服务端以 `exec app_process` 的形式运行在受控 ADB shell 流中，
     * 由 [serverShell] 持有并持续读取输出。这样可以避免部分 ROM 在
     * shell 流关闭时把 `nohup` 后台子进程一起回收。</p>
     */
    fun startSuperServer(
        remoteJar: String,
        packageName: String,
        token: String,
        userId: Int
    ): Boolean {
        synchronized(lock) {
            val conn = connection?.takeIf { it.isConnected } ?: return false
            // 关闭上一次托管的服务端 shell；同一时间只保留一个实例。
            runCatching { serverShell?.close() }
            serverShell = null
            lastStartOutput = ""

            // 不再使用 `setsid nohup ... &`：部分 ROM 上 adbd 关闭 shell 流时
            // 会连带回收后台进程，导致“启动命令执行了但进程立刻消失”。
            // 这里把 app_process 直接 exec 在 ADB shell 流里，由 LocalAdbClient
            // 持续持有并读取，APP 存活期间服务端就稳定存活。
            val command = "CLASSPATH=$remoteJar exec /system/bin/app_process /system/bin " +
                    "--nice-name=${SuperServerConstants.PROCESS_NAME} " +
                    "${SuperServerConstants.SERVER_CLASS} $packageName $token $userId ${Process.myUid()}"
            AppLog.logI("$TAG 启动命令：$command")
            return try {
                val stream = conn.open("shell:$command")
                serverShell = stream
                executor.execute {
                    val output = ByteArrayOutputStream()
                    try {
                        while (true) {
                            val data = stream.read() ?: break
                            if (output.size() < MAX_START_OUTPUT_BYTES) {
                                output.write(data)
                                lastStartOutput = output.toString("UTF-8")
                            }
                        }
                    } catch (ignore: IOException) {
                        // Shell closed.
                    } catch (ignore: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    AppLog.logI("$TAG MySuperServer shell 已结束：${lastStartOutput.take(300)}")
                    if (serverShell === stream) {
                        serverShell = null
                    }
                }
                AppLog.logI("$TAG 已托管启动 MySuperServer：$remoteJar")
                true
            } catch (error: Throwable) {
                serverShell = null
                AppLog.logW("$TAG 启动 MySuperServer 失败：${error.message}")
                false
            }
        }
    }

    fun runShell(command: String, timeoutMs: Long = SHELL_TIMEOUT_MS): String {
        synchronized(lock) {
            val conn = connection?.takeIf { it.isConnected } ?: return ""
            val stream = try {
                conn.open("shell:$command")
            } catch (error: Throwable) {
                AppLog.logW("$TAG open shell 失败：${error.message}")
                return ""
            }

            val future = executor.submit<String> {
                val output = ByteArrayOutputStream()
                try {
                    while (true) {
                        val data = stream.read() ?: break
                        output.write(data)
                    }
                } catch (ignore: IOException) {
                    // Stream closed: normal end of a shell command.
                }
                output.toString("UTF-8")
            }

            return try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (timeout: TimeoutException) {
                AppLog.logW("$TAG shell 超时：$command")
                runCatching { stream.close() }
                ""
            } catch (error: Throwable) {
                AppLog.logW("$TAG shell 失败：${error.message}")
                runCatching { stream.close() }
                ""
            } finally {
                runCatching { stream.close() }
            }
        }
    }

    fun close() {
        synchronized(lock) {
            closeLocked()
        }
    }

    private fun closeLocked() {
        runCatching { serverShell?.close() }
        serverShell = null
        runCatching { connection?.close() }
        connection = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun loadOrCreateCrypto(): AdbCrypto {
        adbCrypto?.let { return it }
        val base64 = MyAdbBase64()
        val privateKey = File(context.filesDir, "adb_private_key")
        val publicKey = File(context.filesDir, "adb_public_key")

        if (privateKey.exists() && publicKey.exists()) {
            runCatching {
                AdbCrypto.loadAdbKeyPair(base64, privateKey, publicKey)
            }.onSuccess {
                adbCrypto = it
                return it
            }.onFailure {
                AppLog.logW("$TAG 读取 ADB 密钥失败，将重新生成：${it.message}")
            }
        }

        val crypto = AdbCrypto.generateAdbKeyPair(base64)
        crypto.saveAdbKeyPair(privateKey, publicKey)
        adbCrypto = crypto
        AppLog.logI("$TAG 已生成 ADB 密钥：${privateKey.absolutePath}")
        return crypto
    }
}
