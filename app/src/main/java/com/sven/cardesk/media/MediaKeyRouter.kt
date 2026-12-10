package com.sven.cardesk.media

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.userservice.UserServiceClient
import com.sven.cardesk.utils.Utils
import com.sven.cardesk.voice.VoiceAssistantService

/**
 * 方向盘上下一曲按键控制器。
 *
 * 媒体键监听统一由运行在 MySuperServer（root / shell）中的
 * [com.sven.cardesk.userservice.UserMediaKeyRouter] 注册，APP 进程不再调用
 * `MediaSessionManager#setOnMediaKeyListener`。
 *
 * 本类只负责：
 * - 启动 / 停止 UserService 媒体键监听；
 * - 把语音助手 / 接单助手开关同步给 UserService；
 * - 接收 UserService 判定的双击动作并执行。
 */
object MediaKeyRouter {

    private const val TAG = "MediaKeyRouter"

    /** UserService -> APP 的双击动作类型。 */
    const val REMOTE_ACTION_VOICE_WAKE = "voice_wake"
    const val REMOTE_ACTION_CONFIRM_ORDER = "confirm_order"

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var started = false

    /** 用于取消“绑定 UserService 期间被 stop”的竞态。 */
    private var routingGeneration = 0

    private var appContext: Context? = null
    private var preferences: DesktopPreferences? = null

    /** 权限通过后由 MainActivity 启动；重复调用安全。 */
    fun start(context: Context) {
        if (started) {
            // 设置页可能刚修改过语音助手 / 接单助手开关，重新同步给 UserService。
            refreshUserServiceFeatures()
            return
        }
        started = true
        appContext = context.applicationContext
        preferences = DesktopPreferences(context.applicationContext)
        AppLog.logI("$TAG 启动，统一由 UserService(root/shell) 注册全局媒体键监听")
        enableUserServiceRouting()
    }

    fun stop() {
        if (!started) return
        started = false
        routingGeneration++
        disableUserServiceRouting()
        AppLog.logI("$TAG 停止")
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

    private fun enableUserServiceRouting() {
        val context = appContext ?: return
        val currentGeneration = ++routingGeneration
        Thread({
            val service = UserServiceClient.bind(context)
            if (service == null) {
                AppLog.logW("$TAG UserService 不可用，媒体键监听未启用")
                resetAfterFailure(currentGeneration)
                return@Thread
            }
            if (currentGeneration != routingGeneration || !started) {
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
                resetAfterFailure(currentGeneration)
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

    private fun resetAfterFailure(generation: Int) {
        if (generation == routingGeneration) {
            started = false
        }
    }
}
