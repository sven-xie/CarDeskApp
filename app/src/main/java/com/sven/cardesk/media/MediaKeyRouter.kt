package com.sven.cardesk.media

import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.userservice.UserServiceClient
import com.sven.cardesk.utils.Utils
import com.sven.cardesk.voice.VoiceAssistantService
import java.lang.reflect.Proxy

/**
 * 方向盘上下一曲按键路由器。
 *
 * 蓝牙连接后接管上下一曲：
 * - 短时间连续按两次“下一曲”触发语音识别；
 * - 短时间连续按两次“上一曲”触发自动确认当前订单；
 * - 只按一次时，等双击窗口结束后把原始媒体键转发给系统音乐，正常切歌。
 *
 * 监听位置按权限自动选择：
 * 1. APP 进程持有 `SET_MEDIA_KEY_LISTENER`（platform 签名 + 系统安装）时，
 *    直接使用 `MediaSessionManager#setOnMediaKeyListener`；
 * 2. 普通安装没有该签名权限时，交给运行在 MySuperServer 中的
 *    UserService（root / shell 身份，天然持有该权限）注册监听，
 *    双击动作再通过 IMyAppService 通知 APP 进程执行。
 */
object MediaKeyRouter {

    private const val TAG = "MediaKeyRouter"

    /** 单击转发后忽略媒体键的时间，防止注入事件被自身再次接管。 */
    private const val FORWARD_IGNORE_MS = 300L

    /** 系统隐藏 SystemApi 权限，公开 SDK 中没有对应常量。 */
    private const val SET_MEDIA_KEY_LISTENER_PERMISSION =
        "android.permission.SET_MEDIA_KEY_LISTENER"

    /** UserService -> APP 的双击动作类型。 */
    const val REMOTE_ACTION_VOICE_WAKE = "voice_wake"
    const val REMOTE_ACTION_CONFIRM_ORDER = "confirm_order"

    private enum class Mode {
        NONE,
        APP,
        USER_SERVICE
    }

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var started = false

    private var mode = Mode.NONE

    /** 用于取消“绑定 UserService 期间被 stop”的竞态。 */
    private var routingGeneration = 0

    private var appContext: Context? = null
    private var preferences: DesktopPreferences? = null
    private var audioManager: AudioManager? = null
    private var mediaSessionManager: MediaSessionManager? = null

    /** 注册到系统的 OnMediaKeyListener 代理，stop 时用于置空。 */
    private var mediaKeyListener: Any? = null

    private var tapDelegate: MediaKeyTapDelegate? = null

    /** 单击转发时注入的媒体键，避免再次被本监听消费形成循环。 */
    private var injectedKeyCode = 0
    private var injectedDownTime = -1L
    private var ignoreKeyUntil = 0L

    @Volatile
    private var bluetoothConnected = false

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val connected = queryBluetoothConnected()
            if (connected != bluetoothConnected) {
                bluetoothConnected = connected
                AppLog.logI("$TAG 蓝牙连接状态变化，connected=$connected")
            }
        }
    }

    /** 权限通过后由 MainActivity 启动；重复调用安全。 */
    fun start(context: Context) {
        if (started) {
            // 设置页可能刚修改过语音助手 / 接单助手开关，重新同步给 UserService。
            refreshUserServiceFeatures()
            return
        }
        started = true
        val application = context.applicationContext
        appContext = application
        preferences = DesktopPreferences(application)
        audioManager = application.getSystemService(AudioManager::class.java)
        mediaSessionManager = application.getSystemService(MediaSessionManager::class.java)
        tapDelegate = MediaKeyTapDelegate(
            handler = handler,
            isBluetoothConnected = { bluetoothConnected },
            isKeyEnabled = ::isFeatureEnabled,
            onSingleTap = ::performSingleAction,
            onDoubleTap = ::performDoubleAction
        )

        val hasPermission = hasSetMediaKeyListenerPermission()
        AppLog.logI(
            "$TAG 启动，蓝牙连接=${queryBluetoothConnected()}，" +
                    "SET_MEDIA_KEY_LISTENER 已授予=$hasPermission"
        )
        if (hasPermission && startAppSideRouting()) return
        startUserServiceRouting()
    }

    fun stop() {
        if (!started) return
        started = false
        routingGeneration++
        val currentMode = mode
        mode = Mode.NONE
        tapDelegate?.reset()
        tapDelegate = null
        when (currentMode) {
            Mode.APP -> {
                unregisterMediaKeyListener()
                unregisterBluetoothReceiver()
            }

            Mode.USER_SERVICE -> disableUserServiceRouting()

            Mode.NONE -> Unit
        }
        AppLog.logI("$TAG 停止")
    }

    // ---------------------------------------------------------------- APP 进程监听

    private fun startAppSideRouting(): Boolean {
        bluetoothConnected = queryBluetoothConnected()
        registerBluetoothReceiver()
        if (!registerMediaKeyListener()) {
            unregisterBluetoothReceiver()
            return false
        }
        mode = Mode.APP
        AppLog.logI("$TAG 已由 APP 进程注册全局媒体键监听")
        return true
    }

    private fun registerMediaKeyListener(): Boolean {
        val manager = mediaSessionManager ?: run {
            AppLog.logW("$TAG 无法获取 MediaSessionManager，媒体键监听未启用")
            return false
        }
        return runCatching {
            // MediaSessionManager#setOnMediaKeyListener 是 @SystemApi 隐藏方法，
            // 通过动态代理实现隐藏接口，避免直接引用编译期不可见的符号。
            val listenerClass = Class.forName(
                "android.media.session.MediaSessionManager\$OnMediaKeyListener"
            )
            val listener = Proxy.newProxyInstance(
                listenerClass.classLoader,
                arrayOf(listenerClass)
            ) { proxy, method, args ->
                when (method.name) {
                    "onMediaKey" -> {
                        val event = args?.firstOrNull() as? KeyEvent
                        event != null && handleMediaKey(event)
                    }

                    "toString" -> TAG
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> false
                }
            }
            val method = MediaSessionManager::class.java.getMethod(
                "setOnMediaKeyListener",
                listenerClass,
                Handler::class.java
            )
            method.invoke(manager, listener, handler)
            mediaKeyListener = listener
            true
        }.getOrElse {
            logReflectFailure("注册全局媒体键监听", it)
            false
        }
    }

    private fun unregisterMediaKeyListener() {
        if (mediaKeyListener == null) return
        mediaKeyListener = null
        val manager = mediaSessionManager ?: return
        runCatching {
            val listenerClass = Class.forName(
                "android.media.session.MediaSessionManager\$OnMediaKeyListener"
            )
            val method = MediaSessionManager::class.java.getMethod(
                "setOnMediaKeyListener",
                listenerClass,
                Handler::class.java
            )
            method.invoke(manager, null, null)
        }.onFailure {
            logReflectFailure("注销全局媒体键监听", it)
        }
    }

    private fun logReflectFailure(action: String, error: Throwable) {
        // Method.invoke 抛出的 InvocationTargetException 自身 message 为 null，
        // 真正原因（多为 SecurityException）在 cause 中。
        val cause = error.cause ?: error
        AppLog.logW(
            "$TAG $action 失败：${cause.javaClass.simpleName}: ${cause.message}；" +
                    "SET_MEDIA_KEY_LISTENER 已授予=${hasSetMediaKeyListenerPermission()}，" +
                    "该权限为 signature|privileged，当前安装不可用时会改用 UserService"
        )
    }

    private fun hasSetMediaKeyListenerPermission(): Boolean {
        val context = appContext ?: return false
        return ContextCompat.checkSelfPermission(
            context,
            SET_MEDIA_KEY_LISTENER_PERMISSION
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * @return true 表示消费该事件，不再交给系统音乐。
     */
    private fun handleMediaKey(event: KeyEvent): Boolean {
        if (isSelfInjected(event)) return false
        // 转发后的短时间窗口内不再接管任何媒体键，避免个别系统改写 downTime
        // 导致自己注入的按键被再次当成方向盘按键，形成循环。
        if (SystemClock.uptimeMillis() < ignoreKeyUntil) return false
        return tapDelegate?.handle(event) == true
    }

    private fun isFeatureEnabled(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT -> preferences?.voiceAssistantEnabled == true
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> OrderAssistantEngine.isAssistantEnabled()
        else -> false
    }

    private fun performSingleAction(keyCode: Int) {
        val label = if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) "下一曲" else "上一曲"
        AppLog.logI("$TAG 单击$label，转发给系统音乐")
        dispatchMediaKey(keyCode)
    }

    private fun performDoubleAction(keyCode: Int) {
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                AppLog.logI("$TAG 连续下一曲，触发语音识别")
                appContext?.let { VoiceAssistantService.startMediaKeyWake(it) }
            }

            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                AppLog.logI("$TAG 连续上一曲，触发自动确认订单")
                OrderAssistantEngine.autoConfirmOrderByMediaKey()
            }
        }
    }

    // ---------------------------------------------------------------- UserService 监听

    private fun startUserServiceRouting() {
        val context = appContext ?: return
        mode = Mode.USER_SERVICE
        val currentGeneration = ++routingGeneration
        AppLog.logI("$TAG 改用 UserService(root/shell) 注册全局媒体键监听")
        Thread({
            val service = UserServiceClient.bind(context)
            if (service == null) {
                AppLog.logW("$TAG UserService 不可用，媒体键监听未启用")
                if (currentGeneration == routingGeneration && mode == Mode.USER_SERVICE) {
                    mode = Mode.NONE
                    started = false
                }
                return@Thread
            }
            if (currentGeneration != routingGeneration || mode != Mode.USER_SERVICE) {
                runCatching { service.setMediaKeyRoutingEnabled(false, false, false) }
                return@Thread
            }
            val voiceEnabled = preferences?.voiceAssistantEnabled == true
            val orderEnabled = OrderAssistantEngine.isAssistantEnabled()
            val enabled = runCatching {
                service.setMediaKeyRoutingEnabled(true, voiceEnabled, orderEnabled)
            }.onFailure {
                AppLog.logW("$TAG 请求 UserService 监听媒体键失败：${it.message}")
            }.getOrDefault(false)
            if (enabled) {
                AppLog.logI("$TAG 已由 UserService(root/shell) 注册全局媒体键监听")
            } else {
                AppLog.logW("$TAG UserService 注册全局媒体键监听失败")
                if (currentGeneration == routingGeneration && mode == Mode.USER_SERVICE) {
                    mode = Mode.NONE
                    started = false
                }
            }
        }, "MediaKeyRouterBind").apply {
            isDaemon = true
            start()
        }
    }

    private fun disableUserServiceRouting() {
        val service = UserServiceClient.get() ?: return
        Thread({
            runCatching { service.setMediaKeyRoutingEnabled(false, false, false) }
                .onFailure { AppLog.logW("$TAG 关闭 UserService 媒体键监听失败：${it.message}") }
        }, "MediaKeyRouterUnbind").apply {
            isDaemon = true
            start()
        }
    }

    /** 语音助手 / 接单助手开关变化后，把最新状态同步给 UserService。 */
    private fun refreshUserServiceFeatures() {
        if (mode != Mode.USER_SERVICE) return
        val service = UserServiceClient.get() ?: return
        val voiceEnabled = preferences?.voiceAssistantEnabled == true
        val orderEnabled = OrderAssistantEngine.isAssistantEnabled()
        Thread({
            runCatching {
                service.setMediaKeyRoutingEnabled(true, voiceEnabled, orderEnabled)
            }.onFailure {
                AppLog.logW("$TAG 更新 UserService 媒体键开关失败：${it.message}")
            }
        }, "MediaKeyRouterFeatures").apply {
            isDaemon = true
            start()
        }
    }

    /** UserService 判定双击后，通知 APP 进程执行实际动作。 */
    fun handleRemoteAction(action: String) {
        // IMyAppService.sendMsg 在 Binder 线程执行，订单确认等动作依赖主线程。
        handler.post { handleRemoteActionOnMain(action) }
    }

    private fun handleRemoteActionOnMain(action: String) {
        val context = appContext ?: runCatching { Utils.getContext() }.getOrNull() ?: return
        when (action) {
            REMOTE_ACTION_VOICE_WAKE -> {
                AppLog.logI("$TAG 收到 UserService 连续下一曲，触发语音识别")
                VoiceAssistantService.startMediaKeyWake(context)
            }

            REMOTE_ACTION_CONFIRM_ORDER -> {
                AppLog.logI("$TAG 收到 UserService 连续上一曲，触发自动确认订单")
                OrderAssistantEngine.autoConfirmOrderByMediaKey()
            }

            else -> AppLog.logW("$TAG 未知 UserService 媒体键动作：$action")
        }
    }

    // ---------------------------------------------------------------- 媒体键转发

    /**
     * 把单击转发给系统音乐。使用 AudioManager 派发原始媒体键，保留系统对当前
     * 媒体会话 / 蓝牙 AVRCP 的默认路由；注入时间戳用于避免被本监听再次拦截。
     */
    private fun dispatchMediaKey(keyCode: Int) {
        val manager = audioManager ?: return
        val now = SystemClock.uptimeMillis()
        injectedKeyCode = keyCode
        injectedDownTime = now
        ignoreKeyUntil = now + FORWARD_IGNORE_MS
        runCatching {
            manager.dispatchMediaKeyEvent(
                KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
            )
            manager.dispatchMediaKeyEvent(
                KeyEvent(now, now + 1, KeyEvent.ACTION_UP, keyCode, 0)
            )
        }.onFailure {
            injectedKeyCode = 0
            injectedDownTime = -1L
            AppLog.logW("$TAG 转发媒体键失败：${it.message}")
        }
    }

    private fun isSelfInjected(event: KeyEvent): Boolean {
        if (event.keyCode != injectedKeyCode || event.downTime != injectedDownTime) return false
        if (event.action == KeyEvent.ACTION_UP) {
            injectedKeyCode = 0
            injectedDownTime = -1L
        }
        return true
    }

    // ---------------------------------------------------------------- 蓝牙状态

    private fun registerBluetoothReceiver() {
        val context = appContext ?: return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                bluetoothReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }.onFailure {
            AppLog.logW("$TAG 注册蓝牙状态广播失败：${it.message}")
        }
    }

    private fun unregisterBluetoothReceiver() {
        val context = appContext ?: return
        runCatching { context.unregisterReceiver(bluetoothReceiver) }
            .onFailure { AppLog.logW("$TAG 注销蓝牙状态广播失败：${it.message}") }
    }

    private fun queryBluetoothConnected(): Boolean {
        val context = appContext ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return false
        val adapter = manager.adapter ?: return false
        if (!adapter.isEnabled) return false
        // BluetoothProfile.HID_HOST / A2DP_SINK 未暴露在公开 SDK 中，
        // 这里使用系统稳定的 profile 数值，兼容蓝牙方向盘 / 遥控器与车机音频接收。
        val profiles = intArrayOf(
            BluetoothProfile.HEADSET,
            BluetoothProfile.A2DP,
            4,  // BluetoothProfile.HID_HOST
            11  // BluetoothProfile.A2DP_SINK
        )
        return profiles.any { profile ->
            runCatching {
                manager.getConnectedDevices(profile).orEmpty().isNotEmpty()
            }.getOrDefault(false)
        }
    }
}
