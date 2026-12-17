package com.sven.cardesk.userservice

import android.app.ActivityOptions
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.hardware.display.VirtualDisplay
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.RequiresApi
import com.sven.cardesk.appservice.IMyAppService
import com.sven.cardesk.core.system.AppClipboard
import com.sven.cardesk.core.system.HiddenApiAccess
import com.sven.cardesk.privileged.InProcessInputHelper
import com.sven.cardesk.privileged.InProcessSystem
import com.sven.cardesk.privileged.SystemPrivilege
import com.sven.cardesk.superserver.DisplayFlagHelper
import com.sven.cardesk.superserver.SuperServerConstants
import com.sven.cardesk.userservice.scrcpy.ActivityManager
import com.sven.cardesk.userservice.scrcpy.DisplayManager
import org.json.JSONObject
import rikka.hidden.compat.ActivityManagerApis
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * APP 定义的 UserService 实现。
 *
 * <p>本类不会被 APP 主进程直接实例化，而是由 MySuperServer 的 app_process
 * 进程通过 {@code UserService.create} 从 APP APK 加载并实例化。因此：
 * - 代码运行在 MySuperServer 进程（shell/root）；
 * - 可以使用 shell 权限执行系统 API；
 * - 通过 Binder 把能力开放给 APP 主进程。</p>
 */
class MyUserService(private val context: Context?) : IMyUserService.Stub() {

    private companion object {
        const val TAG = "xie"

        /** 服务端实现版本标记，用于日志确认常驻进程是否真的加载了新 APK 的代码。 */
        const val SERVICE_IMPL_VERSION = 18

        const val TASK_QUERY_MAX = 30

        /** CarPhoneExtention 的字符 / 数字输入分支（shell `input text`）。 */
        const val KEYCODE_INPUT_TEXT = -2

        /** APP -> UserService 统一参数 JSON 的字段名。 */
        const val CONFIG_MEDIA_KEY_ROUTING = "mediaKeyRoutingEnabled"
        const val CONFIG_VOICE_ASSISTANT = "voiceAssistantEnabled"
        const val CONFIG_ORDER_ASSISTANT = "orderAssistantEnabled"
    }

    /**
     * 语音键盘输入专用单线程队列。
     *
     * shell `input` 命令本身会阻塞到注入完成；多段文本 / 数字必须严格按提交顺序
     * 执行，否则 adb 命令并发时会交错，导致输入框里的字符顺序错乱或丢失。
     */
    private val keyboardExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VoiceKeyboardInput").apply { isDaemon = true }
    }

    init {
        configureHostLogDir()
        UserMyLogUtils.logI(
            TAG,
            "MyUserService impl=$SERVICE_IMPL_VERSION loader=${javaClass.classLoader}"
        )
    }

    /**
     * 独立 SuperServer APP 进程的日志写到自己 APP 的外部文件目录，
     * 不能写业务 APP 的 Android/data 目录（跨 UID 会被 Scoped Storage 拒绝）。
     */
    private fun configureHostLogDir() {
        val ctx = context ?: return
        val app = ctx.applicationContext ?: ctx
        if (app.packageName != SuperServerConstants.SUPERSERVER_PACKAGE) return
        runCatching {
            val sharedDir = java.io.File(UserMyLogUtils.SHARED_LOG_DIR)
            if (!sharedDir.exists()) sharedDir.mkdirs()
            UserMyLogUtils.setLogDir(UserMyLogUtils.SHARED_LOG_DIR)
        }
    }

    constructor() : this(null)

    @Volatile
    private var appBinder: IBinder? = null

    /** 方向盘媒体键监听；由 APP 启动 / 停止。 */
    private var mediaKeyRouter: UserMediaKeyRouter? = null

    /**
     * APP 最近一次同步过来的参数。
     *
     * 后续新增需要 UserService 侧读取的配置，直接在这里扩展 JSON 字段即可。
     */
    @Volatile
    private var appConfig: JSONObject = JSONObject()

    /** 目标 APP 所在 user（多用户设备上 shell 进程默认在 user 0）。 */
    @Volatile
    private var targetUserId: Int = 0

    private val appDeathRecipient = IBinder.DeathRecipient {
        UserMyLogUtils.logI(TAG, "MyUserService APP binder died, releasing all virtual displays")
        stopMediaKeyRouting()
        UserProcessLifeChecker.onAppProcessDied()
        UserDisplayHelper.releaseAllDisplays()
    }

    override fun attachAppBinder(appBinder: IBinder?) {
        // 这是 APP 通过 Binder 调进来的：用调用方 uid 确定剪贴板所属 user。
        runCatching {
            val callingUid = Binder.getCallingUid()
            // UserHandle.getUserId 在公开 SDK 里不可见；uid / 100000 即 user id。
            targetUserId = callingUid / 100000
            UserMyLogUtils.logI(
                TAG,
                "MyUserService attachAppBinder callingUid=$callingUid targetUserId=$targetUserId"
            )
        }
        runCatching { this.appBinder?.unlinkToDeath(appDeathRecipient, 0) }
        this.appBinder = appBinder
        runCatching { appBinder?.linkToDeath(appDeathRecipient, 0) }
        UserMyLogUtils.logI("$TAG MyUserService attachAppBinder appBinder=$appBinder")
        // appBinder 从 APP 进程跨进程传到 UserService（运行在 MySuperServer
        // 进程）后是 BinderProxy，只实现了 IBinder，不会直接是 IMyAppService。
        // 必须通过 Stub.asInterface 取得本地实现或 Proxy 才能调用 sendMsg。
        val appService = appBinder?.let { binder ->
            runCatching { IMyAppService.Stub.asInterface(binder) }.getOrNull()
        }
        UserMyLogUtils.logI(
            "$TAG MyUserService attachAppBinder appService=$appService " +
                    "is MyAppService=${appService is IMyAppService}"
        )
        if (appService != null) {
            // 系统签名普通安装可能没有 SET_ACTIVITY_WATCHER；没有时跳过
            // 进程监听，窗口显示 / 触摸不受影响。
            val canWatch = context == null ||
                    !SystemPrivilege.isOwnProcess(context) ||
                    SystemPrivilege.canWatchActivities(context)
            if (canWatch) {
                UserProcessLifeChecker.init(appService)
            } else {
                UserMyLogUtils.logW(
                    "$TAG 缺少 SET_ACTIVITY_WATCHER，跳过窗口进程监听"
                )
            }
        }
        // 无障碍窗口树由 APP 进程内的 OrderAccessibilityService 注册提供；
        // superServer 是独立进程，在这里初始化 UiAutomation 对 APP 无意义，
        // 而且当前线程没有 Looper，只会产生一条误导性的 init failed 日志。
    }

    override fun getUid(): Int = Process.myUid()

    override fun updateAppConfig(json: String?): Boolean {
        UserMyLogUtils.logI(TAG, "updateAppConfig=$json uid=${Process.myUid()}")
        val config = runCatching { JSONObject(json.orEmpty()) }.getOrElse {
            UserMyLogUtils.logW("$TAG updateAppConfig parse failed: ${it.message}")
            return false
        }
        appConfig = config
        val routingEnabled = config.optBoolean(CONFIG_MEDIA_KEY_ROUTING, false)
        val voiceEnabled = config.optBoolean(CONFIG_VOICE_ASSISTANT, true)
        val orderEnabled = config.optBoolean(CONFIG_ORDER_ASSISTANT, true)
        return if (routingEnabled) {
            startMediaKeyRouting(voiceEnabled, orderEnabled)
        } else {
            stopMediaKeyRouting()
            true
        }
    }

    @Synchronized
    private fun startMediaKeyRouting(voiceEnabled: Boolean, orderEnabled: Boolean): Boolean {
        if (context != null && SystemPrivilege.isEnabled(context) &&
            !SystemPrivilege.canUseMediaKeys(context) &&
            !SystemPrivilege.canUseGlobalPriorityMediaKeys(context)
        ) {
            UserMyLogUtils.logW(
                TAG + " 缺少 SET_MEDIA_KEY_LISTENER / MODIFY_PHONE_STATE / " +
                        "MEDIA_CONTENT_CONTROL，APP 进程内媒体键不可用"
            )
            return false
        }
        val router = mediaKeyRouter ?: UserMediaKeyRouter(
            context = context,
            appBinderProvider = { appBinder }
        ).also { mediaKeyRouter = it }
        router.updateEnabled(voiceEnabled, orderEnabled)
        val started = router.start()
        UserMyLogUtils.logI(TAG, "startMediaKeyRouting result=$started")
        return started
    }

    @Synchronized
    private fun stopMediaKeyRouting() {
        mediaKeyRouter?.stop()
        mediaKeyRouter = null
    }

    override fun execShell(command: String): String {
        UserMyLogUtils.logI(TAG, "MyUserService execShell uid=${Process.myUid()} command=$command")
        if (command.isEmpty()) {
            return "failed: empty command"
        }
        var process: java.lang.Process? = null
        return try {
            process = ProcessBuilder("/system/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (output.isNotEmpty()) output.append('\n')
                    output.append(line)
                    line = reader.readLine()
                }
            }
            val code = process.waitFor()
            val text = output.toString()
            if (code != 0) {
                "failed:" + text.ifEmpty { "exit $code" }
            } else {
                text.ifEmpty { "success" }
            }
        } catch (throwable: Throwable) {
            UserMyLogUtils.logI(TAG, "MyUserService execShell error", throwable)
            "failed:$throwable"
        } finally {
            process?.destroy()
        }
    }

    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Int {
        return UserDisplayHelper.createNewVirtualDisplay(
            context,
            name,
            width,
            height,
            dpi,
            surface
        )
    }

    override fun startActivity(intent: Intent, displayId: Int): Boolean {
        UserMyLogUtils.logI(
            "MyUserService startActivity displayId=$displayId intent=${intent.component?.packageName}"
        )
        val serviceContext = context
        if (serviceContext != null && SystemPrivilege.isEnabled(serviceContext)) {
            // 系统签名模式：具备后台启动权限时优先用 ActivityOptions；
            // 失败 / 缺权限时继续走原来的 startActivityAsUser 逻辑兜底。
            val resumed = runCatching {
                com.sven.cardesk.utils.LifecycleUtils.getResumedActivity()
            }.getOrNull()
            if (SystemPrivilege.canStartActivity(serviceContext) || resumed != null) {
                // null = 等待主线程超时、结果未知：仍按成功处理，避免主线程空闲后
                // 原请求真的启动、调用方又失败重试导致同一窗口出现两个任务。
                val started = InProcessSystem.startActivity(serviceContext, intent, displayId)
                if (started != false) {
                    if (started == true) {
                        // 部分 ROM 会在新任务创建后把虚拟屏的 IME 策略重置为
                        // FALLBACK。建屏时设置过一次，这里启动成功后再确认一次，
                        // 否则系统键盘会回到主屏，而 WindowImeInputOverlay 又因为
                        // 记录的是“已生效”不弹兜底。
                        runCatching {
                            UserDisplayHelper.applyImePolicyLocal(serviceContext, displayId)
                        }
                    }
                    return true
                }
            }
            UserMyLogUtils.logW(
                "$TAG 进程内 startActivity 不可用（permission=" +
                        "${SystemPrivilege.canStartActivity(serviceContext)} resumed=$resumed），" +
                        "回退 startActivityAsUser"
            )
        }
        val isSuccess = UserDisplayHelper.startActivity(context, intent, displayId)

        UserMyLogUtils.logI(
            "MyUserService startActivity isSuccess=$isSuccess"
        )
        if (isSuccess) {
            return true
        }
        return try {
            val result = ActivityManager.startApp(
                context,
                intent.component?.packageName ?: "",
                displayId,
                false
            )
            UserMyLogUtils.logI("MyUserService startActivity startApp result=$result")
            result >= 0
        } catch (throwable: Throwable) {
            UserMyLogUtils.logI("MyUserService startActivity error", throwable)
            false
        }
    }

    /**
     * 在 MySuperServer 的 shell 进程中设置 displayId 并注入输入事件。
     * APP 进程没有隐藏 API 豁免，不能在 APP 侧调用 setDisplayId。
     */
    override fun injectTouch(event: MotionEvent, displayId: Int): Boolean {
        return try {
            UserTouchHelper.injectInputEvent(event, displayId)
        } finally {
            // 跨进程时这里是 Parcel 副本；本地调用由 UserServiceClient 先复制，
            // 两种路径下传入的对象都归 MyUserService 回收。
            event.recycle()
        }
    }

    override fun injectKey(event: KeyEvent, displayId: Int): Boolean {
        return UserTouchHelper.injectInputEvent(event, displayId)
    }

    /**
     * 语音“键盘输入”：按 CarPhoneExtention 的 NEW_PARAM_CAR_IME_INPUT 方式，
     * 在 shell 进程执行 adb `input` 命令。
     *
     * 所有命令进入单线程队列串行执行，保证多段文本 / 数字按提交顺序完整输入。
     * Binder 调用只负责入队，不阻塞 APP 主流程。
     */
    override fun keyboardInput(text: String?, keyCode: Int, displayId: Int): Boolean {
//        if (displayId < 0) return false
        val content = text.orEmpty()
        if (content.isEmpty() && keyCode < 0) return false

        UserMyLogUtils.logI(
            TAG,
            "MyUserService keyboardInput enqueue content=$content " +
                    "keyCode=$keyCode displayId=$displayId"
        )
        if (context != null && SystemPrivilege.isEnabled(context) &&
            SystemPrivilege.canInjectInput(context)
        ) {
            // 系统签名模式没有 shell 的 input 命令权限，改用进程内注入。
            return InProcessInputHelper.keyboardInput(context, content, keyCode, displayId)
        }
        keyboardExecutor.execute {
            try {
                // 优先在 UserService 进程内直接注入按键 / 文本（与系统签名模式
                // 共用 InProcessInputHelper）：shell / root 模式下此前每次输入
                // 都要启动一次 `sh -c input ...` 子进程，连续删除 / 输入时排队
                // 明显卡顿，长按删除甚至看起来没有生效。直接注入失败（例如
                // 某些 ROM 未授予注入权限）再回退到原来的 `input` 命令。
                if (displayId >= 0) {
                    val direct = InProcessInputHelper.injectDirect(
                        content, keyCode, displayId
                    ) { value -> setClipboardText(value) }
                    if (direct.success) {
                        UserMyLogUtils.logI(
                            TAG,
                            "MyUserService keyboardInput direct success " +
                                    "content=$content keyCode=$keyCode displayId=$displayId"
                        )
                        return@execute
                    }
                    if (direct.anyEventInjected) {
                        UserMyLogUtils.logW(
                            TAG + " MyUserService keyboardInput direct partial " +
                                    "content=$content keyCode=$keyCode displayId=$displayId, " +
                                    "skip shell fallback"
                        )
                        return@execute
                    }
                }
                // `input` 默认注入到主屏；虚拟屏窗口必须显式带 -d，
                // 否则文字 / 粘贴键会落到桌面而不是窗口里的应用。
                val displayArg = if (displayId >= 0) "-d $displayId " else ""
                when {
                    // 键盘上的单个字符
                    content.isNotEmpty() &&
                            keyCode == KEYCODE_INPUT_TEXT &&
                            isAsciiInput(content) -> {
                        val result = execShell(
                            "input ${displayArg}text ${shellQuote(content)}"
                        )
                        UserMyLogUtils.logI(
                            TAG,
                            "MyUserService keyboardInput inputText result=$result"
                        )
                    }
                    // 一整串字符串
                    content.isNotEmpty() -> {
                        // 中文等无法用 KeyCharacterMap 还原的字符串：
                        // 写剪贴板后发送 KEYCODE_PASTE（279）。
                        if (!setClipboardText(content)) {
                            // 剪贴板没写成功就不要再发粘贴键，否则会把旧内容
                            // 粘进输入框；交给 APP 侧的无障碍粘贴路径兜底。
                            UserMyLogUtils.logI(
                                TAG,
                                "MyUserService keyboardInput clipboard failed, skip paste"
                            )
                            return@execute
                        }
                        val result = execShell("input ${displayArg}keyevent 279")
                        UserMyLogUtils.logI(
                            TAG,
                            "MyUserService keyboardInput paste result=$result"
                        )
                    }
                    // 功能按钮；比如返回 首页 多任务
                    keyCode >= 0 -> {
                        val result = execShell("input ${displayArg}keyevent $keyCode")
                        UserMyLogUtils.logI(
                            TAG,
                            "MyUserService keyboardInput keyevent result=$result"
                        )
                    }
                }
            } catch (throwable: Throwable) {
                UserMyLogUtils.logI(TAG, "MyUserService keyboardInput error", throwable)
            }
        }
        return true
    }

    private fun isAsciiInput(text: String): Boolean =
        text.isNotEmpty() && text.all { it.code in 0x20..0x7E }

    /** 单引号包裹 shell 参数，避免空格 / 特殊字符被 shell 拆开。 */
    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    override fun registerWindowApp(
        packageName: String?,
        userId: Int,
        displayId: Int
    ) {
        if (context != null && SystemPrivilege.isOwnProcess(context) &&
            !SystemPrivilege.canWatchActivities(context)
        ) {
            return
        }
        UserProcessLifeChecker.registerWindowApp(context, packageName, userId, displayId)
    }

    override fun unregisterWindowApp(displayId: Int) {
        if (context != null && SystemPrivilege.isOwnProcess(context) &&
            !SystemPrivilege.canWatchActivities(context)
        ) {
            return
        }
        UserProcessLifeChecker.unregisterWindowApp(displayId)
    }

    override fun getDiaplayInfo(displayId: Int): MyDisplayInfo? {
        val displayInfo = DisplayManager.getInstance().getDisplayInfo(this, displayId)
        UserMyLogUtils.logI("MyUserService getDiaplayInfo MyDisplayInfo=$displayInfo")
        return displayInfo
    }

    /**
     * 写入系统剪贴板（语音“键盘输入”的粘贴依赖它）。
     *
     * <p>具体实现集中在 [UserClipboardHelper]：IClipboard 反射调用、AIDL 参数
     * 适配、shell / root 的读回策略都在那里维护，本类只负责转发。</p>
     */
    override fun setClipboardText(text: String): Boolean {
        if (context != null && SystemPrivilege.isEnabled(context)) {
            // 系统签名 / 独立 SuperServer APP 进程：优先用自身 Context 写剪贴板，
            // 避免 IClipboard 的 callingPackage 与当前 uid 不匹配。
            if (AppClipboard.writeText(context, text)) {
                return true
            }
        }
        return UserClipboardHelper.write(context, text, targetUserId)
    }

    /**
     * 指定 display 当前最上层 Activity，格式 `packageName/className`。
     *
     * ActivityManagerApis.getTasks 返回最近的运行任务（越靠前越新）；按 displayId
     * 过滤后取第一条即可得到该虚拟屏最上层的 Activity。语音“打乘客电话”用它判断
     * “号码输入 / 正在拨号 / 通话中”等电话页面，不再依赖 OCR。
     */
    @RequiresApi(Build.VERSION_CODES.S)
    override fun getTopActivity(displayId: Int): String? {
        if (displayId < 0) return null
        return try {
            // 1) 优先取系统当前获得焦点的 root task。
            val focused = runCatching {
                ActivityManagerApis.getFocusedRootTaskInfo()
            }.getOrNull()
            if (focused != null && readTaskDisplayId(focused) == displayId) {
                val component = focused.topActivity ?: focused.baseActivity
                if (component != null) {
                    val result = "${component.packageName}/${component.className}"
                    UserMyLogUtils.logI(
                        TAG,
                        "MyUserService getTopActivity focused displayId=$displayId result=$result"
                    )
                    return result
                }
            }

            // 2) 兜底：getTasks 按最近使用排序，取该 display 的第一条运行任务。
            val tasks = ActivityManagerApis.getTasks(TASK_QUERY_MAX)
            for (task in tasks.orEmpty()) {
                if (task == null || !task.isRunning) continue
                if (readTaskDisplayId(task) != displayId) continue
                val component = task.topActivity ?: task.baseActivity ?: continue
                val result = "${component.packageName}/${component.className}"
                UserMyLogUtils.logI(
                    TAG,
                    "MyUserService getTopActivity task displayId=$displayId result=$result"
                )
                return result
            }
            UserMyLogUtils.logI(
                TAG,
                "MyUserService getTopActivity displayId=$displayId result=null"
            )
            null
        } catch (throwable: Throwable) {
            UserMyLogUtils.logI(TAG, "MyUserService getTopActivity error", throwable)
            null
        }
    }

    private fun readTaskDisplayId(task: Any): Int? {
        var type: Class<*>? = task.javaClass
        while (type != null) {
            runCatching {
                val field = type.getDeclaredField("displayId")
                field.isAccessible = true
                return field.getInt(task)
            }
            type = type.superclass
        }
        return null
    }

    override fun resizeVirtualDisplay(displayId: Int, width: Int, height: Int, dpi: Int) {
        UserDisplayHelper.resizeVirtualDisplay(displayId, width, height, dpi)
    }

    override fun setVirtualDisplaySurface(displayId: Int, surface: Surface?) {
        UserDisplayHelper.setVirtualDisplaySurface(displayId, surface)
    }

    override fun releaseVirtualDisplay(displayId: Int) {
        UserDisplayHelper.releaseVirtualDisplay(displayId)
    }

    override fun setWifiEnabled(enable: Boolean): Boolean {
        val ctx = context ?: return false
        val manager = runCatching { ctx.getSystemService(WifiManager::class.java) }.getOrNull()
        if (manager == null) {
            UserMyLogUtils.logW("$TAG setWifiEnabled unavailable: WifiManager null")
            return false
        }
        val result = runCatching {
            @Suppress("DEPRECATION")
            manager.setWifiEnabled(enable)
        }.onFailure {
            UserMyLogUtils.logW("$TAG setWifiEnabled error: ${it.message}")
        }.getOrDefault(false)
        UserMyLogUtils.logI(
            "$TAG setWifiEnabled enable=$enable result=$result uid=${Process.myUid()}"
        )
        return result
    }

    override fun setBluetoothEnabled(enable: Boolean): Boolean {
        val ctx = context ?: return false
        val adapter = runCatching {
            ctx.getSystemService(BluetoothManager::class.java)?.adapter
                ?: BluetoothAdapter.getDefaultAdapter()
        }.getOrNull()
        if (adapter == null) {
            UserMyLogUtils.logW("$TAG setBluetoothEnabled unavailable: adapter null")
            return false
        }
        val result = runCatching {
            @Suppress("DEPRECATION")
            if (enable) adapter.enable() else adapter.disable()
        }.onFailure {
            UserMyLogUtils.logW("$TAG setBluetoothEnabled error: ${it.message}")
        }.getOrDefault(false)
        UserMyLogUtils.logI(
            "$TAG setBluetoothEnabled enable=$enable result=$result uid=${Process.myUid()}"
        )
        return result
    }

    override fun forceStopPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        UserMyLogUtils.logI(
            TAG,
            "MyUserService forceStopPackage pkg=$packageName uid=${Process.myUid()} " +
                    "targetUserId=$targetUserId"
        )
        var stopped = false
        val serviceContext = context
        if (serviceContext != null) {
            stopped = runCatching {
                HiddenApiAccess.allow()
                val manager = serviceContext.getSystemService(Context.ACTIVITY_SERVICE)
                        as? android.app.ActivityManager ?: return@runCatching false
                val method = manager.javaClass.getMethod(
                    "forceStopPackage",
                    String::class.java,
                    Int::class.javaPrimitiveType
                )
                method.invoke(manager, packageName, targetUserId)
                true
            }.onFailure {
                UserMyLogUtils.logW(
                    TAG + " forceStopPackage reflect failed pkg=$packageName: ${it.message}"
                )
            }.getOrDefault(false)
        }
        if (!stopped) {
            val command = "am force-stop --user $targetUserId ${shellQuote(packageName)}"
            val result = execShell(command)
            UserMyLogUtils.logI("$TAG forceStopPackage shell result=$result")
            stopped = !result.startsWith("failed:")
        }
        UserMyLogUtils.logI("$TAG forceStopPackage pkg=$packageName stopped=$stopped")
        return stopped
    }

    override fun destroy() {
        UserMyLogUtils.logI(TAG, "MyUserService destroy")
        stopMediaKeyRouting()
        keyboardExecutor.shutdownNow()
        UserDisplayHelper.releaseAllDisplays()
    }
}
