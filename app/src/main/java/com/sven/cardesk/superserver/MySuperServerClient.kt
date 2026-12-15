package com.sven.cardesk.superserver

import android.content.Context
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.R
import com.sven.cardesk.appservice.MyAppService
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.privileged.SystemPrivilege
import com.sven.cardesk.userservice.MyUserService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * MySuperServer 客户端。
 *
 * <p>root 常驻模式（主路径）：</p>
 * 1. [RootSuperServerManager] 通过固定内容的 root 命令部署 Jar / 看护脚本 /
 *    开机 service.d，并启动 root 看护循环；
 * 2. 服务端以 uid=0 常驻，监听 APP 进程生命周期，在进程创建 / 回到前台时
 *    通过 ContentProvider 把 `IMySuperServer` Binder 回传给 APP；
 * 3. APP 只等待 Binder 注册，不依赖 ADB，也不需要每次重新拼 `app_process` 参数；
 * 4. APP 使用 [ShizukuBinderWrapper] 以 root 身份代理系统服务调用。
 *
 * <p>非 root 调试设备保留旧 ADB 启动路径作为降级，不用于量产。</p>
 */
object MySuperServerClient {

    /** APP 侧监听 MySuperServer Binder 的连接 / 断开事件。 */
    interface ConnectionListener {
        fun onConnected() {}
        fun onDisconnected() {}
    }

    private const val TAG = "MySuperServerClient"
    private const val SERVER_START_TIMEOUT_MS = 8_000L
    private const val RESTART_DELAY_MS = 3_000L
    private const val MAX_RESTART_DELAY_MS = 15_000L
    private const val MAX_RESTART_ATTEMPTS = 8
    private const val PROCESS_APPEAR_INTERVAL_MS = 400L
    private const val PROCESS_APPEAR_CHECKS = 15

    private val startLock = Any()
    private val attemptLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var adbClient: LocalAdbClient? = null

    @Volatile
    private var remoteBinder: IBinder? = null

    @Volatile
    private var remoteService: IMySuperServer? = null

    @Volatile
    private var binderLatch = CountDownLatch(1)

    @Volatile
    private var autoRestart = true

    /** root 常驻模式一旦启用，就不再依赖 ADB 启动服务端。 */
    @Volatile
    private var rootMode = false

    /** 是否运行在独立系统签名 SuperServer APP 绑定模式。 */
    @Volatile
    private var superServerAppMode = false

    /** 当前 APP 进程是否已经做过一次 root 服务端版本同步。 */
    @Volatile
    private var rootVersionSynced = false

    private var restartAttempts = 0

    private val connectionListeners = CopyOnWriteArrayList<ConnectionListener>()

    private val deathRecipient = IBinder.DeathRecipient {
        AppLog.logW("$TAG MySuperServer Binder 已断开")
        handleRemoteBinderLost()
    }

    private fun handleRemoteBinderLost() {
        synchronized(startLock) {
            remoteBinder = null
            remoteService = null
        }
        // 系统签名模式不依赖外部服务端，不要让旧服务端退出影响窗口。
        if (SystemPrivilege.isEnabled()) return
        notifyDisconnected()
        if (autoRestart) {
            scheduleRestart()
        }
    }

    /** 供 SuperServerAppClient 的 ServiceConnection 回调使用。 */
    @JvmStatic
    fun onRemoteBinderLost() {
        handleRemoteBinderLost()
    }

    /** 当前进程是否已经通过 root 常驻模式运行 MySuperServer。 */
    fun isRootModeActive(): Boolean = rootMode

    /** 当前是否通过独立系统签名 SuperServer APP 的绑定 Service 连接。 */
    fun isSuperServerAppMode(): Boolean = superServerAppMode

    /** 是否已经拿到可用的服务端 Binder；系统签名模式下进程内即视为就绪。 */
    fun isConnected(): Boolean {
        if (SystemPrivilege.isEnabled()) return true
        remoteService ?: return false
        val binder = remoteBinder ?: return false
        return binder.isBinderAlive
    }

    /**
     * 注册 Binder 生命周期监听。
     *
     * <p>如果当前已经连接，会立即回调一次 [ConnectionListener.onConnected]，
     * 方便窗口恢复流程在“先启动、后连接”和“先连接、后启动”两种时序下都能开始。</p>
     */
    fun addConnectionListener(listener: ConnectionListener) {
        if (!connectionListeners.contains(listener)) {
            connectionListeners.add(listener)
        }
        if (isConnected()) {
            mainHandler.post { runCatching { listener.onConnected() } }
        }
    }

    fun removeConnectionListener(listener: ConnectionListener) {
        connectionListeners.remove(listener)
    }

    private fun notifyConnected() {
        mainHandler.post {
            connectionListeners.toList().forEach { listener ->
                runCatching { listener.onConnected() }
                    .onFailure { AppLog.logW("$TAG onConnected 回调异常：${it.message}") }
            }
        }
    }

    private fun notifyDisconnected() {
        mainHandler.post {
            connectionListeners.toList().forEach { listener ->
                runCatching { listener.onDisconnected() }
                    .onFailure { AppLog.logW("$TAG onDisconnected 回调异常：${it.message}") }
            }
        }
    }

    /** 返回经代理使用的服务端 Binder；未连接时返回 null。 */
    fun getRemoteBinder(): IBinder? {
        val binder = remoteBinder ?: return null
        return binder.takeIf { it.isBinderAlive }
    }

    fun getRemoteService(): IMySuperServer? = remoteService?.takeIf { isConnected() }

    /**
     * 确保 MySuperServer 已启动并完成 Binder 注册。
     * 如果设备上已经有 MySuperServer 进程，则只等待其重新注册 Binder，不会重复启动。
     */
    fun ensureStarted(context: Context, timeoutMs: Long = SERVER_START_TIMEOUT_MS): Boolean {
        // 系统签名模式：全部特权操作在 APP 进程内完成，不启动 MySuperServer。
        if (SystemPrivilege.isEnabled(context)) return true
        // 串行化启动尝试，避免 AppInitializer 与业务调用同时判断“未启动”
        // 而重复拉起两个 MySuperServer。
        synchronized(attemptLock) {
            val applicationContext = context.applicationContext
            appContext = applicationContext

            // -1. 独立系统签名 SuperServer APP 模式（推荐）：业务 APP 以普通
            //     独立签名安装，绑定 SuperServerService，把 UserService 加载到
            //     SuperServer 进程内执行，特权权限集中声明在 SuperServer APP。
            if (SuperServerAppClient.isAvailable(applicationContext)) {
                rootMode = false
                superServerAppMode = true
                if (isConnected()) {
                    rootVersionSynced = true
                    return true
                }
                AppLog.logI("$TAG 绑定独立 SuperServer APP 服务")
                if (!SuperServerAppClient.ensureBound(applicationContext)) {
                    AppLog.logW("$TAG 绑定独立 SuperServer APP 失败")
                    return false
                }
                if (awaitBinder(timeoutMs)) {
                    rootVersionSynced = true
                    return true
                }
                // 连接可能卡在旧绑定上：强制解绑重绑后再等待一次。
                if (SuperServerAppClient.forceRebind(applicationContext) &&
                    awaitBinder(timeoutMs)
                ) {
                    rootVersionSynced = true
                    return true
                }
                AppLog.logW("$TAG 等待独立 SuperServer APP Binder 超时")
                return false
            }
            superServerAppMode = false

            // 0. Magisk 模块内置模式：服务端由开机 watchdog 拉起，APP 即使
            //    没有 su 权限也能通过 ContentProvider 接收 Binder。APP 卸载 /
            //    重装后，服务端会按包名识别新进程并重新下发 Binder。
            if (RootSuperServerManager.isModuleManaged()) {
                rootMode = true
                if (isConnected()) {
                    rootVersionSynced = true
                    return true
                }
                AppLog.logI("$TAG 检测到 Magisk 内置 MySuperServer，等待 Binder 注册")
                if (awaitBinder(timeoutMs)) {
                    rootVersionSynced = true
                    return true
                }
                // 服务端没起来时，再用 root 拉起模块的看护脚本；此路径不会
                // 覆盖模块内置的 Jar。
                AppLog.logW("$TAG 模块内置 MySuperServer 未连接，尝试 root 拉起看护脚本")
                if (RootSuperServerManager.ensureStarted(applicationContext) &&
                    awaitBinder(timeoutMs)
                ) {
                    rootVersionSynced = true
                    return true
                }
                AppLog.logW("$TAG 模块内置 MySuperServer 等待超时")
                return false
            }

            // 1. root 常驻模式：服务端由 /data/adb/mycardesk 下的看护脚本
            //    或开机 service.d 启动，APP 只负责部署和等待 Binder 注册。
            //    APP 升级后首次调用会同步一次服务端 Jar 版本。
            if (!rootVersionSynced && isConnected()) {
                rootVersionSynced = true
                RootSuperServerManager.ensureStarted(applicationContext)
            }
            if (isConnected()) {
                return true
            }

            if (RootSuperServerManager.ensureStarted(applicationContext)) {
                rootMode = true
                rootVersionSynced = true
                if (isConnected()) {
                    return true
                }
                if (awaitBinder(timeoutMs)) {
                    return true
                }
                // root 模式是当前设备的唯一正式启动方式，不再回退 ADB。
                AppLog.logW("$TAG root 模式等待 MySuperServer Binder 超时")
                return false
            }

            if (rootMode) {
                AppLog.logW("$TAG root 模式不可用，停止使用 ADB 回退")
                rootMode = false
            }

            // 2. 非 root 调试设备：保留原来的本地 ADB 启动路径作为降级。
            AppLog.logW("$TAG root 不可用，尝试旧 ADB 启动路径")
            return ensureStartedViaAdbLocked(applicationContext, timeoutMs)
        }
    }

    /**
     * 通过本地 127.0.0.1:5555 的 ADB shell 流启动 MySuperServer。
     *
     * <p>供设置页 ADB 模块在完成无线调试配对并激活 5555 端口后调用；
     * 不依赖 root，服务端以 shell 身份运行并通过 ContentProvider 回传 Binder。</p>
     */
    fun ensureStartedViaAdb(context: Context, timeoutMs: Long = SERVER_START_TIMEOUT_MS): Boolean {
        if (SystemPrivilege.isEnabled(context)) return true
        if (SuperServerAppClient.isAvailable(context)) {
            return ensureStarted(context, timeoutMs)
        }
        synchronized(attemptLock) {
            val applicationContext = context.applicationContext
            appContext = applicationContext
            if (isConnected()) return true
            return ensureStartedViaAdbLocked(applicationContext, timeoutMs)
        }
    }

    /**
     * 旧的非 root 启动路径。设备已经 root 时不会走到这里。
     */
    private fun ensureStartedViaAdbLocked(
        applicationContext: Context,
        timeoutMs: Long
    ): Boolean {
        val client = synchronized(startLock) {
            if (isConnected()) {
                return true
            }
            adbClient ?: LocalAdbClient(applicationContext).also { adbClient = it }
        }
        if (!client.ensureHealthyConnection()) {
            AppLog.logW("$TAG ADB 未连接，无法启动 MySuperServer")
            return false
        }

        val running = client.isSuperServerRunning()
        if (running) {
            AppLog.logI("$TAG MySuperServer 已启动，跳过启动，等待 Binder 注册")
        } else {
            synchronized(startLock) { binderLatch = CountDownLatch(1) }
            var started = startAndWaitForProcess(client, applicationContext)
            if (!started) {
                logStartFailure(client)
                // ADB socket 可能已半断开：重建连接后再补一次启动。
                if (!client.ensureHealthyConnection() ||
                    (!client.isSuperServerRunning() &&
                            !startAndWaitForProcess(client, applicationContext))
                ) {
                    AppLog.logW("$TAG MySuperServer 启动失败")
                    return false
                }
            }
        }

        if (awaitBinder(timeoutMs)) {
            return true
        }

        // Binder 未注册：进程若已退出则重启一次；仍存在则继续等待，
        // 避免把仍在初始化 / 正在注册的服务端杀掉。
        if (!client.isSuperServerRunning()) {
            AppLog.logW("$TAG MySuperServer 在等待期间退出，重新启动")
            if (!client.ensureHealthyConnection()) {
                return false
            }
            synchronized(startLock) { binderLatch = CountDownLatch(1) }
            if (!startAndWaitForProcess(client, applicationContext)) {
                logStartFailure(client)
                return false
            }
            return awaitBinder(timeoutMs)
        }
        AppLog.logW("$TAG 等待 MySuperServer Binder 超时；进程仍存在，不重复启动")
        return false
    }

    /**
     * 启动服务端并等待进程真正出现。
     *
     * <p>之前只等 2.4 秒，系统繁忙时进程还未出现就会再次拉起，容易同时
     * 存在多个 MySuperServer；这里放宽到 6 秒，并在启动命令未被 shell
     * 确认执行时由调用方重建 ADB 连接后重试。</p>
     */
    private fun startAndWaitForProcess(
        client: LocalAdbClient,
        context: Context
    ): Boolean {
        if (!startServerLocked(client, context)) {
            return false
        }
        repeat(PROCESS_APPEAR_CHECKS) {
            Thread.sleep(PROCESS_APPEAR_INTERVAL_MS)
            if (client.isSuperServerRunning()) {
                return true
            }
        }
        return client.isSuperServerRunning()
    }

    private fun logStartFailure(client: LocalAdbClient) {
        if (client.lastStartOutput.isNotBlank()) {
            AppLog.logW("$TAG MySuperServer shell 输出：${client.lastStartOutput.take(600)}")
        }
        val serverLog = client.runShell(
            "tail -n 40 ${SuperServerConstants.REMOTE_LOG_PATH} 2>/dev/null"
        )
        if (serverLog.isNotBlank()) {
            AppLog.logW("$TAG MySuperServer 启动日志：\n$serverLog")
        }
        val appProcessList = client.runShell(
            "ps -A -o PID,NAME,ARGS 2>/dev/null | grep -i app_process | grep -v grep"
        )
        if (appProcessList.isNotBlank()) {
            AppLog.logW("$TAG 当前 app_process：$appProcessList")
        }
    }

    private fun startServerLocked(adb: LocalAdbClient, context: Context): Boolean {
        val versionCode = appVersionCode(context)
        val remoteJar = adb.ensureServerJar(versionCode) {
            context.resources.openRawResource(R.raw.superserver)
        } ?: return false
        val userId = Process.myUid() / 100000
        return adb.startSuperServer(
            remoteJar,
            context.packageName,
            SuperServerConstants.BINDER_TOKEN,
            userId
        )
    }

    /**
     * 确保已经连接到 MySuperServer。供业务层在首次使用系统服务代理前调用。
     * 已存在服务进程时只等待服务端发送 Binder，不会重复启动。
     */
    fun ensureConnected(timeoutMs: Long = 8_000L): Boolean {
        if (SystemPrivilege.isEnabled()) return true
        if (isConnected()) {
            return true
        }
        val context = appContext ?: return false
        return ensureStarted(context, timeoutMs)
    }

    /** 在后台线程拉起服务，避免阻塞调用方。 */
    fun startAsync(context: Context) {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        if (SystemPrivilege.isEnabled(applicationContext)) {
            AppLog.logI("$TAG 系统签名模式，MySuperServer 不启动")
            return
        }
        Thread({
            val connected = runCatching { ensureStarted(applicationContext) }
                .onFailure { AppLog.logW("$TAG 启动 MySuperServer 失败：${it.message}") }
                .getOrDefault(false)
            if (!connected && autoRestart) {
                AppLog.logW("$TAG MySuperServer 首次启动未连接，安排重试")
                scheduleRestart()
            }
        }, "MySuperServerStart").apply {
            isDaemon = true
            start()
        }
    }

    /** 执行 shell 命令（在 MySuperServer 的 shell/root 身份下）。 */
    fun execShell(command: String): String {
        if (SystemPrivilege.isEnabled()) {
            AppLog.logW("$TAG 系统签名模式不执行 shell：$command")
            return "failed: in-process system mode does not support shell"
        }
        val service = getRemoteService() ?: return "failed: MySuperServer not connected"
        return runCatching { service.execShell(command) }
            .getOrElse { "failed: ${it.message}" }
    }

    /**
     * 把 APP 的 [com.sven.cardesk.appservice.IMyAppService] Binder 交给服务端。
     * 之后服务端可以主动 sendMsg 通知窗口应用休眠等事件。
     */
    private fun attachAppService() {
        runCatching { getRemoteService()?.attach(MyAppService) }
            .onFailure { AppLog.logW("$TAG attach app service error: ${it.message}") }
    }

    /**
     * 在 MySuperServer 进程中创建 APP 定义的 UserService，并返回它的 Binder。
     *
     * @param className APP APK 中的 UserService 实现类名
     */
    fun createUserService(
        context: Context,
        className: String,
        versionCode: Int = 1
    ): IBinder? {
        if (SystemPrivilege.isEnabled(context)) return null
        if (!ensureStarted(context)) {
            AppLog.logW("$TAG createUserService failed: MySuperServer not connected")
            return null
        }
        val service = getRemoteService() ?: return null
        return runCatching {
            service.createUserService(
                context.packageName,
                context.packageCodePath,
                className,
                Process.myUid(),
                versionCode
            )
        }.onFailure {
            AppLog.logW("$TAG createUserService error: ${it.message}")
        }.getOrNull()
    }

    fun destroyUserService(className: String) {
        if (SystemPrivilege.isEnabled()) return
        val service = getRemoteService() ?: return
        runCatching { service.destroyUserService(className) }
            .onFailure { AppLog.logW("$TAG destroyUserService error: ${it.message}") }
    }

    /** 主动停止服务。 */
    fun stop() {
        autoRestart = false
        runCatching { remoteService?.destroy() }
        synchronized(startLock) {
            remoteBinder = null
            remoteService = null
            adbClient?.close()
            adbClient = null
        }
        if (superServerAppMode) {
            runCatching { appContext?.let { SuperServerAppClient.unbind(it) } }
        }
    }

    /** 允许/禁止 Binder 断开后自动重启。 */
    fun setAutoRestart(enabled: Boolean) {
        autoRestart = enabled
        if (enabled) {
            restartAttempts = 0
        }
    }

    // ------------------------------------------------------------------
    // ContentProvider 回调（运行在应用进程的 Binder 线程）
    // ------------------------------------------------------------------

    /** 只接受 root、system、shell 以及应用自身 uid 的注册请求。 */
    @JvmStatic
    fun isTrustedUid(uid: Int): Boolean {
        val ownUid = Process.myUid()
        return uid == 0 || uid == 1000 || uid == 2000 || uid == ownUid
    }

    /** 固定口令校验，避免其它进程误注册。 */
    @JvmStatic
    fun isTokenValid(token: String?): Boolean {
        return SuperServerConstants.BINDER_TOKEN == token
    }

    /** 由 [MySuperServerBinderProvider] 在收到 Binder 后调用。 */
    @JvmStatic
    fun onBinderRegistered(binder: IBinder) {
        onBinderRegistered(binder, false)
    }

    /**
     * @param fromSuperServerApp true 表示来自独立 SuperServer APP 的
     *                           ServiceConnection；false 表示来自旧 root/ADB
     *                           ContentProvider 回传。
     */
    @JvmStatic
    fun onBinderRegistered(binder: IBinder, fromSuperServerApp: Boolean) {
        // 系统签名模式所有能力都在 APP 进程内完成，不再依赖 MySuperServer。
        // 已刷过旧 root / Magisk 模块的设备上，旧的 superServer 仍可能主动回传
        // Binder；如果这里接受，服务端退出时会触发 onDisconnected，把本来正常
        // 的进程内窗口全部拆掉且无法恢复。直接忽略。
        if (SystemPrivilege.isEnabled()) {
            AppLog.logI("$TAG 系统签名模式，忽略外部 MySuperServer Binder 注册")
            return
        }
        val context = appContext
        if (!fromSuperServerApp && context != null &&
            SuperServerAppClient.isAvailable(context)
        ) {
            // 设备已安装独立 SuperServer APP：优先使用绑定 Service，忽略旧
            // root/ADB Provider 回传的 Binder，避免两个服务端互相覆盖。
            AppLog.logI("$TAG 已启用独立 SuperServer APP，忽略旧 Provider Binder 注册")
            return
        }
        if (fromSuperServerApp) {
            superServerAppMode = true
            rootMode = false
        }
        synchronized(startLock) {
            if (remoteBinder === binder) {
                binderLatch.countDown()
                return
            }
            runCatching { remoteBinder?.unlinkToDeath(deathRecipient, 0) }
            runCatching { binder.linkToDeath(deathRecipient, 0) }
            remoteBinder = binder
            remoteService = IMySuperServer.Stub.asInterface(binder)
            restartAttempts = 0
            binderLatch.countDown()
        }
        AppLog.logI("$TAG 已连接 MySuperServer Binder")
        // 把 APP 的 IMyAppService Binder 传给服务端，建立服务端 -> APP 的
        // 反向通讯通道（窗口应用休眠通知等）。
        attachAppService()
        notifyConnected()
        runCatching { remoteService?.keepAlive(1) }
        if (BuildConfig.DEBUG) {
            Thread({
                val shell = runCatching { execShell("id") }.getOrElse { "error: $it" }
                val activityManager = runCatching {
                    SuperServerApi.getActivityManager()
                }.getOrNull()
                val currentUser = runCatching {
                    activityManager?.javaClass
                        ?.getMethod("getCurrentUser")
                        ?.invoke(activityManager)
                }.getOrNull()
                AppLog.logI("$TAG binder 自检 shell=$shell currentUser=$currentUser")
            }, "MySuperServerSelfCheck").apply {
                isDaemon = true
                start()
            }
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun awaitBinder(timeoutMs: Long): Boolean {
        // 轮询 isConnected() 而不是只依赖 CountDownLatch：服务端可能在我们
        // 创建新 latch 之前就完成了注册，轮询可以避免这种竞争导致误超时。
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (isConnected()) {
                return true
            }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) {
                return isConnected()
            }
            runCatching {
                binderLatch.await(minOf(remaining, 500L), TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun scheduleRestart() {
        val context = appContext ?: return
        if (restartAttempts >= MAX_RESTART_ATTEMPTS) {
            AppLog.logW("$TAG MySuperServer 连续重启失败，停止重试")
            return
        }
        restartAttempts++
        mainHandler.postDelayed({
            if (isConnected()) {
                return@postDelayed
            }
            AppLog.logI("$TAG 尝试重启 MySuperServer，第 $restartAttempts 次")
            startAsync(context)
        }, (RESTART_DELAY_MS * restartAttempts).coerceAtMost(MAX_RESTART_DELAY_MS))
    }

    private fun appVersionCode(context: Context): Long {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        }.getOrDefault(BuildConfig.VERSION_CODE.toLong())
    }
}
