package com.sven.cardesk.voice

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.ui.MainActivity

/**
 * 语音助手前台服务。
 *
 * 唤醒与识别拆分：
 * - 唤醒：本地 sherpa-ncnn 离线模型持续监听“你好小伴”，不依赖系统
 *   SpeechRecognizer，也不联网；
 * - 识别：唤醒后使用华为在线 ASR（HMS ML Kit）识别用户指令，
 *   华为不可用时自动降级系统识别；
 * - 展示：全局灵动岛悬浮窗显示“我在”、实时识别内容和提示。
 *
 * 状态机：
 * `IDLE -> WAKE（本地唤醒监听）-> WAKING（TTS 我在）
 *  -> COMMAND（华为在线 ASR）-> RESULT（悬浮窗展示）-> IDLE`
 */
class VoiceAssistantService : Service() {

    private enum class State {
        IDLE,
        WAKE,
        WAKING,
        COMMAND,
        RESULT
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var preferences: DesktopPreferences
    private lateinit var commandEngine: VoiceAsrRouter
    private lateinit var tts: VoiceAssistantTts
    private lateinit var island: VoiceAssistantIsland

    private var state = State.IDLE
    private var suspendedByExternalMic = false
    private var wakeErrorShown = false

    private var startRunnable: Runnable? = null
    private var commandWatchdog: Runnable? = null
    private var resultRunnable: Runnable? = null

    private val micBusyListener: (Boolean) -> Unit = { busy ->
        mainHandler.post { onExternalMicChanged(busy) }
    }

    private val commandSessionConfig = VoiceAsrConfig(
        startMuteMs = VoiceAssistantConfig.COMMAND_START_MUTE_MS,
        endMuteMs = VoiceAssistantConfig.COMMAND_END_MUTE_MS,
        punctuation = true
    )

    override fun onCreate() {
        super.onCreate()
        preferences = DesktopPreferences(this)
        commandEngine = VoiceAsrRouter(this)
        tts = VoiceAssistantTts(this)
        island = VoiceAssistantIsland(this)
        VoiceAssistantBus.addMicBusyListener(micBusyListener)
        tts.init()
        startForegroundCompat()
        if (!preferences.voiceAssistantEnabled || !hasMicPermission(this)) {
            AppLog.w("VoiceAssistantService 启动条件不满足（未启用或缺少麦克风权限）")
            stopSelf()
            return
        }
        if (!canListen()) {
            // 麦克风正被接单助手占用：保持服务存活，等待 VoiceAssistantBus 通知后恢复。
            suspendedByExternalMic = true
            AppLog.i("VoiceAssistantService 麦克风被占用，等待释放后开始本地唤醒")
            return
        }
        AppLog.i("VoiceAssistantService 启动，开始本地唤醒监听")
        scheduleWake(START_DELAY_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELOAD) {
            reloadVoiceAssistantConfig()
            return START_STICKY
        }
        if (!preferences.voiceAssistantEnabled || !hasMicPermission(this)) {
            AppLog.w("VoiceAssistantService 未启用或缺少麦克风权限，停止服务")
            stopSelf()
            return START_NOT_STICKY
        }
        if (state == State.IDLE) {
            scheduleWake(VoiceAssistantConfig.RESTART_DELAY_MS)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 设置页修改唤醒词 / 灵敏度后热重启唤醒会话。
     * 模型是进程级单例，不做重建，避免 ncnn 二次加载崩溃。
     */
    private fun reloadVoiceAssistantConfig() {
        AppLog.i(
            "VoiceAssistantService 重新加载配置 wakeWord=${preferences.voiceAssistantWakeWord} " +
                    "sensitivity=${preferences.voiceAssistantWakeSensitivity}"
        )
        if (!preferences.voiceAssistantEnabled || !hasMicPermission(this)) {
            stopSelf()
            return
        }
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        startRunnable = null
        LocalWakeWordEngine.release()
        commandEngine.stop()
        tts.stop()
        island.hide()
        cancelCommandWatchdog()
        state = State.IDLE
        updateNotification()
        scheduleWake(VoiceAssistantConfig.RESTART_DELAY_MS)
    }

    override fun onDestroy() {
        AppLog.i("VoiceAssistantService 销毁")
        VoiceAssistantBus.removeMicBusyListener(micBusyListener)
        mainHandler.removeCallbacksAndMessages(null)
        LocalWakeWordEngine.release()
        commandEngine.release()
        tts.shutdown()
        island.release()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 本地唤醒

    private fun scheduleWake(delayMs: Long) {
        if (!canListen() || state != State.IDLE) return
        state = State.WAKE
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            startRunnable = null
            if (state != State.WAKE) return@Runnable
            if (!canListen()) {
                state = State.IDLE
                return@Runnable
            }
            island.hide()
            LocalWakeWordEngine.start(
                context = this,
                listener = wakeListener,
                wakeWord = preferences.voiceAssistantWakeWord,
                sensitivity = preferences.voiceAssistantWakeSensitivity
            )
        }
        startRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private val wakeListener = object : SherpaWakeWordEngine.Listener {
        override fun onWakeWord(tail: String) {
            if (state != State.WAKE) return
            wakeErrorShown = false
            triggerWake(tail)
        }

        override fun onError(message: String) {
            if (state != State.WAKE) return
            handleWakeEngineError(message)
        }
    }

    private fun handleWakeEngineError(message: String) {
        AppLog.w("VoiceAssistantService 本地唤醒引擎异常：$message")
        LocalWakeWordEngine.stop()
        state = State.IDLE
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        if (!wakeErrorShown) {
            wakeErrorShown = true
            island.showError(message)
            mainHandler.postDelayed({ island.hide() }, WAKE_ERROR_HOLD_MS)
        }
        val retry = Runnable {
            startRunnable = null
            if (state == State.IDLE) scheduleWake(0L)
        }
        startRunnable = retry
        mainHandler.postDelayed(retry, VoiceAssistantConfig.LOCAL_WAKE_RETRY_MS)
    }

    private fun triggerWake(tail: String) {
        if (state != State.WAKE) return
        state = State.WAKING
        AppLog.i("VoiceAssistantService 唤醒命中，附带指令长度=${tail.length}")
        LocalWakeWordEngine.stop()
        island.showReplying()
        if (!preferences.voiceAssistantTtsReply) {
            mainHandler.postDelayed({ startCommand(tail) }, TTS_SKIP_DELAY_MS)
            return
        }
        tts.speak(VoiceAssistantConfig.TTS_WAKE_REPLY) { startCommand(tail) }
    }

    // ---------------------------------------------------------------- 在线指令识别

    private fun startCommand(tail: String) {
        if (state != State.WAKING) return
        if (tail.trim().length >= MIN_LOCAL_TAIL_LENGTH) {
            // 本地唤醒模型已经带出了唤醒词后面的内容，直接作为结果显示。
            showCommandOutcome(tail)
            return
        }
        state = State.COMMAND
        island.showListening()
        commandEngine.start(commandSessionConfig, commandListener)
        scheduleCommandWatchdog()
    }

    private fun scheduleCommandWatchdog() {
        cancelCommandWatchdog()
        val runnable = Runnable {
            commandWatchdog = null
            if (state != State.COMMAND) return@Runnable
            AppLog.i("VoiceAssistantService 指令识别超时")
            commandEngine.stop()
            showCommandOutcome(null)
        }
        commandWatchdog = runnable
        mainHandler.postDelayed(runnable, VoiceAssistantConfig.COMMAND_WATCHDOG_MS)
    }

    private fun cancelCommandWatchdog() {
        commandWatchdog?.let { mainHandler.removeCallbacks(it) }
        commandWatchdog = null
    }

    private val commandListener = object : VoiceAsrListener {
        override fun onListening() = Unit

        override fun onSpeechStart() = Unit

        override fun onPartial(text: String) {
            if (state != State.COMMAND) return
            island.showPartial(text)
        }

        override fun onResult(text: String) {
            if (state != State.COMMAND) return
            showCommandOutcome(text)
        }

        override fun onError(code: Int, message: String) {
            if (state != State.COMMAND) return
            AppLog.w("VoiceAssistantService 指令识别失败 code=$code message=$message")
            if (code == VoiceAsrErrors.ERROR_NO_UNDERSTAND) {
                showCommandOutcome(null)
            } else {
                cancelCommandWatchdog()
                state = State.RESULT
                island.showError(describeError(code, message))
                scheduleResultDismiss()
            }
        }

        override fun onState(state: Int) {
            if (this@VoiceAssistantService.state != State.COMMAND) return
            if (state == VoiceAsrStates.STATE_NO_SOUND_TIMES_EXCEED) {
                showCommandOutcome(null)
            }
        }
    }

    private fun showCommandOutcome(text: String?) {
        cancelCommandWatchdog()
        state = State.RESULT
        if (text.isNullOrBlank()) {
            island.showNoSpeech()
        } else {
            island.showResult(text.trim())
        }
        scheduleResultDismiss()
    }

    private fun scheduleResultDismiss() {
        resultRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            resultRunnable = null
            if (state != State.RESULT) return@Runnable
            island.hide()
            state = State.IDLE
            scheduleWake(VoiceAssistantConfig.RESTART_DELAY_MS)
        }
        resultRunnable = runnable
        mainHandler.postDelayed(runnable, VoiceAssistantConfig.RESULT_HOLD_MS)
    }

    // ---------------------------------------------------------------- 外部麦克风协调

    private fun onExternalMicChanged(busy: Boolean) {
        if (busy) {
            suspendedByExternalMic = true
            when (state) {
                State.WAKE, State.WAKING, State.COMMAND -> {
                    AppLog.i("VoiceAssistantService 接单助手占用麦克风，暂停语音助手")
                    startRunnable?.let { mainHandler.removeCallbacks(it) }
                    startRunnable = null
                    LocalWakeWordEngine.stop()
                    commandEngine.stop()
                    cancelCommandWatchdog()
                    island.hide()
                    state = State.IDLE
                }

                else -> Unit
            }
        } else {
            if (!suspendedByExternalMic) return
            suspendedByExternalMic = false
            AppLog.i("VoiceAssistantService 麦克风已释放，恢复本地唤醒")
            if (state == State.IDLE) {
                scheduleWake(EXTERNAL_MIC_RESUME_DELAY_MS)
            }
        }
    }

    // ---------------------------------------------------------------- 辅助

    private fun canListen(): Boolean =
        preferences.voiceAssistantEnabled &&
                hasMicPermission(this) &&
                !VoiceAssistantBus.externalMicBusy

    private fun describeError(code: Int, message: String): String = when (code) {
        VoiceAsrErrors.ERROR_CONFIG -> message.ifBlank {
            getString(R.string.voice_assistant_error_config)
        }

        VoiceAsrErrors.ERROR_NO_NETWORK -> getString(R.string.voice_assistant_error_network)
        VoiceAsrErrors.ERROR_SERVICE_UNAVAILABLE -> getString(R.string.voice_assistant_error_service)
        VoiceAsrErrors.ERROR_INVALID_TOKEN -> getString(R.string.voice_assistant_error_token)
        else -> message.ifBlank { getString(R.string.voice_assistant_error_unknown) }
    }

    // ---------------------------------------------------------------- 前台通知

    private fun startForegroundCompat() {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_voice_assistant)
            .setContentTitle(getString(R.string.voice_assistant_notification_title))
            .setContentText(
                getString(
                    R.string.voice_assistant_notification_text,
                    preferences.voiceAssistantWakeWord
                )
            )
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(mainActivityIntent())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.voice_assistant_notification_channel),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = getString(
                R.string.voice_assistant_notification_text,
                preferences.voiceAssistantWakeWord
            )
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_voice_assistant)
            .setContentTitle(getString(R.string.voice_assistant_notification_title))
            .setContentText(
                getString(
                    R.string.voice_assistant_notification_text,
                    preferences.voiceAssistantWakeWord
                )
            )
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(mainActivityIntent())
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun mainActivityIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val CHANNEL_ID = "voice_assistant"
        private const val NOTIFICATION_ID = 2001
        private const val START_DELAY_MS = 600L
        private const val TTS_SKIP_DELAY_MS = 200L
        private const val EXTERNAL_MIC_RESUME_DELAY_MS = 800L
        private const val WAKE_ERROR_HOLD_MS = 3_500L
        private const val MIN_LOCAL_TAIL_LENGTH = 2
        private const val ACTION_RELOAD = "com.sven.cardesk.voice.RELOAD_CONFIG"

        /** 在权限和开关允许时启动语音助手服务。 */
        fun start(context: Context) {
            if (!hasMicPermission(context)) {
                AppLog.w("VoiceAssistantService 缺少麦克风权限，暂不启动")
                return
            }
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VoiceAssistantService::class.java)
                )
            }.onFailure {
                AppLog.w("VoiceAssistantService 启动失败：${it.message}")
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, VoiceAssistantService::class.java)) }
        }

        /** 唤醒词 / 灵敏度修改后通知服务热重启唤醒引擎。 */
        fun reload(context: Context) {
            val prefs = DesktopPreferences(context)
            if (!prefs.voiceAssistantEnabled || !hasMicPermission(context)) return
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VoiceAssistantService::class.java).setAction(ACTION_RELOAD)
                )
            }.onFailure {
                AppLog.w("VoiceAssistantService 重载配置失败：${it.message}")
            }
        }

        fun hasMicPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
    }
}
