package com.sven.cardesk.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.superserver.MySuperServerClient
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.utils.ToastUtils
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ADB 无线调试激活前台服务。
 *
 * <p>参考 CarPhoneExtention 的 AdbPairService：</p>
 * 1. 通过 NsdManager 发现 `_adb-tls-pairing._tcp` 配对端口；</p>
 * 2. 在通知栏提供 RemoteInput 操作，用户输入系统弹窗中的六位配对码并发送；</p>
 * 3. 配对成功后发现 `_adb-tls-connect._tcp` 连接端口，使用 TLS 连接并发送
 *    `tcpip:5555` 打开 5555 端口；</p>
 * 4. 通过 127.0.0.1:5555 的 shell 通道启动 MySuperServer。</p>
 */
class AdbPairService : Service() {

    companion object {
        private const val TAG = "AdbPairService"

        const val CHANNEL_ID = "cardesk_adb_activation"
        const val NOTIFICATION_ID = 1201
        private const val REMOTE_INPUT_KEY = "adb_pair_code"

        private const val ACTION_START = "com.sven.cardesk.adb.action.START"
        private const val ACTION_ACTIVATE_PORT = "com.sven.cardesk.adb.action.ACTIVATE_PORT"
        private const val ACTION_CANCEL = "com.sven.cardesk.adb.action.CANCEL"
        private const val ACTION_PAIR_CODE = "com.sven.cardesk.adb.action.PAIR_CODE"
        private const val ACTION_MANUAL_PAIR = "com.sven.cardesk.adb.action.MANUAL_PAIR"
        private const val EXTRA_PORT = "extra_port"
        private const val EXTRA_CODE = "extra_code"

        private const val LOCAL_HOST = "127.0.0.1"
        private const val REQUEST_PAIR_CODE = 3210
        private const val REQUEST_OPEN_SETTINGS = 3211
        private const val REQUEST_CANCEL = 3212
        private const val REQUEST_OPEN_DEV_SETTINGS = 3213

        private const val DISCOVERY_RETRY_MS = 15_000L
        private const val DISCOVERY_RESTART_DELAY_MS = 600L
        private const val CONNECT_PORT_TIMEOUT_MS = 20_000L
        private const val WIRELESS_POLL_MS = 700L
        private const val PENDING_CODE_TIMEOUT_MS = 10_000L

        /** 启动配对流程：前台服务会持续更新通知，用户按提示在系统设置里打开配对弹窗。 */
        fun start(context: Context) {
            val intent = Intent(context, AdbPairService::class.java).setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { AppLog.logW("$TAG 启动配对服务失败：${it.message}") }
        }

        /** 配对完成后，由用户在设置页点击“启动 ADB 服务”触发；启动过程不再显示通知。 */
        fun startActivate5555(context: Context) {
            val intent = Intent(context, AdbPairService::class.java).setAction(ACTION_ACTIVATE_PORT)
            // 在设置页前台触发，使用普通后台 Service 即可，无需前台通知；
            // 若使用 startForegroundService 则必须在 5 秒内展示通知，不符合“启动过程不显示通知”。
            runCatching { context.startService(intent) }
                .onFailure { AppLog.logW("$TAG 启动 ADB 服务失败：${it.message}") }
        }

        /** 用户回到 APP 后收起配对结果/失败通知（配对流程进行中时保留常驻通知）。 */
        fun dismissResultNotificationIfNeeded(context: Context) {
            if (AdbActivationManager.isFlowBusy()) return
            runCatching {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                        as? NotificationManager
                manager?.cancel(NOTIFICATION_ID)
            }
        }

        /** 取消当前激活流程并移除通知。 */
        fun cancel(context: Context) {
            val intent = Intent(context, AdbPairService::class.java).setAction(ACTION_CANCEL)
            runCatching { context.startService(intent) }
        }

        /** 设置页手动输入配对端口 + 配对码的兜底入口。 */
        fun submitManualPairing(context: Context, port: Int, code: String) {
            val intent = Intent(context, AdbPairService::class.java)
                .setAction(ACTION_MANUAL_PAIR)
                .putExtra(EXTRA_PORT, port)
                .putExtra(EXTRA_CODE, code)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { AppLog.logW("$TAG 启动手动配对失败：${it.message}") }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AdbPairWorker").apply { isDaemon = true }
    }
    private val foregroundShown = AtomicBoolean(false)
    private lateinit var notificationManager: NotificationManager

    private var sessionId = 0
    private var finishedCleanly = false

    private var pairDiscovery: AdbMdnsDiscovery? = null
    private var connectDiscovery: AdbMdnsDiscovery? = null
    private var pairRetryRunnable: Runnable? = null
    private var connectRetryRunnable: Runnable? = null
    private var connectTimeoutRunnable: Runnable? = null
    private var wirelessMonitorRunnable: Runnable? = null
    private var pendingCodeTimeoutRunnable: Runnable? = null

    @Volatile
    private var currentPairPort = -1

    @Volatile
    private var lastNotifiedPairPort = -1

    @Volatile
    private var pairingInProgress = false

    @Volatile
    private var pairingFromManual = false

    @Volatile
    private var pendingCode: String? = null

    @Volatile
    private var wirelessDebuggingEnabled = false

    /** 当前会话是否处于配对阶段（配对阶段显示常驻通知；启动 ADB 服务阶段不显示通知）。 */
    @Volatile
    private var pairingNotificationActive = false

    @Volatile
    private var connectPhaseActive = false

    @Volatile
    private var activationInProgress = false

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> cancelAndStop()
            ACTION_START -> startFlow()
            ACTION_ACTIVATE_PORT -> startActivation5555Flow()
            ACTION_PAIR_CODE -> handlePairCodeAction(intent)
            ACTION_MANUAL_PAIR -> handleManualPairAction(intent)
            else -> {
                // 系统异常重建且没有 action 时直接结束，避免残留前台通知。
                stopForegroundCompat()
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        sessionId++
        cleanupDiscoveries()
        if (!finishedCleanly) {
            AdbActivationManager.onServiceDestroyed()
        }
        foregroundShown.set(false)
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 流程入口

    private fun startFlow() {
        finishedCleanly = false
        pairingNotificationActive = true
        sessionId++
        val session = sessionId
        resetSessionState()
        AdbActivationManager.beginFlow()
        showNotification(buildSearchingNotification())
        startPairDiscovery(session)
        startWirelessMonitor(session)
    }

    /** 配对已完成，用户返回设置页点击“启动 ADB 服务”后的流程；不显示任何通知。 */
    private fun startActivation5555Flow() {
        finishedCleanly = false
        pairingNotificationActive = false
        sessionId++
        val session = sessionId
        resetSessionState()
        stopForegroundCompat(keepNotification = false)
        connectPhaseActive = true
        AdbActivationManager.beginActivation()
        startConnectDiscovery(session)
        scheduleConnectTimeout(session)
    }

    private fun handlePairCodeAction(intent: Intent) {
        if (!AdbActivationManager.serviceRunning) {
            startFlow()
        }
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(REMOTE_INPUT_KEY)
            ?.toString()
            ?.trim()
            .orEmpty()
        AppLog.logI("$TAG 收到通知栏配对码 port=$currentPairPort codeLength=${code.length}")
        pairingFromManual = false
        beginPairing(currentPairPort, code, fromManual = false)
    }

    private fun handleManualPairAction(intent: Intent) {
        if (!AdbActivationManager.serviceRunning) {
            startFlow()
        }
        val port = intent.getIntExtra(EXTRA_PORT, -1)
        val code = intent.getStringExtra(EXTRA_CODE).orEmpty().trim()
        AppLog.logI("$TAG 收到手动配对 port=$port codeLength=${code.length}")
        pairingNotificationActive = true
        sessionId++
        resetSessionState()
        AdbActivationManager.updateStage(AdbActivationManager.Stage.WAITING_CODE, "")
        pairingFromManual = true
        beginPairing(port, code, fromManual = true)
    }

    private fun resetSessionState() {
        currentPairPort = -1
        lastNotifiedPairPort = -1
        pairingInProgress = false
        pairingFromManual = false
        pendingCode = null
        wirelessDebuggingEnabled = false
        connectPhaseActive = false
        activationInProgress = false
        cancelPendingCodeTimeout()
        stopWirelessMonitor()
        stopPairDiscovery()
        stopConnectDiscovery()
        cancelConnectTimeout()
    }

    // ---------------------------------------------------------------- 配对

    private fun startPairDiscovery(session: Int) {
        stopPairDiscovery()
        if (session != sessionId) return
        val discovery = AdbMdnsDiscovery(
            applicationContext,
            AdbMdnsDiscovery.SERVICE_TLS_PAIRING
        ) { port ->
            mainHandler.post {
                if (session != sessionId || !AdbActivationManager.serviceRunning) return@post
                onPairPortFound(port)
            }
        }
        pairDiscovery = discovery
        discovery.start()
        schedulePairDiscoveryRetry(session)
    }

    private fun schedulePairDiscoveryRetry(session: Int) {
        cancelPairRetry()
        val runnable = object : Runnable {
            override fun run() {
                if (session != sessionId || !AdbActivationManager.serviceRunning ||
                    connectPhaseActive
                ) {
                    return
                }
                if (!pairingInProgress) {
                    pairDiscovery?.stop()
                    mainHandler.postDelayed({
                        if (session == sessionId && !pairingInProgress && !connectPhaseActive) {
                            pairDiscovery?.start()
                        }
                    }, DISCOVERY_RESTART_DELAY_MS)
                }
                mainHandler.postDelayed(this, DISCOVERY_RETRY_MS)
            }
        }
        pairRetryRunnable = runnable
        mainHandler.postDelayed(runnable, DISCOVERY_RETRY_MS)
    }

    private fun startWirelessMonitor(session: Int) {
        stopWirelessMonitor()
        wirelessDebuggingEnabled =
            AdbSystemSettings.isWirelessDebuggingEnabled(applicationContext)
        if (wirelessDebuggingEnabled) {
            onWirelessDebuggingStateChanged(true, session)
        }
        val runnable = object : Runnable {
            override fun run() {
                if (session != sessionId || !AdbActivationManager.serviceRunning ||
                    connectPhaseActive
                ) {
                    return
                }
                val enabled =
                    AdbSystemSettings.isWirelessDebuggingEnabled(applicationContext)
                if (enabled != wirelessDebuggingEnabled) {
                    wirelessDebuggingEnabled = enabled
                    onWirelessDebuggingStateChanged(enabled, session)
                }
                mainHandler.postDelayed(this, WIRELESS_POLL_MS)
            }
        }
        wirelessMonitorRunnable = runnable
        mainHandler.postDelayed(runnable, WIRELESS_POLL_MS)
    }

    private fun onWirelessDebuggingStateChanged(enabled: Boolean, session: Int) {
        if (session != sessionId || pairingInProgress || connectPhaseActive) return
        if (enabled) {
            if (currentPairPort <= 0) {
                AdbActivationManager.updateStage(
                    AdbActivationManager.Stage.WAITING_PAIR_DIALOG,
                    ""
                )
                showNotification(buildWirelessOnNotification())
            }
            ToastUtils.show(this, R.string.adb_toast_wireless_on)
        } else {
            currentPairPort = -1
            lastNotifiedPairPort = -1
            pendingCode = null
            cancelPendingCodeTimeout()
            AdbActivationManager.updateStage(
                AdbActivationManager.Stage.WAITING_SETTINGS,
                ""
            )
            showNotification(buildSearchingNotification())
        }
    }

    private fun onPairPortFound(port: Int) {
        if (pairingInProgress || connectPhaseActive) return
        wirelessDebuggingEnabled = true
        val changed = port != currentPairPort
        currentPairPort = port
        if (!changed &&
            AdbActivationManager.stage == AdbActivationManager.Stage.WAITING_CODE &&
            lastNotifiedPairPort == port
        ) {
            return
        }
        lastNotifiedPairPort = port
        val waitingCode = pendingCode
        if (waitingCode != null) {
            pendingCode = null
            cancelPendingCodeTimeout()
            AdbActivationManager.updateStage(
                AdbActivationManager.Stage.WAITING_CODE,
                getString(R.string.adb_status_waiting_code, port)
            )
            beginPairing(port, waitingCode, fromManual = false)
            return
        }
        AdbActivationManager.updateStage(
            AdbActivationManager.Stage.WAITING_CODE,
            getString(R.string.adb_status_waiting_code, port)
        )
        showNotification(buildWaitingCodeNotification(port, null))
        ToastUtils.show(this, R.string.adb_toast_input_code)
    }

    private fun beginPairing(port: Int, code: String, fromManual: Boolean) {
        if (pairingInProgress) return
        if (!code.matches(Regex("\\d{6}"))) {
            if (fromManual) {
                finishWithFailure(getString(R.string.adb_error_invalid_code))
            } else {
                showNotification(
                    buildWaitingCodeNotification(
                        currentPairPort,
                        getString(R.string.adb_notification_invalid_code)
                    )
                )
                ToastUtils.show(this, R.string.adb_error_invalid_code)
            }
            return
        }
        if (port <= 0 || port > 65535) {
            if (fromManual) {
                finishWithFailure(getString(R.string.adb_error_port_missing))
            } else {
                // 用户可能提前在通知栏输入了配对码：先记住配对码并等待配对弹窗端口出现。
                pendingCode = code
                AdbActivationManager.updateStage(
                    AdbActivationManager.Stage.WAITING_PAIR_DIALOG,
                    getString(R.string.settings_adb_status_waiting_pair_dialog_detail)
                )
                showNotification(buildWaitingPairServiceNotification())
                startPairDiscovery(sessionId)
                schedulePendingCodeTimeout(sessionId)
            }
            return
        }
        pendingCode = null
        cancelPendingCodeTimeout()
        pairingInProgress = true
        val session = sessionId
        AdbActivationManager.updateStage(
            AdbActivationManager.Stage.PAIRING,
            getString(R.string.adb_status_pairing, port)
        )
        showNotification(buildProgressNotification(getString(R.string.adb_notification_pairing)))
        worker.execute {
            val paired = runCatching {
                CardeskAdbManager.get(applicationContext).pairDevice(LOCAL_HOST, port, code)
            }.getOrDefault(false)
            mainHandler.post {
                if (session != sessionId) {
                    pairingInProgress = false
                    return@post
                }
                pairingInProgress = false
                if (paired) {
                    onPairSucceeded(session)
                } else {
                    onPairFailed(session, port, fromManual)
                }
            }
        }
    }

    private fun schedulePendingCodeTimeout(session: Int) {
        cancelPendingCodeTimeout()
        val runnable = Runnable {
            if (session != sessionId || pairingInProgress) return@Runnable
            if (pendingCode != null) {
                pendingCode = null
                if (AdbActivationManager.stage != AdbActivationManager.Stage.WAITING_SETTINGS) {
                    AdbActivationManager.updateStage(
                        AdbActivationManager.Stage.WAITING_PAIR_DIALOG,
                        ""
                    )
                }
                showNotification(
                    buildWaitingCodeNotification(
                        currentPairPort,
                        getString(R.string.adb_notification_pair_port_timeout)
                    )
                )
                ToastUtils.show(this, R.string.adb_notification_pair_port_timeout)
            }
        }
        pendingCodeTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, PENDING_CODE_TIMEOUT_MS)
    }

    private fun onPairSucceeded(session: Int) {
        currentPairPort = -1
        lastNotifiedPairPort = -1
        pendingCode = null
        cancelPendingCodeTimeout()
        stopPairDiscovery()
        stopConnectDiscovery()
        stopWirelessMonitor()
        connectPhaseActive = false
        activationInProgress = false
        cancelConnectTimeout()
        AdbActivationManager.finishPairing(getString(R.string.settings_adb_status_paired))
        ToastUtils.show(this, R.string.adb_toast_pair_success)
        val notification = baseNotificationBuilder(
            title = getString(R.string.adb_notification_pair_success_title),
            text = getString(R.string.adb_notification_pair_success_text)
        )
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .addAction(
                R.drawable.ic_adb_notification,
                getString(R.string.adb_notification_return_app),
                settingsPendingIntent()
            )
            .build()
        finishWithNotification(notification)
    }

    private fun onPairFailed(session: Int, port: Int, fromManual: Boolean) {
        AppLog.logW("$TAG 配对失败 port=$port manual=$fromManual")
        if (fromManual) {
            finishWithFailure(getString(R.string.adb_error_pair_failed))
            return
        }
        val retryPort = if (currentPairPort > 0) currentPairPort else port
        AdbActivationManager.updateStage(
            AdbActivationManager.Stage.WAITING_CODE,
            getString(R.string.adb_status_pair_failed, retryPort)
        )
        showNotification(
            buildWaitingCodeNotification(
                retryPort,
                getString(R.string.adb_notification_pair_failed)
            )
        )
        ToastUtils.show(this, R.string.adb_toast_pair_failed)
    }

    // ---------------------------------------------------------------- 连接端口 / 激活 5555

    private fun startConnectDiscovery(session: Int) {
        stopConnectDiscovery()
        if (session != sessionId) return
        val discovery = AdbMdnsDiscovery(
            applicationContext,
            AdbMdnsDiscovery.SERVICE_TLS_CONNECT
        ) { port ->
            mainHandler.post {
                if (session != sessionId || !connectPhaseActive) return@post
                onConnectPortFound(port, session)
            }
        }
        connectDiscovery = discovery
        discovery.start()
        scheduleConnectDiscoveryRetry(session)
    }

    private fun scheduleConnectDiscoveryRetry(session: Int) {
        cancelConnectRetry()
        val runnable = object : Runnable {
            override fun run() {
                if (session != sessionId || !connectPhaseActive) return
                if (!activationInProgress) {
                    connectDiscovery?.stop()
                    mainHandler.postDelayed({
                        if (session == sessionId && !activationInProgress && connectPhaseActive) {
                            connectDiscovery?.start()
                        }
                    }, DISCOVERY_RESTART_DELAY_MS)
                }
                mainHandler.postDelayed(this, DISCOVERY_RETRY_MS)
            }
        }
        connectRetryRunnable = runnable
        mainHandler.postDelayed(runnable, DISCOVERY_RETRY_MS)
    }

    private fun scheduleConnectTimeout(session: Int) {
        cancelConnectTimeout()
        val runnable = Runnable {
            if (session != sessionId) return@Runnable
            if (connectPhaseActive && !activationInProgress) {
                finishWithFailure(getString(R.string.adb_error_connect_port_timeout))
            }
        }
        connectTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, CONNECT_PORT_TIMEOUT_MS)
    }

    private fun onConnectPortFound(port: Int, session: Int) {
        if (!connectPhaseActive || activationInProgress) return
        activationInProgress = true
        cancelConnectTimeout()
        stopConnectDiscovery()
        AdbActivationManager.updateStage(
            AdbActivationManager.Stage.ACTIVATING_PORT,
            getString(R.string.adb_status_activating_port)
        )
        showNotification(buildProgressNotification(getString(R.string.adb_notification_activating)))
        worker.execute {
            val (connected, tcpIpOk) = runCatching {
                val manager = CardeskAdbManager.get(applicationContext)
                val ok = manager.connectWireless(LOCAL_HOST, port)
                ok to (ok && manager.enableTcpIp(AdbActivationManager.TCPIP_PORT))
            }.getOrDefault(false to false)
            mainHandler.post {
                if (session != sessionId || !AdbActivationManager.serviceRunning) {
                    activationInProgress = false
                    return@post
                }
                if (!connected) {
                    activationInProgress = false
                    finishWithFailure(getString(R.string.adb_error_connect_wireless))
                    return@post
                }
                if (!tcpIpOk) {
                    activationInProgress = false
                    finishWithFailure(getString(R.string.adb_error_tcpip))
                    return@post
                }
                onTcpIpCommandSent(session)
            }
        }
    }

    private fun onTcpIpCommandSent(session: Int) {
        showNotification(
            buildProgressNotification(getString(R.string.adb_notification_waiting_port5555))
        )
        worker.execute {
            val verified = AdbProbe.verify5555WithRetry(applicationContext)
            mainHandler.post {
                if (session != sessionId || !AdbActivationManager.serviceRunning) {
                    activationInProgress = false
                    return@post
                }
                activationInProgress = false
                connectPhaseActive = false
                if (!verified) {
                    finishWithFailure(
                        getString(R.string.adb_error_port_timeout),
                        adbActive = false
                    )
                    return@post
                }
                onPort5555Active(session)
            }
        }
    }

    private fun onPort5555Active(session: Int) {
        AdbActivationManager.updateStage(
            AdbActivationManager.Stage.STARTING_SERVER,
            getString(R.string.adb_status_starting_server)
        )
        showNotification(
            buildProgressNotification(getString(R.string.adb_notification_starting_server))
        )
        worker.execute {
            val started = runCatching {
                MySuperServerClient.ensureStartedViaAdb(
                    applicationContext,
                    AdbActivationManager.SERVER_START_TIMEOUT_MS
                )
            }.getOrDefault(false)
            val connected = started || MySuperServerClient.isConnected()
            mainHandler.post {
                if (session != sessionId) return@post
                if (connected) {
                    onActivationSucceeded()
                } else {
                    finishWithFailure(
                        getString(R.string.adb_error_server_failed),
                        adbActive = true,
                        serverConnected = false
                    )
                }
            }
        }
    }

    private fun onActivationSucceeded() {
        AppLog.logI("$TAG ADB 5555 激活并启动 SuperServer 成功")
        AdbActivationManager.finishFlow(
            AdbActivationManager.Stage.SUCCESS,
            getString(R.string.adb_status_success),
            adbActive = true,
            serverConnected = true
        )
        ToastUtils.show(this, R.string.adb_toast_success)
        val notification = baseNotificationBuilder(
            title = getString(R.string.adb_notification_success_title),
            text = getString(R.string.adb_notification_success_text)
        )
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .addAction(
                R.drawable.ic_adb_notification,
                getString(R.string.adb_notification_return_app),
                settingsPendingIntent()
            )
            .build()
        finishWithNotification(notification)
    }

    private fun finishWithFailure(
        message: String,
        adbActive: Boolean? = null,
        serverConnected: Boolean? = null
    ) {
        AppLog.logW("$TAG 激活失败：$message")
        AdbActivationManager.finishFlow(
            AdbActivationManager.Stage.FAILED,
            message,
            adbActive = adbActive,
            serverConnected = serverConnected
        )
        ToastUtils.show(this, message)
        val notification = baseNotificationBuilder(
            title = getString(R.string.adb_notification_failed_title),
            text = message
        )
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .build()
        finishWithNotification(notification)
    }

    private fun finishWithNotification(notification: Notification) {
        finishedCleanly = true
        cleanupDiscoveries()
        if (pairingNotificationActive) {
            stopForegroundCompat(keepNotification = true)
            runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
                .onFailure { AppLog.logW("$TAG 更新结果通知失败：${it.message}") }
        } else {
            stopForegroundCompat(keepNotification = false)
        }
        stopSelf()
    }

    private fun cancelAndStop() {
        sessionId++
        finishedCleanly = true
        cleanupDiscoveries()
        AdbActivationManager.cancelFlow()
        stopForegroundCompat(keepNotification = false)
        runCatching { notificationManager.cancel(NOTIFICATION_ID) }
        stopSelf()
    }

    // ---------------------------------------------------------------- 通知

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.adb_pair_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.adb_pair_channel_desc)
            enableVibration(true)
            enableLights(true)
            setSound(null, null)
            setShowBadge(false)
            setAllowBubbles(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun baseNotificationBuilder(title: String, text: String): NotificationCompat.Builder {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_adb_notification)
            .setColor(ContextCompat.getColor(this, R.color.accent_cyan))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(settingsPendingIntent())
    }

    private fun buildProgressNotification(text: String): Notification {
        return baseNotificationBuilder(getString(R.string.adb_notification_title), text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .addAction(
                R.drawable.ic_adb_notification,
                getString(R.string.adb_notification_cancel),
                cancelPendingIntent()
            )
            .build()
    }

    /** 配对阶段通知：底部始终保留「输入配对码」按钮；点击通知可打开开发者选项页。 */
    private fun buildPairingNotification(
        title: String,
        text: String,
        error: String? = null
    ): Notification {
        val fullText = if (error.isNullOrBlank()) text else "$error\n$text"
        return baseNotificationBuilder(title, fullText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullText))
            .setContentIntent(openDevSettingsPendingIntent())
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setOnlyAlertOnce(false)
            .setAutoCancel(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                R.drawable.ic_adb_notification,
                getString(R.string.adb_notification_cancel),
                cancelPendingIntent()
            )
            .addAction(buildPairInputAction())
            .build()
    }

    private fun buildSearchingNotification(): Notification {
        return buildPairingNotification(
            title = getString(R.string.adb_notification_title),
            text = getString(R.string.adb_notification_searching)
        )
    }

    private fun buildWirelessOnNotification(): Notification {
        return buildPairingNotification(
            title = getString(R.string.adb_notification_wireless_on_title),
            text = getString(R.string.adb_notification_wireless_on_text)
        )
    }

    private fun buildWaitingCodeNotification(port: Int, error: String?): Notification {
        val hint = if (port > 0) {
            getString(R.string.adb_notification_waiting_code_text, port)
        } else {
            getString(R.string.adb_notification_waiting_code_text_no_port)
        }
        return buildPairingNotification(
            title = getString(R.string.adb_notification_waiting_code_title),
            text = hint,
            error = error
        )
    }

    private fun buildWaitingPairServiceNotification(): Notification {
        return buildPairingNotification(
            title = getString(R.string.adb_notification_waiting_pair_service_title),
            text = getString(R.string.adb_notification_waiting_pair_service_text)
        )
    }

    private fun buildPairInputAction(): NotificationCompat.Action {
        val remoteInput = RemoteInput.Builder(REMOTE_INPUT_KEY)
            .setLabel(getString(R.string.adb_notification_pair_input_hint))
            .setAllowFreeFormInput(true)
            .build()
        val intent = Intent(this, AdbPairService::class.java)
            .setAction(ACTION_PAIR_CODE)
        val pendingIntent = PendingIntent.getService(
            this,
            REQUEST_PAIR_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        return NotificationCompat.Action.Builder(
            R.drawable.ic_adb_notification,
            getString(R.string.adb_notification_pair_action),
            pendingIntent
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .build()
    }

    private fun showNotification(notification: Notification) {
        // 仅配对阶段显示通知；启动 ADB 服务阶段静默在后台执行，不弹通知。
        if (!pairingNotificationActive) return
        foregroundShown.set(true)
        runCatching { startForeground(NOTIFICATION_ID, notification) }
            .onFailure {
                AppLog.logW("$TAG startForeground 失败：${it.message}")
                runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
            }
    }

    private fun stopForegroundCompat(keepNotification: Boolean = false) {
        if (!foregroundShown.getAndSet(false)) return
        runCatching {
            stopForeground(
                if (keepNotification) {
                    Service.STOP_FOREGROUND_DETACH
                } else {
                    Service.STOP_FOREGROUND_REMOVE
                }
            )
        }
    }

    private fun settingsPendingIntent(): PendingIntent {
        val intent = Intent(this, SettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            this,
            REQUEST_OPEN_SETTINGS,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelPendingIntent(): PendingIntent {
        val intent = Intent(this, AdbPairService::class.java).setAction(ACTION_CANCEL)
        return PendingIntent.getService(
            this,
            REQUEST_CANCEL,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun openDevSettingsPendingIntent(): PendingIntent {
        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            this,
            REQUEST_OPEN_DEV_SETTINGS,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    // ---------------------------------------------------------------- 清理

    private fun cleanupDiscoveries() {
        cancelPairRetry()
        cancelConnectRetry()
        cancelConnectTimeout()
        cancelPendingCodeTimeout()
        stopWirelessMonitor()
        stopPairDiscovery()
        stopConnectDiscovery()
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun stopWirelessMonitor() {
        wirelessMonitorRunnable?.let { mainHandler.removeCallbacks(it) }
        wirelessMonitorRunnable = null
    }

    private fun cancelPendingCodeTimeout() {
        pendingCodeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCodeTimeoutRunnable = null
    }

    private fun stopPairDiscovery() {
        runCatching { pairDiscovery?.stop() }
        pairDiscovery = null
    }

    private fun stopConnectDiscovery() {
        runCatching { connectDiscovery?.stop() }
        connectDiscovery = null
    }

    private fun cancelPairRetry() {
        pairRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        pairRetryRunnable = null
    }

    private fun cancelConnectRetry() {
        connectRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        connectRetryRunnable = null
    }

    private fun cancelConnectTimeout() {
        connectTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        connectTimeoutRunnable = null
    }
}
