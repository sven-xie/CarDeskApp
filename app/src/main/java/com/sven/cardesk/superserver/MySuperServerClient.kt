package com.sven.cardesk.superserver

import android.content.Context
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * MySuperServer 客户端。
 *
 * <p>参考 CarPhoneExtention 的 adbServer 方案：</p>
 * 1. APP 作为 ADB Host 连接设备自身的 `127.0.0.1:5555`；
 * 2. 先检查 `MySuperServer` 进程是否已启动，已启动则不再启动；
 * 3. 未启动时把 `res/raw/superserver.jar` 推送到 `/data/local/tmp`，
 *    再通过 `app_process` 启动；
 * 4. 服务端通过 ContentProvider 把 `IMySuperServer` Binder 回传给 APP；
 * 5. APP 使用 [ShizukuBinderWrapper] 以 shell/root 身份代理系统服务调用。
 */
object MySuperServerClient {

    private const val TAG = "MySuperServerClient"
    private const val SERVER_START_TIMEOUT_MS = 12_000L
    private const val RESTART_DELAY_MS = 3_000L
    private const val MAX_RESTART_ATTEMPTS = 5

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

    private var restartAttempts = 0

    private val deathRecipient = IBinder.DeathRecipient {
        AppLog.w("$TAG MySuperServer Binder 已断开")
        synchronized(startLock) {
            remoteBinder = null
            remoteService = null
        }
        if (autoRestart) {
            scheduleRestart()
        }
    }

    /** 是否已经拿到可用的服务端 Binder。 */
    fun isConnected(): Boolean {
        remoteService ?: return false
        val binder = remoteBinder ?: return false
        return binder.isBinderAlive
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
        // 串行化启动尝试，避免 AppInitializer 与业务调用同时判断“未启动”
        // 而重复拉起两个 MySuperServer。
        synchronized(attemptLock) {
            val applicationContext = context.applicationContext
            appContext = applicationContext
            if (isConnected()) {
                return true
            }

            var startedByUs = false
            var adb: LocalAdbClient? = null
            synchronized(startLock) {
                if (isConnected()) {
                    return true
                }
                val client = adbClient ?: LocalAdbClient(applicationContext).also { adbClient = it }
                adb = client
                if (!client.isConnected() && !client.connect()) {
                    // 首次连接可能需要设备端授权 ADB 密钥，稍后重试一次。
                    Thread.sleep(1_000L)
                    if (!client.connect()) {
                        AppLog.w("$TAG ADB 未连接，无法启动 MySuperServer")
                        return false
                    }
                }

                binderLatch = CountDownLatch(1)
                val running = client.isSuperServerRunning()
                if (running) {
                    if (BuildConfig.DEBUG) {
                        client.runShell(
                            "killall MySuperServer"
                        )
                    } else {
                        AppLog.i("$TAG MySuperServer 已启动，跳过启动，等待 Binder 注册")
                        return@synchronized
                    }
                }
                if (!startServerLocked(client, applicationContext)) {
                    return false
                }
                startedByUs = true
            }

            // 刚通过 ADB shell 启动时，偶尔会出现 shell 流关闭导致进程未真正拉起。
            // 这里短轮询进程状态；未出现则立即补一次启动，避免等满超时。
            if (startedByUs) {
                val client = adb ?: return false
                var appeared = false
                var check = 0
                while (check < 4 && !appeared) {
                    Thread.sleep(600L)
                    appeared = client.isSuperServerRunning()
                    check++
                }
                if (!appeared) {
                    AppLog.w("$TAG MySuperServer 首次启动未出现进程，立即重试一次")
                    synchronized(startLock) {
                        if (isConnected()) {
                            return true
                        }
                        if (!client.isSuperServerRunning()) {
                            binderLatch = CountDownLatch(1)
                            if (!startServerLocked(client, applicationContext)) {
                                return false
                            }
                        }
                    }
                }
            }

            if (awaitBinder(timeoutMs)) {
                return true
            }

            // 旧服务可能在我们等待期间退出（例如它来自上一次 APP 会话的 ADB shell）。
            // 此时再检查一次进程：已退出则重新启动；仍存在则遵循“已启动不重复启动”。
            val currentAdb = adb
            synchronized(startLock) {
                if (isConnected()) {
                    return true
                }
                if (currentAdb != null && !currentAdb.isSuperServerRunning()) {
                    AppLog.w("$TAG MySuperServer 在等待期间退出，重新启动")
                    binderLatch = CountDownLatch(1)
                    if (!startServerLocked(currentAdb, applicationContext)) {
                        return false
                    }
                } else {
                    AppLog.w("$TAG 等待 MySuperServer Binder 超时；进程仍存在，不重复启动")
                    return false
                }
            }
            return awaitBinder(timeoutMs)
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
     * 已存在服务进程时只等待周期性 Binder 注册，不会重复启动。
     */
    fun ensureConnected(timeoutMs: Long = 8_000L): Boolean {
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
        Thread({
            runCatching { ensureStarted(applicationContext) }
                .onFailure { AppLog.w("$TAG 启动 MySuperServer 失败：${it.message}") }
        }, "MySuperServerStart").apply {
            isDaemon = true
            start()
        }
    }

    /** 执行 shell 命令（在 MySuperServer 的 shell/root 身份下）。 */
    fun execShell(command: String): String {
        val service = getRemoteService() ?: return "failed: MySuperServer not connected"
        return runCatching { service.execShell(command) }
            .getOrElse { "failed: ${it.message}" }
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
        if (!ensureStarted(context)) {
            AppLog.w("$TAG createUserService failed: MySuperServer not connected")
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
            AppLog.w("$TAG createUserService error: ${it.message}")
        }.getOrNull()
    }

    fun destroyUserService(className: String) {
        val service = getRemoteService() ?: return
        runCatching { service.destroyUserService(className) }
            .onFailure { AppLog.w("$TAG destroyUserService error: ${it.message}") }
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
        AppLog.i("$TAG 已连接 MySuperServer Binder")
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
                AppLog.i("$TAG binder 自检 shell=$shell currentUser=$currentUser")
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
        val latch = binderLatch
        val completed = runCatching {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        return completed && isConnected()
    }

    private fun scheduleRestart() {
        val context = appContext ?: return
        if (restartAttempts >= MAX_RESTART_ATTEMPTS) {
            AppLog.w("$TAG MySuperServer 连续重启失败，停止重试")
            return
        }
        restartAttempts++
        mainHandler.postDelayed({
            if (isConnected()) {
                return@postDelayed
            }
            AppLog.i("$TAG 尝试重启 MySuperServer，第 $restartAttempts 次")
            startAsync(context)
        }, RESTART_DELAY_MS)
    }

    private fun appVersionCode(context: Context): Long {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        }.getOrDefault(BuildConfig.VERSION_CODE.toLong())
    }
}
