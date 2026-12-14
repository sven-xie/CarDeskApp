package com.sven.cardesk.userservice

import android.content.Context
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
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
 * 本进程不检查蓝牙连接状态；蓝牙连接引导由 APP 进程负责。
 */
class UserMediaKeyRouter(
    private val context: Context?,
    private val appBinderProvider: () -> IBinder?
) {

    private companion object {
        const val TAG = "UserMediaKeyRouter"

        /** 系统隐藏 SystemApi 权限，公开 SDK 中没有对应常量。 */
        const val SET_MEDIA_KEY_LISTENER = "android.permission.SET_MEDIA_KEY_LISTENER"
    }

    /**
     * 媒体键回调与双击延迟不能放在 MySuperServer 主线程：
     * 主线程还要处理窗口 / Binder / 日志，繁忙时会把 400ms 的双击窗口拖到数秒。
     */
    private val callbackThread = HandlerThread("UserMediaKeyRouter").apply { start() }
    private val handler = Handler(callbackThread.looper)

    private var mediaSessionManager: MediaSessionManager? = null

    @Volatile
    private var voiceEnabled = true

    @Volatile
    private var orderAssistantEnabled = true

    private val tapDelegate = MediaKeyTapDelegate(
        handler = handler,
        isKeyEnabled = ::isKeyEnabled,
        onSingleTap = ::dispatchMediaKey,
        onDoubleTap = ::notifyAppDoubleTap
    )

    private var mediaKeyListener: Any? = null
    private var started = false

    fun updateEnabled(voiceEnabled: Boolean, orderAssistantEnabled: Boolean) {
        this.voiceEnabled = voiceEnabled
        this.orderAssistantEnabled = orderAssistantEnabled
    }

    /** @return 是否成功注册。 */
    fun start(): Boolean {
        if (started) return true
        // setOnMediaKeyListener / OnMediaKeyListener 是隐藏 API。APP 进程内的
        // 系统签名模式（以及部分开启 hiddenapi 过滤的 ROM）必须先申请豁免。
        com.sven.cardesk.core.system.HiddenApiAccess.allow()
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
            "registered uid=${android.os.Process.myUid()}"
        )
        return true
    }

    fun stop() {
        if (!started) {
            runCatching { callbackThread.quitSafely() }
            return
        }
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
        runCatching { callbackThread.quitSafely() }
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
        UserMyLogUtils.logI(TAG, "single tap forward key=$keyCode")
        // 直接控制当前媒体会话。不再使用 AudioManager.dispatchMediaKeyEvent：
        // MySuperServer 的 shell 上下文下其内部 mContext 为空，会触发空指针。
        if (!forwardToActiveMediaSession(keyCode)) {
            UserMyLogUtils.logW("$TAG no active media session for key=$keyCode")
        }
    }

    private fun forwardToActiveMediaSession(keyCode: Int): Boolean {
        val manager = mediaSessionManager ?: return false
        val controllers = runCatching { manager.getActiveSessions(null) }.getOrElse {
            UserMyLogUtils.logW("$TAG getActiveSessions failed: ${it.message}")
            return false
        }
        val target = controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull {
            it.playbackState != null || it.metadata != null
        } ?: return false
        return runCatching {
            if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
                target.transportControls.skipToNext()
            } else {
                target.transportControls.skipToPrevious()
            }
            UserMyLogUtils.logI(TAG, "forward key=$keyCode to ${target.packageName}")
            true
        }.onFailure {
            UserMyLogUtils.logW("$TAG forward to media session failed: ${it.message}")
        }.getOrDefault(false)
    }

}
