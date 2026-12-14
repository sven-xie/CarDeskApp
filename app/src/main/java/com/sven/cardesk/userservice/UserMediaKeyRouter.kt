package com.sven.cardesk.userservice

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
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

        /**
         * MediaSession.FLAG_EXCLUSIVE_GLOBAL_PRIORITY（隐藏常量，1 << 16）。
         * 系统侧在 MediaSessionRecord.SessionStub.setFlags 中校验
         * MODIFY_PHONE_STATE 后把该会话设为全局优先媒体键会话。
         */
        const val FLAG_EXCLUSIVE_GLOBAL_PRIORITY = 1 shl 16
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
    private var globalPrioritySession: MediaSession? = null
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
        if (registered) {
            started = true
            UserMyLogUtils.logI(
                TAG,
                "registered uid=${Process.myUid()} mode=OnMediaKeyListener"
            )
            return true
        }
        // 缺少 SET_MEDIA_KEY_LISTENER 时（例如 Android 15+ 平台签名普通安装被
        // signature permission allowlist 拦截，改为 sharedUserId=android.uid.systemui
        // 复用 SystemUI 权限），回退到全局优先 MediaSession：
        // 需要 MODIFY_PHONE_STATE + MEDIA_CONTENT_CONTROL（同一共享 UID 拥有）。
        if (startGlobalPrioritySession()) {
            started = true
            return true
        }
        return false
    }

    /**
     * 通过全局优先 MediaSession 接管媒体键。
     *
     * <p>MediaSessionService 的派发顺序：先看 OnMediaKeyListener 单例监听；没有时
     * 再走全局优先会话 / 当前媒体按钮会话。没有 SET_MEDIA_KEY_LISTENER 但有
     * MODIFY_PHONE_STATE 时，设置 FLAG_EXCLUSIVE_GLOBAL_PRIORITY 后本会话会成为
     * 全局优先会话，媒体键直接派发到 [MediaSession.Callback.onMediaButtonEvent]，
     * 不再依赖单例监听，也不会被 Google 助手等已占用的监听者挡住。</p>
     */
    private fun startGlobalPrioritySession(): Boolean {
        val appContext = context ?: return false
        var session: MediaSession? = null
        return try {
            session = MediaSession(appContext, "MyCarDeskMediaKeys")
            session.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(
                        Intent.EXTRA_KEY_EVENT
                    ) ?: return false
                    return handleGlobalMediaKey(event)
                }
            }, handler)
            session.setFlags(FLAG_EXCLUSIVE_GLOBAL_PRIORITY)
            session.isActive = true
            globalPrioritySession = session
            UserMyLogUtils.logI(
                TAG,
                "registered uid=${Process.myUid()} mode=GlobalPriorityMediaSession"
            )
            true
        } catch (throwable: Throwable) {
            runCatching { session?.release() }
            globalPrioritySession = null
            val cause = throwable.cause ?: throwable
            UserMyLogUtils.logW(
                "$TAG global priority MediaSession failed uid=${Process.myUid()} " +
                        "${cause.javaClass.simpleName}: ${cause.message}"
            )
            false
        }
    }

    fun stop() {
        if (!started) {
            runCatching { callbackThread.quitSafely() }
            return
        }
        started = false
        tapDelegate.reset()
        globalPrioritySession?.let { session ->
            runCatching { session.isActive = false }
            runCatching { session.release() }
        }
        globalPrioritySession = null
        val listener = mediaKeyListener
        mediaKeyListener = null
        val manager = mediaSessionManager
        if (listener != null && manager != null) {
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

    /**
     * 全局优先 MediaSession 的媒体键处理。
     *
     * <p>NEXT / PREVIOUS 且对应功能开启时走单击 / 双击判定；其余媒体键（或功能
     * 关闭的 NEXT / PREVIOUS）转发给当前活跃音乐会话，避免全局优先会话把播放 /
     * 暂停等按键吞掉。</p>
     */
    private fun handleGlobalMediaKey(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val tapKey = keyCode == KeyEvent.KEYCODE_MEDIA_NEXT ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
        if (tapKey && isKeyEnabled(keyCode)) {
            val handled = tapDelegate.handle(event)
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                UserMyLogUtils.logI(
                    TAG,
                    "global media key code=$keyCode consumed=$handled"
                )
            }
            return handled
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (!forwardToActiveMediaSession(keyCode)) {
                UserMyLogUtils.logI(TAG, "global media key=$keyCode no active media session")
            }
        }
        return true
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
        val manager = mediaSessionManager ?: obtainMediaSessionManager() ?: return false
        val controllers = runCatching { manager.getActiveSessions(null) }.getOrElse {
            UserMyLogUtils.logW("$TAG getActiveSessions failed: ${it.message}")
            return false
        }
        val ownPackage = context?.packageName
        val candidates = controllers.filter { it.packageName != ownPackage }
        val target = candidates.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: candidates.firstOrNull {
            it.playbackState != null || it.metadata != null
        } ?: return false
        return runCatching {
            val controls = target.transportControls
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> controls.skipToNext()
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> controls.skipToPrevious()
                KeyEvent.KEYCODE_MEDIA_PLAY -> controls.play()
                KeyEvent.KEYCODE_MEDIA_PAUSE -> controls.pause()
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> {
                    if (target.playbackState?.state == PlaybackState.STATE_PLAYING) {
                        controls.pause()
                    } else {
                        controls.play()
                    }
                }

                KeyEvent.KEYCODE_MEDIA_STOP -> controls.stop()
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> controls.fastForward()
                KeyEvent.KEYCODE_MEDIA_REWIND -> controls.rewind()
                else -> {
                    UserMyLogUtils.logI(TAG, "unsupported forward key=$keyCode")
                    return@runCatching false
                }
            }
            UserMyLogUtils.logI(TAG, "forward key=$keyCode to ${target.packageName}")
            true
        }.onFailure {
            UserMyLogUtils.logW("$TAG forward to media session failed: ${it.message}")
        }.getOrDefault(false)
    }

}
