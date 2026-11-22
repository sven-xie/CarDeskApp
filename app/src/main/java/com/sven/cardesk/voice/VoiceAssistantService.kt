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
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.asr.VoiceAsrConfig
import com.k2fsa.sherpa.asr.VoiceAsrErrors
import com.k2fsa.sherpa.asr.VoiceAsrListener
import com.k2fsa.sherpa.asr.VoiceAsrStates
import com.k2fsa.sherpa.kws.SherpaKwsEngine
import com.sven.cardesk.R
import com.sven.cardesk.ai.AiTalkRepository
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.text.TraditionalChineseConverter
import com.sven.cardesk.core.transport.TransportArrivalDialog
import com.sven.cardesk.core.transport.TransportArrivalRepository
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.ui.MainActivity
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

    /** “我在”播报卡住时的兜底，避免服务一直停在 WAKING。 */
    private var wakeTtsWatchdog: Runnable? = null

    /** 设备没有可用 TTS 引擎时只提示一次。 */
    private var ttsMissingNotified = false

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
        scheduleWake(START_DELAY_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELOAD) {
            reloadVoiceAssistantConfig()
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
        island.hide()
        cancelCommandWatchdog()
        state = State.IDLE
        updateNotification()
        scheduleWake(VoiceAssistantConfig.RESTART_DELAY_MS)
    }

    override fun onDestroy() {
        AppLog.logI("VoiceAssistantService 销毁")
        VoiceAssistantBus.removeMicBusyListener(micBusyListener)
        mainHandler.removeCallbacksAndMessages(null)
        aiJob?.cancel()
        serviceScope.cancel()
        audioFocus.abandon()
        interruptWakeRunning = false
        SherpaKwsEngine.release()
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
        if (!preferences.voiceAssistantTtsReply) {
            startCommand()
            return
        }
        // “我在”直接播放 xiao_ban_echo.mp3；播完立即开麦，被点击灵动岛 / 打断取消时不会回调。
        startWakeTtsWatchdog()
        tts.speakWake { _ ->
            cancelWakeTtsWatchdog()
        }
        mainHandler.postDelayed({
            if (state == State.WAKING) {
                startCommand()
            }
        }, 800)
    }

    // ---------------------------------------------------------------- 在线指令识别

    private fun startCommand() {
        if (state != State.WAKING) return
        state = State.COMMAND
        // 若 TTS / 等待期间焦点被其他应用抢走，这里重新争取一次。
        audioFocus.request()
        island.showListening()
        commandEngine.start(commandSessionConfig, commandListener)
        scheduleCommandWatchdog()
    }

    private fun scheduleCommandWatchdog() {
        cancelCommandWatchdog()
        val runnable = Runnable {
            commandWatchdog = null
            if (state != State.COMMAND) return@Runnable
            AppLog.logI("VoiceAssistantService 指令识别超时")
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
            // 繁体识别结果实时转简体后再展示，保持和大模型 / 快捷指令入参一致。
            island.showPartial(TraditionalChineseConverter.toSimplified(this@VoiceAssistantService, text))
        }

        override fun onResult(text: String) {
            if (state != State.COMMAND) return
            showCommandOutcome(text)
        }

        override fun onError(code: Int, message: String) {
            if (state != State.COMMAND) return
            AppLog.logW("VoiceAssistantService 指令识别失败 code=$code message=$message")
            if (code == VoiceAsrErrors.ERROR_NO_UNDERSTAND) {
                showCommandOutcome(null)
            } else {
                cancelCommandWatchdog()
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
            // 打断监听使用 AEC 通道，回答结束后切回普通远场唤醒，立即重新开始监听。
            stopInterruptWake()
            audioFocus.abandon()
            island.hide()
            state = State.IDLE
            scheduleWake(0L)
        }
        resultRunnable = runnable
        mainHandler.postDelayed(runnable, holdMs)
    }

    /** TTS 未实际播放时提示一次，并让文字回答停留更久，避免“马上就关”。 */
    private fun onTtsFinished(spoken: Boolean) {
        if (spoken) {
            ttsMissingNotified = false
            return
        }
        AppLog.logW("VoiceAssistantService 设备未安装语音引擎或 TTS 初始化失败，回答仅文字展示")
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
        aiJob?.cancel()
        aiJob = null
        commandEngine.stop()
        cancelCommandWatchdog()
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
        startRunnable?.let { mainHandler.removeCallbacks(it) }
        startRunnable = null
        cancelCommandWatchdog()
        cancelWakeTtsWatchdog()
        resultRunnable?.let { mainHandler.removeCallbacks(it) }
        resultRunnable = null
        aiJob?.cancel()
        aiJob = null
        commandEngine.stop()
        tts.stop()
        stopInterruptWake()
        audioFocus.abandon()
        island.hide()
        state = State.IDLE
        scheduleWake(0L)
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
            // 思考 / 播报期间伴随 TTS 播放，优先使用 AEC 通道消掉自身播报声。
            preferAec = true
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

        /** “我在”播报（含 TTS 合成）卡住 / 被其它模块 stop 时的兜底时间。 */
        private const val WAKE_TTS_WATCHDOG_MS = 5_000L

        /** 设备没有 TTS 引擎时，文字回答的停留时间。 */
        private const val NO_TTS_RESULT_HOLD_MS = 10_000L

        /** 思考 / 播报期间启动打断唤醒的延迟，等 ASR 释放麦克风。 */
        /** 识别结束立即启动打断唤醒；失败后按 200ms 递增重试。 */
        private const val INTERRUPT_WAKE_DELAY_MS = 0L
        private const val INTERRUPT_WAKE_RETRY_MS = 200L
        private const val EXTERNAL_MIC_RESUME_DELAY_MS = 300L
        private const val WAKE_ERROR_HOLD_MS = 3_500L
        private const val ACTION_RELOAD = "com.sven.cardesk.voice.RELOAD_CONFIG"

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

        fun hasMicPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
    }
}
