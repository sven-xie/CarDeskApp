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
import org.json.JSONObject

/**
 * 方向盘上下一曲按键控制器。
 *
 * 媒体键监听统一由运行在 MySuperServer（root / shell）中的
 * [com.sven.cardesk.userservice.UserMediaKeyRouter] 注册，APP 进程不再调用
 * `MediaSessionManager#setOnMediaKeyListener`。
 *
 * 本类只负责：
 * - 通过 [syncUserServiceConfig] 启动 / 停止 UserService 媒体键监听；
 * - 通过同一个方法同步语音助手 / 接单助手等参数；
 * - 接收 UserService 判定的双击动作并执行。
 */
object MediaKeyRouter {

    private const val TAG = "MediaKeyRouter"

    /** UserService -> APP 的双击动作类型。 */
    const val REMOTE_ACTION_VOICE_WAKE = "voice_wake"
    const val REMOTE_ACTION_CONFIRM_ORDER = "confirm_order"

    /** APP -> UserService 统一参数 JSON 的字段名。 */
    private const val CONFIG_MEDIA_KEY_ROUTING = "mediaKeyRoutingEnabled"
    private const val CONFIG_VOICE_ASSISTANT = "voiceAssistantEnabled"
    private const val CONFIG_ORDER_ASSISTANT = "orderAssistantEnabled"

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var started = false

    /** 用于取消“绑定 UserService 期间被 stop / 参数再次变化”的旧结果。 */
    private var configGeneration = 0

    private var appContext: Context? = null
    private var preferences: DesktopPreferences? = null

    /** 权限通过后由 MainActivity 启动；重复调用安全。 */
    fun start(context: Context) {
        appContext = context.applicationContext
        preferences = DesktopPreferences(context.applicationContext)
        if (!started) {
            started = true
            AppLog.logI("$TAG 启动，统一由 UserService(root/shell) 注册全局媒体键监听")
        } else {
            // 设置页可能刚修改过语音助手 / 接单助手开关。
            AppLog.logI("$TAG 同步最新配置到 UserService")
        }
        syncUserServiceConfig(enable = true)
    }

    /**
     * APP 侧参数变化时调用，复用 [start] 的统一同步逻辑。
     *
     * 以后新增需要同步给 UserService 的参数时，也统一调用本方法。
     */
    fun syncConfig(context: Context) {
        start(context)
    }

    /** 当前是否已连接蓝牙车机 / 方向盘（APP 启动引导与媒体键判断共用）。 */
    fun isBluetoothConnected(context: Context): Boolean =
        BluetoothConnectionChecker.isConnected(context)

    fun stop() {
        if (!started) return
        started = false
        syncUserServiceConfig(enable = false)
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

    /**
     * APP -> UserService 的唯一参数同步入口。
     *
     * 以后新增需要同步给 UserService 的参数时，只需要扩展 [buildConfigJson]，
     * 所有调用方继续复用本方法，不再新增 AIDL 接口。
     */
    private fun syncUserServiceConfig(enable: Boolean) {
        val context = appContext ?: return
        val currentGeneration = ++configGeneration
        Thread({
            val service = UserServiceClient.get()
                ?: if (enable) UserServiceClient.bind(context) else null
            if (currentGeneration != configGeneration || started != enable) {
                return@Thread
            }
            if (service == null) {
                if (enable) {
                    AppLog.logW("$TAG UserService 不可用，媒体键监听未启用")
                    resetAfterFailure(currentGeneration)
                }
                return@Thread
            }
            val json = buildConfigJson(enable)
            val applied = runCatching { service.updateAppConfig(json) }
                .onFailure {
                    AppLog.logW("$TAG 同步 UserService 参数失败：${it.message}")
                }
                .getOrDefault(false)
            if (enable) {
                if (applied) {
                    AppLog.logI("$TAG 已同步 UserService 媒体键配置：$json")
                } else {
                    AppLog.logW("$TAG UserService 未应用媒体键配置：$json")
                    resetAfterFailure(currentGeneration)
                }
            }
        }, "MediaKeyRouterConfig").apply {
            isDaemon = true
            start()
        }
    }

    /** 统一参数 JSON；后续新增同步参数直接在这里追加字段。 */
    private fun buildConfigJson(enable: Boolean): String = JSONObject().apply {
        put(CONFIG_MEDIA_KEY_ROUTING, enable)
        put(CONFIG_VOICE_ASSISTANT, preferences?.voiceAssistantEnabled == true)
        put(CONFIG_ORDER_ASSISTANT, OrderAssistantEngine.isAssistantEnabled())
    }.toString()

    private fun resetAfterFailure(generation: Int) {
        if (generation == configGeneration) {
            started = false
        }
    }
}
