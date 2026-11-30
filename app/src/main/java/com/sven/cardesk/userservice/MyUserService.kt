package com.sven.cardesk.userservice

import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.RequiresApi
import com.sven.cardesk.appservice.IMyAppService
import com.sven.cardesk.superserver.DisplayFlagHelper
import com.sven.cardesk.userservice.scrcpy.ActivityManager
import com.sven.cardesk.userservice.scrcpy.DisplayManager
import rikka.hidden.compat.ActivityManagerApis
import java.io.BufferedReader
import java.io.InputStreamReader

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
        const val SERVICE_IMPL_VERSION = 7

        const val TASK_QUERY_MAX = 30
    }

    init {
        UserMyLogUtils.logI(
            TAG,
            "MyUserService impl=$SERVICE_IMPL_VERSION loader=${javaClass.classLoader}"
        )
    }

    constructor() : this(null)

    private var appBinder: IBinder? = null

    private val appDeathRecipient = IBinder.DeathRecipient {
        UserMyLogUtils.logI(TAG, "MyUserService APP binder died, releasing all virtual displays")
        UserDisplayHelper.releaseAllDisplays()
    }

    override fun attachAppBinder(appBinder: IBinder?) {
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
            // 这里可以获取到 上下文context 这个是SuperServer中创建UserService的时候会传入shellContext；
            UserProcessLifeChecker.init(appService)
        }
        // 无障碍窗口树由 APP 进程内的 OrderAccessibilityService 注册提供；
        // superServer 是独立进程，在这里初始化 UiAutomation 对 APP 无意义，
        // 而且当前线程没有 Looper，只会产生一条误导性的 init failed 日志。
    }

    override fun getUid(): Int = Process.myUid()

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
        val isSuccess = UserDisplayHelper.startActivity(context, intent, displayId)

        UserMyLogUtils.logI(
            "MyUserService startActivity isSuccess=$isSuccess"
        )
        if (isSuccess) {
            return true
        }
        return try {
            ActivityManager.startApp(context, intent.component?.packageName ?: "", displayId, false)
            true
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
            event.recycle()
        }
    }

    override fun injectKey(event: KeyEvent, displayId: Int): Boolean {
        return UserTouchHelper.injectInputEvent(event, displayId)
    }

    override fun registerWindowApp(
        packageName: String?,
        userId: Int,
        displayId: Int
    ) {
        UserProcessLifeChecker.registerWindowApp(context, packageName, userId, displayId)
    }

    override fun unregisterWindowApp(displayId: Int) {
        UserProcessLifeChecker.unregisterWindowApp(displayId)
    }

    override fun getDiaplayInfo(displayId: Int): MyDisplayInfo? {
        val displayInfo = DisplayManager.getInstance().getDisplayInfo(this, displayId)
        UserMyLogUtils.logI("MyUserService getDiaplayInfo MyDisplayInfo=$displayInfo")
        return displayInfo
    }

    /**
     * 在 shell 进程中写入系统剪贴板。
     *
     * 语音“键盘输入”对 Flutter / WebView 输入框无法使用 ACTION_SET_TEXT，
     * 需要客户端执行 ACTION_PASTE / 注入 KEYCODE_PASTE。APP 进程在虚拟屏键盘
     * 弹出时会主动放弃焦点，Android 10+ 会拒绝其访问剪贴板，因此改由 shell 进程写入，
     * 与 CarPhoneExtention 的 adbServer ClipboardManager 做法一致。
     */
    override fun setClipboardText(text: String): Boolean {
        val currentContext = context ?: return false
        return try {
            val manager = currentContext.getSystemService(ClipboardManager::class.java)
                ?: return false
            manager.setPrimaryClip(
                ClipData.newPlainText("cardesk_voice_input", text)
            )
            UserMyLogUtils.logI(TAG, "MyUserService setClipboardText length=${text.length}")
            true
        } catch (throwable: Throwable) {
            UserMyLogUtils.logI(TAG, "MyUserService setClipboardText error", throwable)
            false
        }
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

    override fun destroy() {
        UserMyLogUtils.logI(TAG, "MyUserService destroy")
        UserDisplayHelper.releaseAllDisplays()
    }
}
