package com.sven.cardesk.adb

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.superserver.LocalAdbClient
import com.sven.cardesk.superserver.MySuperServerClient
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet

/**
 * ADB 激活流程的统一状态中心。
 *
 * <p>设置页卡片只读取这里的状态，不在 UI 层直接碰 ADB / Socket；
 * 前台服务 [AdbPairService] 负责配对与激活过程并更新状态。</p>
 */
object AdbActivationManager {

    private const val TAG = "AdbActivationManager"
    private const val ADB_PORT = 5555

    enum class Stage {
        /** 空闲，尚未开始或已取消。 */
        IDLE,
        /** 已启动前台服务，等待用户去系统设置打开无线调试开关。 */
        WAITING_SETTINGS,
        /** 已检测到无线调试开启，等待用户点击“使用配对码配对设备”并输入配对码。 */
        WAITING_PAIR_DIALOG,
        /** 已发现配对端口，等待用户在通知栏输入六位配对码。 */
        WAITING_CODE,
        /** 正在配对。 */
        PAIRING,
        /** 无线调试配对完成，等待用户返回设置页手动激活 5555 端口。 */
        PAIRED,
        /** 已发送 tcpip:5555，正在连接并验证 5555 端口。 */
        ACTIVATING_PORT,
        /** 5555 已可用，正在通过 shell 进程启动 SuperServer。 */
        STARTING_SERVER,
        SUCCESS,
        FAILED
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    var stage: Stage = Stage.IDLE
        private set

    @Volatile
    var message: String = ""
        private set

    @Volatile
    var serviceRunning: Boolean = false
        private set

    @Volatile
    var adb5555Active: Boolean = false
        private set

    @Volatile
    var superServerConnected: Boolean = false
        private set

    @Volatile
    private var startingServer = false

    @Volatile
    private var refreshing = false

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
        mainHandler.post { runCatching { listener() } }
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** 是否处于激活流程进行中（此时主按钮显示为“取消激活”）。 */
    fun isFlowBusy(): Boolean = serviceRunning

    fun isStartingServer(): Boolean = startingServer

    fun beginFlow() {
        serviceRunning = true
        stage = Stage.WAITING_SETTINGS
        message = ""
        notifyListeners()
    }

    /** 配对完成后进入待激活 5555 状态，等待用户在设置页点击“激活 5555 端口”。 */
    fun finishPairing(message: String) {
        serviceRunning = false
        stage = Stage.PAIRED
        this.message = message
        notifyListeners()
    }

    /** 用户从设置页发起“激活 5555 端口”流程。 */
    fun beginActivation() {
        serviceRunning = true
        stage = Stage.ACTIVATING_PORT
        message = ""
        notifyListeners()
    }

    fun updateStage(newStage: Stage, newMessage: String) {
        stage = newStage
        message = newMessage
        notifyListeners()
    }

    fun finishFlow(
        finalStage: Stage,
        finalMessage: String,
        adbActive: Boolean? = null,
        serverConnected: Boolean? = null
    ) {
        serviceRunning = false
        stage = finalStage
        message = finalMessage
        if (adbActive != null) adb5555Active = adbActive
        if (serverConnected != null) superServerConnected = serverConnected
        notifyListeners()
    }

    fun cancelFlow() {
        serviceRunning = false
        startingServer = false
        stage = Stage.IDLE
        message = ""
        notifyListeners()
    }

    /** 服务被系统回收 / 异常销毁时恢复状态。 */
    fun onServiceDestroyed() {
        if (!serviceRunning) return
        serviceRunning = false
        stage = Stage.FAILED
        message = ""
        notifyListeners()
    }

    fun setServerConnected(connected: Boolean) {
        superServerConnected = connected
        notifyListeners()
    }

    /** 后台检查 5555 端口与 SuperServer 状态，供设置页展示。 */
    fun refreshStatus(context: Context) {
        if (serviceRunning || startingServer) return
        if (refreshing) return
        refreshing = true
        val appContext = context.applicationContext
        Thread({
            val active = runCatching { AdbProbe.verify5555(appContext) }.getOrDefault(false)
            val server = MySuperServerClient.isConnected()
            mainHandler.post {
                refreshing = false
                adb5555Active = active
                superServerConnected = server
                if (!active && stage == Stage.SUCCESS) {
                    stage = Stage.IDLE
                    message = ""
                }
                notifyListeners()
            }
        }, "AdbStatusProbe").apply {
            isDaemon = true
            start()
        }
    }

    /** 5555 已激活但 SuperServer 未启动时，单独通过 shell 进程启动 SuperServer。 */
    fun startSuperServerAsync(context: Context) {
        if (startingServer || serviceRunning) return
        startingServer = true
        stage = Stage.STARTING_SERVER
        message = ""
        notifyListeners()
        val appContext = context.applicationContext
        Thread({
            val active = runCatching { AdbProbe.verify5555(appContext) }.getOrDefault(false)
            if (!active) {
                mainHandler.post {
                    startingServer = false
                    adb5555Active = false
                    superServerConnected = false
                    stage = Stage.FAILED
                    message = ""
                    notifyListeners()
                }
                return@Thread
            }
            val started = runCatching {
                MySuperServerClient.ensureStartedViaAdb(appContext, SERVER_START_TIMEOUT_MS)
            }.getOrDefault(false)
            val server = started || MySuperServerClient.isConnected()
            mainHandler.post {
                startingServer = false
                adb5555Active = true
                superServerConnected = server
                stage = if (server) Stage.SUCCESS else Stage.FAILED
                message = ""
                notifyListeners()
            }
        }, "AdbStartSuperServer").apply {
            isDaemon = true
            start()
        }
    }

    private fun notifyListeners() {
        mainHandler.post {
            listeners.toList().forEach { listener ->
                runCatching { listener() }
                    .onFailure { AppLog.logW("$TAG 状态回调异常：${it.message}") }
            }
        }
    }

    internal const val SERVER_START_TIMEOUT_MS = 15_000L
    internal const val TCPIP_PORT = ADB_PORT
}

/** 本地 5555 端口探测。 */
internal object AdbProbe {

    private const val PORT = 5555
    private const val PROBE_MARKER = "ADB_5555_ALIVE"

    fun isPortOpen(port: Int = PORT): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 600)
                true
            }
        } catch (ignore: Throwable) {
            false
        }
    }

    /** 不仅检查端口可连接，还要求 ADB 认证 + shell echo 探针成功。 */
    fun verify5555(context: Context): Boolean {
        if (!isPortOpen(PORT)) return false
        var client: LocalAdbClient? = null
        return try {
            val adbClient = LocalAdbClient(context.applicationContext)
            client = adbClient
            verifyClient(adbClient)
        } catch (error: Throwable) {
            false
        } finally {
            runCatching { client?.close() }
        }
    }

    /** 打开 5555 端口后 adbd 需要短暂重启，循环等待端口与 shell 就绪。 */
    fun verify5555WithRetry(
        context: Context,
        attempts: Int = 24,
        intervalMs: Long = 350L
    ): Boolean {
        var client: LocalAdbClient? = null
        return try {
            val adbClient = LocalAdbClient(context.applicationContext)
            client = adbClient
            for (index in 0 until attempts) {
                val ok = runCatching { verifyClient(adbClient) }.getOrDefault(false)
                if (ok) return true
                runCatching { adbClient.close() }
                if (index < attempts - 1) {
                    runCatching { Thread.sleep(intervalMs) }
                }
            }
            false
        } catch (error: Throwable) {
            false
        } finally {
            runCatching { client?.close() }
        }
    }

    private fun verifyClient(client: LocalAdbClient): Boolean {
        if (!isPortOpen(PORT)) return false
        if (!client.connect()) return false
        val output = client.runShell("echo $PROBE_MARKER", 3_000L)
        return output.contains(PROBE_MARKER)
    }
}
