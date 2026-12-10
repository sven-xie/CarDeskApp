package com.sven.cardesk.userservice

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.sven.cardesk.appservice.IMyAppService
import com.sven.cardesk.media.MediaKeyRouter
import com.sven.cardesk.media.MediaKeyTapDelegate
import java.lang.reflect.Proxy

/**
 * 在 MySuperServer 进程（root / shell）中注册全局媒体键监听。
 *
 * MySuperServer 的 [MyUserService] 由 APP APK 加载后运行在 app_process 进程，
 * UID 通常为 shell(2000) 或 root(0)：
 * - `com.android.shell` 在系统 Manifest 中声明了 SET_MEDIA_KEY_LISTENER；
 * - root 进程默认拥有全部权限。
 *
 * 双击动作通过 IMyAppService 通知 APP 进程，单击则从本进程转发给系统音乐。
 */
class UserMediaKeyRouter(
    private val context: Context?,
    private val appBinderProvider: () -> IBinder?
) {

    private companion object {
        const val TAG = "UserMediaKeyRouter"

        /** 单击转发后忽略媒体键的时间，防止注入事件被自身再次接管。 */
        const val FORWARD_IGNORE_MS = 300L

        /** 系统隐藏 SystemApi 权限，公开 SDK 中没有对应常量。 */
        const val SET_MEDIA_KEY_LISTENER = "android.permission.SET_MEDIA_KEY_LISTENER"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val audioManager = context?.getSystemService(AudioManager::class.java)
    private val bluetoothManager = context?.getSystemService(BluetoothManager::class.java)

    private var mediaSessionManager: MediaSessionManager? = null

    @Volatile
    private var voiceEnabled = true

    @Volatile
    private var orderAssistantEnabled = true

    private val tapDelegate = MediaKeyTapDelegate(
        handler = handler,
        isBluetoothConnected = ::queryBluetoothConnected,
        isKeyEnabled = ::isKeyEnabled,
        onSingleTap = ::dispatchMediaKey,
        onDoubleTap = ::notifyAppDoubleTap
    )

    private var mediaKeyListener: Any? = null
    private var injectedKeyCode = 0
    private var injectedDownTime = -1L
    private var ignoreKeyUntil = 0L
    private var started = false

    fun updateEnabled(voiceEnabled: Boolean, orderAssistantEnabled: Boolean) {
        this.voiceEnabled = voiceEnabled
        this.orderAssistantEnabled = orderAssistantEnabled
    }

    /** @return 是否成功注册。 */
    fun start(): Boolean {
        if (started) return true
        val manager = obtainMediaSessionManager() ?: run {
            UserMyLogUtils.logW("$TAG start skipped: context or MediaSessionManager unavailable")
            return false
        }
        val registered = runCatching {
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
            val cause = it.cause ?: it
            UserMyLogUtils.logW(
                "$TAG register failed uid=${android.os.Process.myUid()} " +
                        "permission=${context?.checkSelfPermission(SET_MEDIA_KEY_LISTENER)} " +
                        "${cause.javaClass.simpleName}: ${cause.message}"
            )
            false
        }
        if (!registered) return false
        started = true
        UserMyLogUtils.logI(
            TAG,
            "registered uid=${android.os.Process.myUid()} " +
                    "bluetooth=${queryBluetoothConnected()}"
        )
        return true
    }

    fun stop() {
        if (!started) return
        started = false
        tapDelegate.reset()
        val listener = mediaKeyListener
        mediaKeyListener = null
        if (listener == null) return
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
            val cause = it.cause ?: it
            UserMyLogUtils.logW(
                "$TAG unregister failed: ${cause.javaClass.simpleName}: ${cause.message}"
            )
        }
        UserMyLogUtils.logI(TAG, "stopped")
    }

    /**
     * MySuperServer 是 app_process，没有走 ActivityThread#initializeMainlineModules()，
     * 因此 android.media.MediaFrameworkPlatformInitializer 里的 MediaServiceManager 为 null，
     * 直接构造 MediaSessionManager 会触发 NPE。这里按 ActivityThread 的做法补一次初始化。
     */
    @Synchronized
    private fun obtainMediaSessionManager(): MediaSessionManager? {
        mediaSessionManager?.let { return it }
        val application = context ?: return null
        runCatching {
            val initializer = Class.forName("android.media.MediaFrameworkPlatformInitializer")
            val getter = initializer.getMethod("getMediaServiceManager")
            if (getter.invoke(null) == null) {
                val managerClass = Class.forName("android.media.MediaServiceManager")
                val serviceManager = managerClass.getConstructor().newInstance()
                initializer.getMethod("setMediaServiceManager", managerClass)
                    .invoke(null, serviceManager)
                UserMyLogUtils.logI(TAG, "MediaServiceManager initialized")
            }
        }.onFailure {
            val cause = it.cause ?: it
            UserMyLogUtils.logW(
                "$TAG init MediaServiceManager failed: " +
                        "${cause.javaClass.simpleName}: ${cause.message}"
            )
        }
        return runCatching {
            application.getSystemService(MediaSessionManager::class.java)
        }.onFailure {
            val cause = it.cause ?: it
            UserMyLogUtils.logW(
                "$TAG get MediaSessionManager failed: " +
                        "${cause.javaClass.simpleName}: ${cause.message}"
            )
        }.getOrNull()?.also { mediaSessionManager = it }
    }

    private fun handleMediaKey(event: KeyEvent): Boolean {
        if (isSelfInjected(event)) return false
        if (SystemClock.uptimeMillis() < ignoreKeyUntil) return false
        val handled = tapDelegate.handle(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            UserMyLogUtils.logI(
                TAG,
                "media key code=${event.keyCode} consumed=$handled"
            )
        }
        return handled
    }

    private fun isKeyEnabled(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT -> voiceEnabled
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> orderAssistantEnabled
        else -> false
    }

    private fun notifyAppDoubleTap(keyCode: Int) {
        val action = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> MediaKeyRouter.REMOTE_ACTION_VOICE_WAKE
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> MediaKeyRouter.REMOTE_ACTION_CONFIRM_ORDER
            else -> return
        }
        val binder = appBinderProvider() ?: run {
            UserMyLogUtils.logW("$TAG notifyAppDoubleTap skipped: app binder is null")
            return
        }
        runCatching {
            IMyAppService.Stub.asInterface(binder)?.sendMsg(
                "{\"type\":\"media_key_action\",\"action\":\"$action\"}"
            )
            UserMyLogUtils.logI(TAG, "notify app media key action=$action")
        }.onFailure {
            UserMyLogUtils.logW("$TAG notifyAppDoubleTap failed: ${it.message}")
        }
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val manager = audioManager ?: return
        UserMyLogUtils.logI(TAG, "single tap forward key=$keyCode")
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
            UserMyLogUtils.logW("$TAG dispatch media key failed: ${it.message}")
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

    @SuppressLint("MissingPermission")
    private fun queryBluetoothConnected(): Boolean {
        val manager = bluetoothManager ?: return false
        // root / shell 进程直接查询；个别 ROM 权限异常时按未连接处理，避免打断按键流程。
        return runCatching {
            val adapter = manager.adapter ?: return@runCatching false
            if (!adapter.isEnabled) return@runCatching false
            val profiles = intArrayOf(
                BluetoothProfile.HEADSET,
                BluetoothProfile.A2DP,
                4,  // BluetoothProfile.HID_HOST
                11  // BluetoothProfile.A2DP_SINK
            )
            profiles.any { profile ->
                runCatching {
                    manager.getConnectedDevices(profile).orEmpty().isNotEmpty()
                }.getOrDefault(false)
            }
        }.getOrDefault(false)
    }
}
