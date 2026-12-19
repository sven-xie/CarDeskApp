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
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.asr.VoiceAsrConfig
import com.k2fsa.sherpa.asr.VoiceAsrErrors
import com.k2fsa.sherpa.asr.VoiceAsrListener
import com.k2fsa.sherpa.asr.VoiceAsrStates
import com.k2fsa.sherpa.kws.SherpaKwsEngine
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.R
import com.sven.cardesk.ai.AiTalkRepository
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.text.TraditionalChineseConverter
import com.sven.cardesk.core.transport.TransportArrivalDialog
import com.sven.cardesk.core.transport.TransportArrivalRepository
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.orderassistant.MyMediaTTSHelper
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.ui.MainActivity
import com.sven.cardesk.voice.tts.SystemTtsSupport
import com.sven.cardesk.voice.tts.TtsPackagePrompter
import com.sven.cardesk.voice.tts.TtsPackageRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 语音助手前台服务。
 *
 * 唤醒与识别拆分：
 * - 唤醒：本地 KWS 离线模型持续监听唤醒词，不依赖系统 SpeechRecognizer，也不联网；
 * - 识别：唤醒后优先使用华为在线 ASR（HMS ML Kit），网络异常时降级
 *   sherpa 本地流式识别；
 * - 对话：识别文本调用服务端 /car/getAiTalk（混元 OpenAI 兼容接口）；
 * - 展示：全局灵动岛悬浮窗显示思考状态、AI 回答，并通过 TTS 播报。
 *
 * 状态机：
 * `IDLE -> WAKE（本地唤醒监听）-> WAKING（TTS 我在）
 *  -> COMMAND（华为在线 ASR）-> THINKING（调用 AI）
 *  -> RESULT（展示回答 + TTS 播报）-> IDLE`
 */
class VoiceAssistantService : Service() {

    private enum class State {
        IDLE,
        WAKE,
        WAKING,
        COMMAND,
        THINKING,
        RESULT
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var preferences: DesktopPreferences
    private lateinit var commandEngine: VoiceAsrRouter
    private lateinit var tts: VoiceAssistantTts
    private lateinit var island: VoiceAssistantIsland
    private lateinit var audioFocus: VoiceAudioFocus
    private lateinit var quickCommands: VoiceQuickCommandManager

    private var state = State.IDLE
    private var suspendedByExternalMic = false
    private var wakeErrorShown = false

    private var startRunnable: Runnable? = null
    private var commandWatchdog: Runnable? = null
    private var resultRunnable: Runnable? = null
    private var aiJob: Job? = null

    /** 思考 / 播报期间用于打断的 KWS 是否已启动。 */
    private var interruptWakeRunning = false
    private var interruptWakeRunnable: Runnable? = null

    /** 打断唤醒启动失败次数，用于递增重试间隔，避免和 ASR 抢麦克风时死循环。 */
    private var interruptWakeFailures = 0

    /** 识别期间被静音的本机音频流及原始音量，识别结束后恢复。 */
    private var mutedStreamVolumes: MutableMap<Int, Int>? = null

    /** 识别期间持续检查本机音频，防止播报 / 媒体在识别中途响起。 */
    private var commandAudioGuard: Runnable? = null

    /** 最近一次语音助手自己播报的文本，用于过滤 TTS 回声。 */
    private var lastSpokenText: String? = null
    private var lastSpokenAt = 0L

    /** “我在”播报卡住时的兜底，避免服务一直停在 WAKING。 */
    private var wakeTtsWatchdog: Runnable? = null

    /** 接单助手识别到手机尾号页后直接开启的连续识别，不经过唤醒词。 */
    private var phoneTailCommandMode = false

    /** 尾号页连续识别截止时间（elapsedRealtime）；到点仍未拿到四位数字就结束。 */
    private var phoneTailDeadlineAt = 0L

    private fun resetPhoneTailMode() {
        phoneTailCommandMode = false
        phoneTailDeadlineAt = 0L
    }

    /** 设备没有可用 TTS 引擎时只提示一次。 */
    private var ttsMissingNotified = false
    private var ttsPackageToastNotified = false

    private val micBusyListener: (Boolean) -> Unit = { busy ->
        mainHandler.post { onExternalMicChanged(busy) }
    }

    private val commandSessionConfig = VoiceAsrConfig(
        startMuteMs = VoiceAssistantConfig.COMMAND_START_MUTE_MS,
        endMuteMs = VoiceAssistantConfig.COMMAND_END_MUTE_MS,
        punctuation = true
    )

    /** 手机尾号页自动触发时等待更久，给司机留出安全停车、看手机的时间。 */
    private val phoneTailSessionConfig = VoiceAsrConfig(
        startMuteMs = VoiceAssistantConfig.PHONE_TAIL_START_MUTE_MS,
        endMuteMs = VoiceAssistantConfig.COMMAND_END_MUTE_MS,
        punctuation = true
    )

    override fun onCreate() {
        super.onCreate()
        preferences = DesktopPreferences(this)
        commandEngine = VoiceAsrRouter(this)
        tts = VoiceAssistantTts(this)
        island = VoiceAssistantIsland(this) { cancelCurrentRound() }
        audioFocus = VoiceAudioFocus(this)
        quickCommands = VoiceQuickCommandManager(this, serviceScope)
        VoiceAssistantBus.addMicBusyListener(micBusyListener)
        tts.init()
        startForegroundCompat()
        if (!preferences.voiceAssistantEnabled || !hasMicPermission(this)) {
            AppLog.logW("VoiceAssistantService 启动条件不满足（未启用或缺少麦克风权限）")
            stopSelf()
            return
        }
        if (!canListen()) {
            // 麦克风正被接单助手占用：保持服务存活，等待 VoiceAssistantBus 通知后恢复。
            suspendedByExternalMic = true
            AppLog.logI("VoiceAssistantService 麦克风被占用，等待释放后开始本地唤醒")
            return
        }
        AppLog.logI("VoiceAssistantService 启动，开始本地唤醒监听")
        // 提前预热在线识别器与本地兜底模型，唤醒后开麦不用再等待初始化和模型加载。
        commandEngine.prewarm()
        scheduleWake(START_DELAY_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELOAD) {
            reloadVoiceAssistantConfig()
            return START_STICKY
        }
        if (intent?.action == ACTION_TTS_CHANGED) {
            // 语音包下载 / 删除后只重建 TTS，不打断唤醒监听。
            tts.init()
            return START_STICKY
        }
        if (intent?.action == ACTION_PHONE_TAIL) {
            startPhoneTailCommand()
            return START_STICKY
        }
        if (intent?.action == ACTION_MEDIA_KEY_WAKE) {
            startMediaKeyWakeCommand()
            return START_STICKY
        }
        if (intent?.action == ACTION_DEBUG_ASR) {
            debugStartCommand()
            return START_STICKY
        }
        if (intent?.action == ACTION_DEBUG_STOP) {
            if (state == State.COMMAND || state == State.WAKING) {
                cancelCurrentRound()
            }
            return START_STICKY
        }
        if (!preferences.voiceAssistantEnabled || !hasMicPermission(this)) {
            AppLog.logW("VoiceAssistantService 未启用或缺少麦克风权限，停止服务")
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
        AppLog.logI(
            "VoiceAssistantService 重新加载配置 wakeWord=${preferences.voiceAssistantWakeWord} " +
                    "sensitivity=${preferences.voiceAssistantWakeSensitivity}"
        )
        if (!preferences.voiceAssistantEnabled || !hasMicPermission(this)) {
            stopSelf()
            return
        }
        resetPhoneTailMode()
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        startRunnable = null
        aiJob?.cancel()
        aiJob = null
        audioFocus.abandon()
        cancelWakeTtsWatchdog()
        stopInterruptWake()
        SherpaKwsEngine.release()
        commandEngine.stop()
        tts.stop()
        // 语音包可能刚下载 / 被删除，重新按当前目录初始化离线 TTS。
        tts.init()
        island.hide()
        cancelCommandWatchdog()
        cancelCommandAudioGuard()
        restoreLocalAudioAfterAsr()
        state = State.IDLE
        updateNotification()
        scheduleWake(VoiceAssistantConfig.RESTART_DELAY_MS)
    }

    override fun onDestroy() {
        AppLog.logI("VoiceAssistantService 销毁")
        resetPhoneTailMode()
        VoiceAssistantBus.removeMicBusyListener(micBusyListener)
        mainHandler.removeCallbacksAndMessages(null)
        aiJob?.cancel()
        serviceScope.cancel()
        audioFocus.abandon()
        interruptWakeRunning = false
        restoreLocalAudioAfterAsr()
        SherpaKwsEngine.release()
        commandEngine.release()
        tts.shutdown()
        island.release()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 本地唤醒

    private fun scheduleWake(delayMs: Long) {
        if (state != State.IDLE) return
        if (!canListen()) {
            // 通话 / VoIP 期间暂停唤醒，挂断后自动恢复。
            if (isPhoneCallActive() && preferences.voiceAssistantEnabled &&
                hasMicPermission(this) && !VoiceAssistantBus.externalMicBusy
            ) {
                startRunnable?.let { mainHandler.removeCallbacks(it) }
                val retry = Runnable {
                    startRunnable = null
                    if (state == State.IDLE) scheduleWake(0L)
                }
                startRunnable = retry
                mainHandler.postDelayed(retry, PHONE_CALL_RECHECK_MS)
            }
            return
        }
        state = State.WAKE
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            startRunnable = null
            if (state != State.WAKE) return@Runnable
            if (!canListen()) {
                state = State.IDLE
                if (isPhoneCallActive()) scheduleWake(PHONE_CALL_RECHECK_MS)
                return@Runnable
            }
            island.hide()
            SherpaKwsEngine.start(
                context = this,
                listener = wakeListener,
                wakeWord = preferences.voiceAssistantWakeWord,
                sensitivity = preferences.voiceAssistantWakeSensitivity
            )
        }
        startRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private val wakeListener = object : SherpaKwsEngine.Listener {
        override fun onWakeWord() {
            wakeErrorShown = false
            when (state) {
                State.WAKE -> triggerWake()
                // 思考 / 播报期间再次说唤醒词：废弃当前轮次，直接开启新一轮。
                State.THINKING, State.RESULT -> interruptAndRestart()
                // 结果收起与唤醒命中恰好同时发生时，KWS 回调可能晚于状态切到 IDLE；
                // 此时不能丢弃这次唤醒，按新一轮唤醒处理。
                State.IDLE -> {
                    state = State.WAKE
                    triggerWake()
                }

                else -> Unit
            }
        }

        override fun onError(message: String) {
            if (state == State.WAKE) {
                handleWakeEngineError(message)
                return
            }
            if (state == State.THINKING || state == State.RESULT) {
                interruptWakeRunning = false
                interruptWakeFailures = (interruptWakeFailures + 1).coerceAtMost(5)
                AppLog.logW(
                    "VoiceAssistantService 打断唤醒引擎异常：$message，" +
                            "第 ${interruptWakeFailures} 次重试"
                )
                // ASR 刚结束时麦克风可能还没完全释放，任何启动失败都快速重试，
                // 不再只处理“麦克风”错误，保证识别结束后能立刻再次唤醒。
                scheduleInterruptWake(INTERRUPT_WAKE_RETRY_MS * interruptWakeFailures)
            }
        }
    }

    private fun handleWakeEngineError(message: String) {
        AppLog.logW("VoiceAssistantService 本地唤醒引擎异常：$message")
        SherpaKwsEngine.stop()
        state = State.IDLE
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        val micBusy = message.contains("麦克风")
        // 麦克风被 ASR / 接单助手短暂占用属于正常切换，不向用户弹错误，只快速重试。
        if (!micBusy && !wakeErrorShown) {
            wakeErrorShown = true
            island.showError(message)
            mainHandler.postDelayed({ island.hide() }, WAKE_ERROR_HOLD_MS)
        }
        // 麦克风短暂被 ASR / 接单助手占用时快速重试；模型初始化等硬错误才使用长间隔。
        val retryDelay = if (micBusy) {
            EXTERNAL_MIC_RESUME_DELAY_MS
        } else {
            VoiceAssistantConfig.LOCAL_WAKE_RETRY_MS
        }
        val retry = Runnable {
            startRunnable = null
            if (state == State.IDLE) scheduleWake(0L)
        }
        startRunnable = retry
        mainHandler.postDelayed(retry, retryDelay)
    }

    private fun triggerWake() {
        if (state != State.WAKE) return
        state = State.WAKING
        AppLog.logI("VoiceAssistantService 唤醒命中")
        // 先暂停视频 / 音乐，再播报“我在”；播报结束后立即开麦。
        audioFocus.request()
        SherpaKwsEngine.stop()
        stopInterruptWake()
        island.showReplying()
        // “我在”播放期间预热识别器，播完立即开麦时不再花时间创建识别器。
        commandEngine.prewarm()
        rememberSpoken(VoiceAssistantConfig.TTS_WAKE_REPLY)
        // “我在”直接播放 xiao_ban_echo.mp3；必须等播完再开麦，
        // 否则平板自己的播报会被 ASR 识别成指令。
        startWakeTtsWatchdog()
        startCommand()
        tts.speakWake {
            cancelWakeTtsWatchdog()
            // 必须等“我在”真正播放完再开麦，否则尾音会被 ASR 当成指令；
            // 5s watchdog 负责 TTS 异常时兜底开麦。
//            if (state == State.WAKING) {
//                mainHandler.postDelayed({
//                    if (state == State.WAKING) startCommand()
//                }, WAKE_TTS_TAIL_MS)
//            }
        }
    }

    /**
     * 方向盘连续“下一曲”触发：不经过唤醒词，直接开始一轮语音识别。
     *
     * 与正常唤醒保持一致：先播报“我在”，播报结束后立即开麦；
     * 思考 / 播报中再次触发则废弃当前轮次并开启新一轮。
     */
    private fun startMediaKeyWakeCommand() {
        if (!preferences.voiceAssistantEnabled || !hasMicPermission(this)) {
            AppLog.logW("VoiceAssistantService 方向盘语音识别跳过：未启用或缺少麦克风权限")
            return
        }
        if (!canListen()) {
            AppLog.logW("VoiceAssistantService 方向盘语音识别跳过：麦克风忙或通话中")
            return
        }
        when (state) {
            State.WAKE -> triggerWake()

            State.IDLE -> {
                // 服务刚启动或唤醒引擎重试期间，收到方向盘按键也直接进入识别。
                state = State.WAKE
                triggerWake()
            }

            State.THINKING, State.RESULT -> interruptAndRestart()

            State.WAKING, State.COMMAND ->
                AppLog.logI("VoiceAssistantService 方向盘语音识别：当前已在进行中")
        }
    }

    /**
     * 仅 debug：由广播直接开一轮指令识别（不说话也能用外部音源复现）。
     */
    private fun debugStartCommand() {
        if (!BuildConfig.DEBUG) return
        AppLog.logI("VoiceAssistantService 调试：直接开始指令识别")
        if (state == State.WAKING || state == State.COMMAND) {
            AppLog.logI("VoiceAssistantService 调试：当前已在识别中，忽略")
            return
        }
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        startRunnable = null
        aiJob?.cancel()
        aiJob = null
        commandEngine.stop()
        cancelCommandWatchdog()
        cancelCommandAudioGuard()
        restoreLocalAudioAfterAsr()
        resultRunnable?.let { mainHandler.removeCallbacks(it) }
        resultRunnable = null
        tts.stop()
        cancelWakeTtsWatchdog()
        stopInterruptWake()
        SherpaKwsEngine.stop()
        resetPhoneTailMode()
        state = State.WAKING
        startCommand()
    }

    /**
     * 接单助手识别到手机尾号输入页后直接开始一次指令识别。
     *
     * 与正常唤醒的区别：
     * - 不播放“我在”，改为提示司机报出尾号；
     * - 识别结果不进入快捷指令 / 大模型，直接交给接单助手点击数字键盘输入尾号；
     * - 结束后照常恢复本地唤醒。
     */
    private fun startPhoneTailCommand() {
        if (!preferences.voiceAssistantEnabled || !hasMicPermission(this)) return
        if (!canListen()) return
        if (state == State.WAKING || state == State.COMMAND) return
        AppLog.logI("VoiceAssistantService 接单助手请求手机尾号识别")
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        startRunnable = null
        aiJob?.cancel()
        aiJob = null
        commandEngine.stop()
        cancelCommandWatchdog()
        cancelCommandAudioGuard()
        restoreLocalAudioAfterAsr()
        resultRunnable?.let { mainHandler.removeCallbacks(it) }
        resultRunnable = null
        tts.stop()
        cancelWakeTtsWatchdog()
        stopInterruptWake()
        SherpaKwsEngine.stop()
        island.showReplying()
        audioFocus.request()
        commandEngine.prewarm()
        phoneTailCommandMode = true
        phoneTailDeadlineAt = SystemClock.elapsedRealtime() +
                VoiceAssistantConfig.PHONE_TAIL_TOTAL_TIMEOUT_MS
        state = State.WAKING
        val prompt = VOICE_TAIL_PROMPT
        rememberSpoken(prompt)
        startWakeTtsWatchdog()
        tts.speak(prompt) {
            cancelWakeTtsWatchdog()
            if (state == State.WAKING && phoneTailCommandMode) {
                mainHandler.postDelayed({
                    if (state == State.WAKING && phoneTailCommandMode) {
                        startCommand()
                    }
                }, WAKE_TTS_TAIL_MS)
            }
        }
    }

    // ---------------------------------------------------------------- 在线指令识别

    private fun startCommand() {
        if (state != State.WAKING) return
        // 通话 / VoIP 开始后不再启动识别，避免把通话内容当成指令。
        if (isPhoneCallActive()) {
            AppLog.logW("VoiceAssistantService 通话中，取消本轮识别")
            audioFocus.abandon()
            island.hide()
            state = State.IDLE
            scheduleWake(0L)
            return
        }
        val tailMode = phoneTailCommandMode
        state = State.COMMAND
        // 若 TTS / 等待期间焦点被其他应用抢走，这里重新争取一次。
        audioFocus.request()
        // 先启动 ASR 采集，尽早开始录音，避免把头几个音节丢在初始化 / 静音操作之前；
        // 紧接着静音本机媒体流，此时采集刚启动，仍能避免本机声音进入识别。
        commandEngine.start(
            if (tailMode) phoneTailSessionConfig else commandSessionConfig,
            commandListener
        )
        // 视频 / 音乐继续播放，但识别期间把本机媒体音量静音，避免平板自己的声音进入 ASR。
        // 识别结束后由 restoreLocalAudioAfterAsr() 恢复原音量。
//        muteLocalAudioForAsr()
        island.showListening()
        val watchdogMs = if (tailMode) {
            (phoneTailDeadlineAt - SystemClock.elapsedRealtime()).coerceAtLeast(5_000L)
        } else {
            VoiceAssistantConfig.COMMAND_WATCHDOG_MS
        }
        scheduleCommandWatchdog(watchdogMs)
        scheduleCommandAudioGuard()
    }

    private fun scheduleCommandWatchdog(
        timeoutMs: Long = VoiceAssistantConfig.COMMAND_WATCHDOG_MS
    ) {
        cancelCommandWatchdog()
        val runnable = Runnable {
            commandWatchdog = null
            if (state != State.COMMAND) return@Runnable
            AppLog.logI("VoiceAssistantService 指令识别超时 timeoutMs=$timeoutMs")
            commandEngine.stop()
            showCommandOutcome(null)
        }
        commandWatchdog = runnable
        mainHandler.postDelayed(runnable, timeoutMs)
    }

    private fun cancelCommandWatchdog() {
        commandWatchdog?.let { mainHandler.removeCallbacks(it) }
        commandWatchdog = null
    }

    /** 识别期间检测到本机开始播放声音时，立即终止本轮，避免把自己的声音当成指令。 */
    private fun scheduleCommandAudioGuard() {
        cancelCommandAudioGuard()
        val runnable = Runnable {
            commandAudioGuard = null
            if (state != State.COMMAND) return@Runnable
            if (isPhoneCallActive()) {
                AppLog.logI("VoiceAssistantService 识别期间检测到通话，取消本轮识别")
                cancelCommandWatchdog()
                commandEngine.stop()
                audioFocus.abandon()
                restoreLocalAudioAfterAsr()
                island.hide()
                state = State.IDLE
                scheduleWake(0L)
                return@Runnable
            }
            // 其它应用可能重新调高媒体音量，这里持续压回静音，保证识别期间没有本机声音。
            ensureLocalAudioMuted()
            scheduleCommandAudioGuard()
        }
        commandAudioGuard = runnable
        mainHandler.postDelayed(runnable, COMMAND_AUDIO_GUARD_MS)
    }

    private fun cancelCommandAudioGuard() {
        commandAudioGuard?.let { mainHandler.removeCallbacks(it) }
        commandAudioGuard = null
    }

    private val commandListener = object : VoiceAsrListener {
        override fun onListening() = Unit

        override fun onSpeechStart() = Unit

        override fun onPartial(text: String) {
            if (state != State.COMMAND) return
            // 繁体识别结果实时转简体后再展示，保持和大模型 / 快捷指令入参一致。
            island.showPartial(
                TraditionalChineseConverter.toSimplified(
                    this@VoiceAssistantService,
                    text
                )
            )
        }

        override fun onResult(text: String) {
            if (state != State.COMMAND) return
            AppLog.logI("VoiceAssistantService 识别结果：$text")
            showCommandOutcome(text)
        }

        override fun onError(code: Int, message: String) {
            if (state != State.COMMAND) return
            AppLog.logW("VoiceAssistantService 指令识别失败 code=$code message=$message")
            if (phoneTailCommandMode) {
                // 尾号页识别失败也继续重试，直到 60 秒窗口结束。
                showCommandOutcome(null)
            } else if (code == VoiceAsrErrors.ERROR_NO_UNDERSTAND) {
                showCommandOutcome(null)
            } else {
                cancelCommandWatchdog()
                cancelCommandAudioGuard()
                restoreLocalAudioAfterAsr()
                // 识别错误后主动释放麦克风。
                commandEngine.stop()
                audioFocus.abandon()
                state = State.RESULT
                island.showError(describeError(code, message))
                // 识别异常时也让用户立即重新唤醒，不再等错误提示消失。
                scheduleInterruptWake(0L)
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
        cancelCommandAudioGuard()
        // 识别结束立即恢复视频 / 音乐音量（视频本身从未暂停）。
        restoreLocalAudioAfterAsr()
        if (text == null) {
            // 超时 / 无语音 / 识别错误：ASR 没有自然结束，必须主动停止并释放麦克风。
            commandEngine.stop()
        }
        // 自然结束（text != null）时华为 recognizer 已经停止录音，保留实例供下一轮复用，
        // 不再调用 destroy()。华为 destroy() 可能阻塞数秒，会拖慢紧接着的重新唤醒。
        // 识别结果先统一转成简体（繁体识别结果也能命中简体快捷指令 / 应用名），再进入匹配。
        val commandText = TraditionalChineseConverter
            .toSimplified(this, text.orEmpty())
            .trim()
        if (phoneTailCommandMode) {
            handlePhoneTailOutcome(commandText)
            return
        }
        // 过滤语音助手自己播报被麦克风回收后形成的识别结果（例如“我在”）。
        if (commandText.isNotBlank() && isSelfEcho(commandText)) {
            AppLog.logI("VoiceAssistantService 忽略自身播报回声：$commandText")
            audioFocus.abandon()
            island.hide()
            state = State.IDLE
            scheduleWake(0L)
            return
        }
        if (commandText.isBlank()) {
            audioFocus.abandon()
            state = State.RESULT
            island.showNoSpeech()
            // 没有听清时也保持唤醒监听，用户可以直接重新说“小伴小伴”。
            scheduleInterruptWake(0L)
            scheduleResultDismiss()
            return
        }
        state = State.THINKING
        island.showThinking()
        // 识别结束立即重新监听“小伴小伴”，用户随时可以打断并开始新一轮。
        scheduleInterruptWake(0L)
        // 快捷指令直接执行本地动作 / 专用接口，命中后不再请求大模型。
        val quickHandled = runCatching {
            quickCommands.handle(commandText) { result -> onQuickCommandResult(result) }
        }.onFailure {
            AppLog.logW("VoiceAssistantService 快捷指令处理失败：${it.message}")
        }.getOrDefault(false)
        if (quickHandled) {
            return
        }
        startAiTalk(commandText)
    }

    /**
     * 尾号页单次识别结果处理：
     * - 结果里能提取到四位有效数字：立即停止识别并交给接单助手点击键盘；
     * - 没听清 / 空白 / 提示音回声：在 60 秒窗口内继续重新开麦识别。
     */
    private fun handlePhoneTailOutcome(commandText: String) {
        if (commandText.isNotBlank()) {
            val handled = OrderAssistantEngine.handleVoicePhoneTailDigits(commandText)
            if (handled) {
                finishPhoneTailCommand("正在输入手机尾号")
                return
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (now >= phoneTailDeadlineAt) {
            finishPhoneTailCommand("没有识别到手机尾号，请手动输入")
            return
        }
        AppLog.logI(
            "VoiceAssistantService 尾号识别继续重试 text=$commandText " +
                    "remainMs=${phoneTailDeadlineAt - now}"
        )
        retryPhoneTailCommand()
    }

    private fun retryPhoneTailCommand() {
        if (!phoneTailCommandMode) return
        if (SystemClock.elapsedRealtime() >= phoneTailDeadlineAt) {
            finishPhoneTailCommand("没有识别到手机尾号，请手动输入")
            return
        }
        if (!canListen()) {
            mainHandler.postDelayed({ retryPhoneTailCommand() }, PHONE_TAIL_RETRY_POLL_MS)
            return
        }
        state = State.WAKING
        island.showReplying()
        mainHandler.postDelayed({
            if (!phoneTailCommandMode || state != State.WAKING) return@postDelayed
            if (SystemClock.elapsedRealtime() >= phoneTailDeadlineAt) {
                finishPhoneTailCommand("没有识别到手机尾号，请手动输入")
                return@postDelayed
            }
            startCommand()
        }, VoiceAssistantConfig.PHONE_TAIL_RETRY_DELAY_MS)
    }

    private fun finishPhoneTailCommand(reply: String) {
        phoneTailCommandMode = false
        phoneTailDeadlineAt = 0L
        state = State.THINKING
        island.showThinking()
        scheduleInterruptWake(0L)
        onQuickCommandResult(VoiceQuickCommandResult(reply))
    }

    private fun onQuickCommandResult(result: VoiceQuickCommandResult) {
        if (state != State.THINKING) return
        result.transport?.let { data ->
            TransportArrivalDialog.show(
                this,
                data,
                result.transportCity.orEmpty()
            )
        }
        if (result.transport == null && result.transportError != null) {
            TransportArrivalDialog.showError(
                this,
                result.transportType == TransportArrivalRepository.TYPE_FLIGHT,
                result.transportCity.orEmpty(),
                result.transportError
            )
        }
        state = State.RESULT
        island.showResult(result.reply)
        // 播报期间继续监听“小伴小伴”，可随时打断并开启新一轮；
        // “关闭语音助手”本身要退出服务，不再启动打断监听。
        if (result.stopVoiceAssistant) {
            stopInterruptWake()
        } else {
            scheduleInterruptWake(0L)
        }
        audioFocus.request()
        rememberSpoken(result.reply)
        tts.speak(result.reply) { spoken ->
            audioFocus.abandon()
            if (result.stopVoiceAssistant) {
                mainHandler.post { stopSelf() }
                return@speak
            }
            onTtsFinished(spoken)
            if (state == State.RESULT) {
                scheduleResultDismiss(
                    if (spoken) VoiceAssistantConfig.AI_RESULT_HOLD_MS
                    else NO_TTS_RESULT_HOLD_MS
                )
            }
        }
    }

    // ---------------------------------------------------------------- AI 对话

    private fun startAiTalk(text: String) {
        state = State.THINKING
        island.showThinking()
        aiJob?.cancel()
        aiJob = serviceScope.launch {
            val result = AiTalkRepository.talk(this@VoiceAssistantService, text)
            if (state != State.THINKING) return@launch
            val reply = result.reply?.trim()
            if (result.success && !reply.isNullOrEmpty()) {
                showAiReply(reply)
            } else {
                audioFocus.abandon()
                state = State.RESULT
                island.showError(
                    result.message?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.voice_assistant_error_ai)
                )
                scheduleResultDismiss()
            }
        }
    }

    /** 灵动岛展示 AI 回答，并用 TTS 播报；播报结束后再收起。 */
    private fun showAiReply(reply: String) {
        state = State.RESULT
        island.showAiResult(reply)
        // 播报期间继续监听“小伴小伴”，可随时打断并开启新一轮。
        scheduleInterruptWake(0L)
        // AI 思考期间焦点可能已丢失，播报前重新争取，避免回答被视频 / 音乐盖住。
        audioFocus.request()
        rememberSpoken(reply)
        tts.speak(reply) { spoken ->
            // 回答播报结束再释放焦点，让视频 / 音乐在 TTS 期间保持暂停。
            audioFocus.abandon()
            onTtsFinished(spoken)
            if (state == State.RESULT) {
                scheduleResultDismiss(
                    if (spoken) VoiceAssistantConfig.AI_RESULT_HOLD_MS
                    else NO_TTS_RESULT_HOLD_MS
                )
            }
        }
    }

    private fun scheduleResultDismiss(holdMs: Long = VoiceAssistantConfig.RESULT_HOLD_MS) {
        resultRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            resultRunnable = null
            if (state != State.RESULT) return@Runnable
            audioFocus.abandon()
            island.hide()
            resumeWakeAfterInteraction()
        }
        resultRunnable = runnable
        mainHandler.postDelayed(runnable, holdMs)
    }

    /**
     * 交互结束回到唤醒监听。
     *
     * <p>识别结束 / 播报期间启动的“打断唤醒”与常驻唤醒都是同一个
     * [SherpaKwsEngine] 会话（同一唤醒词、灵敏度与回调）；如果它已经在运行，
     * 直接把状态切回 WAKE 复用，不再先 stop 释放麦克风再 scheduleWake 重启，
     * 避免结束识别时打印两次“恢复 KWS 唤醒监听”并产生麦克风重启空窗。</p>
     */
    private fun resumeWakeAfterInteraction() {
        interruptWakeRunnable?.let { mainHandler.removeCallbacks(it) }
        interruptWakeRunnable = null
        if (interruptWakeRunning && SherpaKwsEngine.isRunning()) {
            interruptWakeFailures = 0
            interruptWakeRunning = false
            interruptWakeRunnable = null
            startRunnable?.let { mainHandler.removeCallbacks(it) }
            startRunnable = null
            state = State.WAKE
            AppLog.logI("VoiceAssistantService 复用正在运行的 KWS 唤醒监听")
            return
        }
        stopInterruptWake()
        state = State.IDLE
        scheduleWake(0L)
    }

    /** TTS 未实际播放时提示一次，并让文字回答停留更久，避免“马上就关”。 */
    private fun onTtsFinished(spoken: Boolean) {
        if (spoken) {
            ttsMissingNotified = false
            ttsPackageToastNotified = false
            return
        }
        AppLog.logW("VoiceAssistantService 设备未安装语音引擎或 TTS 初始化失败，回答仅文字展示")
        // 没有系统 TTS 且离线语音包未下载：给出可操作的下载引导，而不是普通“播报不可用”。
        // 设备自带系统 TTS 时直接使用系统 TTS，不再引导下载离线语音包。
        val missingPackage = !SystemTtsSupport.isAvailable(this) &&
                !MyMediaTTSHelper.isTtsReady() &&
                !TtsPackageRepository.isInstalled(this)
        if (missingPackage) {
            if (!ttsPackageToastNotified) {
                ttsPackageToastNotified = true
                runCatching {
                    Toast.makeText(
                        this,
                        getString(R.string.settings_voice_tts_package_missing_reply),
                        Toast.LENGTH_LONG
                    ).show()
                }
                TtsPackagePrompter.promptMissingFromService(this)
            }
            return
        }
        if (ttsMissingNotified) return
        ttsMissingNotified = true
        runCatching {
            Toast.makeText(
                this,
                getString(R.string.voice_assistant_tts_missing),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun startWakeTtsWatchdog() {
        cancelWakeTtsWatchdog()
        val runnable = Runnable {
            wakeTtsWatchdog = null
            if (state != State.WAKING) return@Runnable
            AppLog.logW("VoiceAssistantService 唤醒应答播报超时，直接开始识别")
            tts.stop()
            startCommand()
        }
        wakeTtsWatchdog = runnable
        mainHandler.postDelayed(runnable, WAKE_TTS_WATCHDOG_MS)
    }

    private fun cancelWakeTtsWatchdog() {
        wakeTtsWatchdog?.let { mainHandler.removeCallbacks(it) }
        wakeTtsWatchdog = null
    }

    // ---------------------------------------------------------------- 打断 / 取消

    /**
     * 思考 / 播报中再次唤醒：废弃当前 AI 请求与 TTS，立即开始新一轮。
     */
    private fun interruptAndRestart() {
        if (state != State.THINKING && state != State.RESULT) return
        AppLog.logI("VoiceAssistantService 思考/播报中再次唤醒，废弃当前轮次")
        resetPhoneTailMode()
        aiJob?.cancel()
        aiJob = null
        commandEngine.stop()
        cancelCommandWatchdog()
        cancelCommandAudioGuard()
        restoreLocalAudioAfterAsr()
        resultRunnable?.let { mainHandler.removeCallbacks(it) }
        resultRunnable = null
        tts.stop()
        cancelWakeTtsWatchdog()
        stopInterruptWake()
        audioFocus.abandon()
        island.hide()
        state = State.WAKE
        triggerWake()
    }

    /**
     * 点击灵动岛：暂停并废弃当前识别 / 思考 / 播报，回到唤醒监听。
     */
    private fun cancelCurrentRound() {
        AppLog.logI("VoiceAssistantService 点击灵动岛，取消当前轮次")
        resetPhoneTailMode()
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        startRunnable = null
        cancelCommandWatchdog()
        cancelCommandAudioGuard()
        restoreLocalAudioAfterAsr()
        cancelWakeTtsWatchdog()
        resultRunnable?.let { mainHandler.removeCallbacks(it) }
        resultRunnable = null
        aiJob?.cancel()
        aiJob = null
        commandEngine.stop()
        tts.stop()
        audioFocus.abandon()
        island.hide()
        resumeWakeAfterInteraction()
    }

    /**
     * 思考 / 播报期间启动打断监听。识别结束会立即调用，ASR 麦克风尚未完全释放时
     * 由 [SherpaKwsEngine] 在 200ms 内快速重试，不再等待固定 250ms / 500ms。
     */
    private fun scheduleInterruptWake(delayMs: Long = INTERRUPT_WAKE_DELAY_MS) {
        if (state != State.THINKING && state != State.RESULT) return
        interruptWakeRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            interruptWakeRunnable = null
            startInterruptWake()
        }
        interruptWakeRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun startInterruptWake() {
        if (state != State.THINKING && state != State.RESULT) return
        if (!canListen()) return
        if (interruptWakeRunning || SherpaKwsEngine.isRunning()) {
            // 已经在监听：直接标记，避免重复启动导致 running 状态被忽略。
            interruptWakeRunning = true
            return
        }
        interruptWakeRunning = true
        interruptWakeFailures = 0
        SherpaKwsEngine.start(
            context = this,
            listener = wakeListener,
            wakeWord = preferences.voiceAssistantWakeWord,
            sensitivity = preferences.voiceAssistantWakeSensitivity,
            // 不再强制 AEC：sherpa 内部会按“是否真的有本机外放”决定是否走
            // VOICE_COMMUNICATION 通道。没在播报时强开 AEC 只会多一次通话录音通道
            // 重建，部分车机会因此把输入增益压低，反而更难唤醒。
            preferAec = false
        )
    }

    private fun stopInterruptWake() {
        interruptWakeRunnable?.let { mainHandler.removeCallbacks(it) }
        interruptWakeRunnable = null
        interruptWakeFailures = 0
        if (interruptWakeRunning) {
            interruptWakeRunning = false
            SherpaKwsEngine.stop()
        }
    }

    // ---------------------------------------------------------------- 外部麦克风协调

    private fun onExternalMicChanged(busy: Boolean) {
        if (busy) {
            suspendedByExternalMic = true
            resetPhoneTailMode()
            when (state) {
                State.WAKE, State.WAKING, State.COMMAND -> {
                    AppLog.logI("VoiceAssistantService 接单助手占用麦克风，暂停语音助手")
                    startRunnable?.let { mainHandler.removeCallbacks(it) }
                    startRunnable = null
                    audioFocus.abandon()
                    cancelWakeTtsWatchdog()
                    stopInterruptWake()
                    SherpaKwsEngine.stop()
                    commandEngine.stop()
                    tts.stop()
                    cancelCommandWatchdog()
                    cancelCommandAudioGuard()
                    restoreLocalAudioAfterAsr()
                    island.hide()
                    state = State.IDLE
                }

                // 思考 / 播报不依赖麦克风，继续执行；只暂停“打断唤醒”。
                State.THINKING, State.RESULT -> stopInterruptWake()

                else -> Unit
            }
        } else {
            if (!suspendedByExternalMic) return
            suspendedByExternalMic = false
            AppLog.logI("VoiceAssistantService 麦克风已释放，恢复本地唤醒")
            if (state == State.IDLE) {
                scheduleWake(EXTERNAL_MIC_RESUME_DELAY_MS)
            } else if (state == State.THINKING || state == State.RESULT) {
                scheduleInterruptWake(0L)
            }
        }
    }

    // ---------------------------------------------------------------- 辅助

    private fun canListen(): Boolean =
        preferences.voiceAssistantEnabled &&
                hasMicPermission(this) &&
                !VoiceAssistantBus.externalMicBusy &&
                !isPhoneCallActive()

    /**
     * 识别期间静音本机媒体 / 通知 / 系统音量，视频和音乐继续播放，只是听不到声音。
     * 这样华为在线 ASR 不会把平板自己的声音识别成指令，识别结束后立即恢复原音量。
     */
    private fun muteLocalAudioForAsr() {
        // 仅 debug：验证“识别期间调整音量”是否影响录音，开启时完全不动音量。
        // 只在 10 分钟内生效，避免调试开关遗留导致正式使用时忘记静音。
        if (BuildConfig.DEBUG && isDebugNoMuteEnabled()) {
            AppLog.logW("VoiceAssistantService 调试开关仍开启：识别期间不会静音")
            return
        }
        if (mutedStreamVolumes != null) return
        val manager = getSystemService(AudioManager::class.java) ?: return
        val saved = mutableMapOf<Int, Int>()
        MUTED_STREAMS.forEach { stream ->
            val volume = runCatching { manager.getStreamVolume(stream) }.getOrDefault(-1)
            if (volume >= 0) {
                saved[stream] = volume
                runCatching { manager.setStreamVolume(stream, 0, 0) }
            }
        }
        if (saved.isNotEmpty()) {
            mutedStreamVolumes = saved
            VoiceAudioState.asrMuting = true
            AppLog.logI("VoiceAssistantService 识别期间已静音本机音频 streams=$saved")
        }
    }

    /** 仅 debug：调试开关是否在有效期内（10 分钟）。 */
    private fun isDebugNoMuteEnabled(): Boolean {
        val prefs = getSharedPreferences(DEBUG_PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(DEBUG_NO_MUTE_KEY, false)) return false
        val at = prefs.getLong(DEBUG_NO_MUTE_AT_KEY, 0L)
        return SystemClock.elapsedRealtime() - at <= DEBUG_NO_MUTE_TTL_MS
    }

    /** 识别期间防止其它应用把音量重新调高。 */
    private fun ensureLocalAudioMuted() {
        val saved = mutedStreamVolumes ?: return
        val manager = getSystemService(AudioManager::class.java) ?: return
        saved.keys.forEach { stream ->
            runCatching { manager.setStreamVolume(stream, 0, 0) }
        }
    }

    private fun restoreLocalAudioAfterAsr() {
        val saved = mutedStreamVolumes
        if (saved == null) {
            VoiceAudioState.asrMuting = false
            return
        }
        mutedStreamVolumes = null
        val manager = getSystemService(AudioManager::class.java)
        if (manager != null) {
            saved.forEach { (stream, volume) ->
                runCatching { manager.setStreamVolume(stream, volume, 0) }
            }
        }
        VoiceAudioState.asrMuting = false
        AppLog.logI("VoiceAssistantService 识别结束，已恢复本机音量 streams=$saved")
    }

    /**
     * 是否处于电话 / VoIP 通话中。
     *
     * 车机通过蓝牙接听手机电话、或车机上的微信语音通话都会进入这些模式，
     * 此时不启动唤醒和识别，避免把通话声音当成指令。
     */
    private fun isPhoneCallActive(): Boolean {
        val manager = getSystemService(AudioManager::class.java) ?: return false
        return manager.mode == AudioManager.MODE_IN_CALL ||
                manager.mode == AudioManager.MODE_RINGTONE ||
                manager.mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun rememberSpoken(text: String) {
        lastSpokenText = normalizeEchoText(text)
        lastSpokenAt = SystemClock.elapsedRealtime()
    }

    /** 识别结果是否恰好是刚刚由语音助手自己播报的内容（TTS 回声）。 */
    private fun isSelfEcho(text: String): Boolean {
        val last = lastSpokenText ?: return false
        if (SystemClock.elapsedRealtime() - lastSpokenAt > SELF_ECHO_WINDOW_MS) return false
        val current = normalizeEchoText(text)
        return current.isNotEmpty() && current == last
    }

    private fun normalizeEchoText(text: String): String =
        text.replace(Regex("[\\s，。！？、,.!?；;：:\"'“”‘’（）()]"), "")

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

        /** “我在”播报（含 TTS 合成）卡住 / 被其它模块 stop 时的兜底时间。 */
        private const val WAKE_TTS_WATCHDOG_MS = 5_000L

        /** 设备没有 TTS 引擎时，文字回答的停留时间。 */
        private const val NO_TTS_RESULT_HOLD_MS = 10_000L

        /** 思考 / 播报期间启动打断唤醒的延迟，等 ASR 释放麦克风。 */
        /** 打断唤醒启动失败 / 重试间隔。 */
        private const val INTERRUPT_WAKE_DELAY_MS = 0L
        private const val INTERRUPT_WAKE_RETRY_MS = 200L
        private const val EXTERNAL_MIC_RESUME_DELAY_MS = 300L

        /** “我在”播放结束后仅留极小余量立即开麦；过长会让用户开头几个字被截掉。 */
        private const val WAKE_TTS_TAIL_MS = 50L

        /** 识别期间静音本机媒体流，识别结束后恢复。 */
        private const val COMMAND_AUDIO_GUARD_MS = 300L

        /** 自身 TTS 回声过滤窗口。 */
        private const val SELF_ECHO_WINDOW_MS = 8_000L

        /** 通话期间恢复唤醒的检查间隔。 */
        private const val PHONE_CALL_RECHECK_MS = 2_000L

        /** 识别期间静音的本机音频流；不静音闹钟 / 通话，避免影响安全相关提醒。 */
        private val MUTED_STREAMS = intArrayOf(
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM
        )
        private const val WAKE_ERROR_HOLD_MS = 3_500L
        private const val ACTION_RELOAD = "com.sven.cardesk.voice.RELOAD_CONFIG"
        private const val ACTION_TTS_CHANGED = "com.sven.cardesk.voice.TTS_CHANGED"
        private const val ACTION_PHONE_TAIL = "com.sven.cardesk.voice.PHONE_TAIL"
        private const val ACTION_MEDIA_KEY_WAKE = "com.sven.cardesk.voice.MEDIA_KEY_WAKE"

        /** 仅 debug：调试广播直接开一轮指令识别，不需要先说唤醒词。 */
        const val ACTION_DEBUG_ASR = "com.sven.cardesk.voice.DEBUG_ASR"

        /** 仅 debug：结束当前识别轮次。 */
        const val ACTION_DEBUG_STOP = "com.sven.cardesk.voice.DEBUG_STOP"

        /** 仅 debug：为 true 时识别期间不调整本机音量，用于验证音量操作与录音的关系。 */
        const val DEBUG_NO_MUTE_KEY = "voice_no_mute"

        /** 仅 debug：调试开关使用的 SharedPreferences 文件名。 */
        const val DEBUG_PREFS = "cardesk_debug"

        /** 仅 debug：不静音开关的写入时间，10 分钟后自动失效。 */
        const val DEBUG_NO_MUTE_AT_KEY = "voice_no_mute_at"
        private const val DEBUG_NO_MUTE_TTL_MS = 10 * 60 * 1000L

        /** 接单助手命中手机尾号页时直接开麦前的提示音。 */
        private const val VOICE_TAIL_PROMPT = "手机尾号"

        /** 尾号识别重试期间，麦克风被占用 / 通话中时的检查间隔。 */
        private const val PHONE_TAIL_RETRY_POLL_MS = 500L

        /** 在权限和开关允许时启动语音助手服务。 */
        fun start(context: Context) {
            if (!hasMicPermission(context)) {
                AppLog.logW("VoiceAssistantService 缺少麦克风权限，暂不启动")
                return
            }
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VoiceAssistantService::class.java)
                )
            }.onFailure {
                AppLog.logW("VoiceAssistantService 启动失败：${it.message}")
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
                AppLog.logW("VoiceAssistantService 重载配置失败：${it.message}")
            }
        }

        /**
         * 接单助手识别到手机尾号输入页后，请求语音助手直接开启一次尾号识别。
         * 语音助手未启用 / 没有麦克风权限时静默跳过，由接单助手提示用户。
         */
        fun startPhoneTailListening(context: Context) {
            val prefs = DesktopPreferences(context)
            if (!prefs.voiceAssistantEnabled || !hasMicPermission(context)) {
                AppLog.logW("VoiceAssistantService 手机尾号识别跳过：未启用或缺少麦克风权限")
                return
            }
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VoiceAssistantService::class.java)
                        .setAction(ACTION_PHONE_TAIL)
                )
            }.onFailure {
                AppLog.logW("VoiceAssistantService 启动手机尾号识别失败：${it.message}")
            }
        }

        /**
         * 方向盘连续“下一曲”触发一次语音识别，不需要先说唤醒词。
         * 语音助手未启用 / 没有麦克风权限时静默跳过。
         */
        fun startMediaKeyWake(context: Context) {
            val prefs = DesktopPreferences(context)
            if (!prefs.voiceAssistantEnabled || !hasMicPermission(context)) {
                AppLog.logW("VoiceAssistantService 方向盘语音识别跳过：未启用或缺少麦克风权限")
                return
            }
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VoiceAssistantService::class.java)
                        .setAction(ACTION_MEDIA_KEY_WAKE)
                )
            }.onFailure {
                AppLog.logW("VoiceAssistantService 启动方向盘语音识别失败：${it.message}")
            }
        }

        /** 仅 debug：结束当前识别轮次。 */
        fun debugStop(context: Context) {
            if (!BuildConfig.DEBUG) return
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VoiceAssistantService::class.java)
                        .setAction(ACTION_DEBUG_STOP)
                )
            }
        }

        /** 语音包下载 / 删除后通知服务按新目录重建 TTS，不重启唤醒引擎。 */
        fun reloadTts(context: Context) {
            val prefs = DesktopPreferences(context)
            if (!prefs.voiceAssistantEnabled || !hasMicPermission(context)) return
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VoiceAssistantService::class.java)
                        .setAction(ACTION_TTS_CHANGED)
                )
            }.onFailure {
                AppLog.logW("VoiceAssistantService 重载 TTS 失败：${it.message}")
            }
        }

        fun hasMicPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
    }
}
