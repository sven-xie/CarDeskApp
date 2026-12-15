package com.sven.cardesk.adb

import android.content.Context
import android.os.Build
import com.sven.cardesk.core.log.AppLog
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit

/**
 * 基于 libadb-android 的本地 ADB 连接管理器。
 *
 * <p>负责三件事：</p>
 * 1. 与无线调试配对端口完成 SPAKE2 配对（[pairDevice]）；</p>
 * 2. 连接无线调试的 TLS 端口并发送 `tcpip:5555` 打开 5555 端口（[connectWireless] / [enableTcpIp]）；</p>
 * 3. 与 [com.sven.cardesk.superserver.LocalAdbClient] 共享同一套 RSA 密钥和证书。
 */
class CardeskAdbManager private constructor(context: Context) : AbsAdbConnectionManager() {

    private val identity = AdbIdentityStore.get(context)
    private val opLock = Any()

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(DEFAULT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    override fun getPrivateKey(): PrivateKey = identity.privateKey

    override fun getCertificate(): Certificate = identity.certificate

    override fun getDeviceName(): String = AdbIdentityStore.deviceName()

    /** 使用六位配对码与无线调试配对端口配对。 */
    fun pairDevice(host: String, port: Int, code: String): Boolean {
        synchronized(opLock) {
            disconnectQuietly()
            return try {
                val result = pair(host, port, code)
                AppLog.logI("$TAG 配对结果 host=$host port=$port result=$result")
                result
            } catch (error: Throwable) {
                AppLog.logW("$TAG 配对失败 host=$host port=$port：${error.message}")
                false
            }
        }
    }

    /** 连接无线调试的 TLS 端口（_adb-tls-connect._tcp 发现的端口）。 */
    fun connectWireless(host: String, port: Int): Boolean {
        synchronized(opLock) {
            disconnectQuietly()
            setTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            return try {
                val connected = connect(host, port)
                AppLog.logI("$TAG 无线调试连接 host=$host port=$port connected=$connected")
                connected && isConnected
            } catch (error: Throwable) {
                AppLog.logW(
                    "$TAG 无线调试连接失败 host=$host port=$port：${error.message}"
                )
                disconnectQuietly()
                false
            }
        }
    }

    /**
     * 在当前无线调试连接上打开 `tcpip:<port>` 服务，让 adbd 重启并监听指定端口。
     * 完成后立即断开无线调试连接，后续由 LocalAdbClient 连接 127.0.0.1:5555。
     */
    fun enableTcpIp(port: Int): Boolean {
        synchronized(opLock) {
            if (!isConnected) {
                AppLog.logW("$TAG 打开 tcpip:$port 失败：当前未连接无线调试")
                return false
            }
            return try {
                val stream = openStream("tcpip:$port")
                AppLog.logI("$TAG 已发送 tcpip:$port 指令")
                runCatching { stream.close() }
                // 给 adbd 一点时间切到 TCP 监听模式。
                runCatching { Thread.sleep(TCPIP_SETTLE_MS) }
                true
            } catch (error: Throwable) {
                AppLog.logW("$TAG 打开 tcpip:$port 失败：${error.message}")
                false
            } finally {
                disconnectQuietly()
            }
        }
    }

    fun disconnectQuietly() {
        synchronized(opLock) {
            runCatching { disconnect() }
        }
    }

    companion object {
        private const val TAG = "CardeskAdbManager"
        const val DEFAULT_TIMEOUT_MS = 8_000L
        const val CONNECT_TIMEOUT_MS = 6_000L
        const val TCPIP_SETTLE_MS = 300L

        @Volatile
        private var instance: CardeskAdbManager? = null

        fun get(context: Context): CardeskAdbManager {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                return CardeskAdbManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
