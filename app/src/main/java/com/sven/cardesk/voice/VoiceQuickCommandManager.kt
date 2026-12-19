package com.sven.cardesk.voice

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.eyecare.EyeCareController
import com.sven.cardesk.core.location.CityResolver
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.userservice.UserServiceClient
import com.sven.cardesk.core.text.TraditionalChineseConverter
import com.sven.cardesk.core.transport.TransportArrivalData
import com.sven.cardesk.core.transport.TransportArrivalRepository
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.media.MediaKeyRouter
import com.sven.cardesk.member.MemberAccess
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/** 语音快捷指令执行结果。 */
data class VoiceQuickCommandResult(
    val reply: String,
    /** 关闭语音助手时，等 TTS 播报完再停止服务，避免打断“已关闭”。 */
    val stopVoiceAssistant: Boolean = false,
    val transport: TransportArrivalData? = null,
    val transportCity: String? = null,
    val transportType: String? = null,
    val transportError: String? = null,
)

/**
 * 桌面 UI 与语音快捷指令之间的桥。
 *
 * 语音助手运行在 Service 中，打开 / 关闭窗口应用需要桌面侧的应用列表与窗口管理器，
 * MainActivity 注册这些能力；没有桌面实例时返回友好提示而不是崩溃。
 */
object VoiceQuickCommandUiBridge {

    interface Handler {
        suspend fun openApp(query: String): String
        suspend fun closeApp(query: String): String

        /**
         * 打开已安装的导航应用窗口；[destination] 非空时直接打开到该目的地的
         * 导航 / 路线规划页面（语音“打开导航”“导航到某某地点”）。
         */
        suspend fun openNavigation(destination: String?): String

        /**
         * 打开已安装的音乐应用窗口；[query] 非空时在应用内播放 / 搜索对应歌曲，
         * [artistOnly] 表示“某某的歌”，按歌手维度播放。
         */
        suspend fun openMusic(query: String?, artistOnly: Boolean): String

        /** 退出整个车小伴 APP（语音“退出 APP / 退出应用”）。 */
        suspend fun exitApp(): String
    }

    @Volatile
    var handler: Handler? = null
}

/**
 * 语音助手快捷指令管理器。
 *
 * 识别文本先经过这里：命中快捷指令时直接执行本地动作（音乐、音量、窗口、主题、
 * 开关、接单助手动作、航班 / 列车到站、键盘输入），不再请求大模型；未命中才交给 AI 对话。
 */
class VoiceQuickCommandManager(
    private val context: Context,
    private val scope: CoroutineScope
) {

    private val preferences = DesktopPreferences(context)
    private val audioManager by lazy { context.getSystemService(AudioManager::class.java) }

    /**
     * 尝试处理一条识别文本。
     *
     * @return true 表示已命中快捷指令，[callback] 会在动作完成后回调结果；
     *         false 表示不是快捷指令，应继续走大模型。
     */
    fun handle(text: String, callback: (VoiceQuickCommandResult) -> Unit): Boolean {
        // 识别文本先繁体转简体，再做同音热词纠正，最后才匹配快捷指令。
        val normalized = VoiceCommandHotwordCorrector.correct(normalize(text))
        if (normalized.isBlank()) return false

        // “键盘输入 + 内容”：关键字后面的内容原样写入当前焦点输入框。
        // 必须放在四位数字尾号识别之前，否则“键盘输入 1234”会被当成手机尾号。
        matchKeyboardInputCommand(text)?.let { content ->
            handleKeyboardInput(content, callback)
            return true
        }

        // 语音助手识别到四位数字且当前有行程窗口时，按语音输入手机尾号处理。
        // OCR 与按键点击在接单助手内部异步完成，这里先给出即时反馈。
        if (OrderAssistantEngine.handleVoicePhoneDigits(text)) {
            callback(VoiceQuickCommandResult("正在检测并输入手机尾号"))
            return true
        }

        // 航班 / 列车信息是异步接口，命中后立即返回；
        // “厦门北站列车信息”“浦东机场航班信息”会把车站 / 机场一起带上。
        val transportCommand = matchTransportCommand(normalized)
        if (transportCommand != null) {
            fetchTransport(transportCommand.first, transportCommand.second, callback)
            return true
        }

        // 接单助手动作。
        val orderReply = handleOrderAssistantAction(normalized)
        if (orderReply != null) {
            callback(VoiceQuickCommandResult(orderReply))
            return true
        }

        // 音乐播放控制。
        handleMusic(normalized)?.let {
            callback(VoiceQuickCommandResult(it))
            return true
        }

        // 打开音乐 / 播放指定歌曲。
        if (handleMusicOpenOrPlayCommand(text, normalized, callback)) return true

        // 音量控制。
        handleVolume(normalized)?.let {
            callback(VoiceQuickCommandResult(it))
            return true
        }

        // 护眼模式开关。
        handleEyeCare(normalized)?.let {
            callback(VoiceQuickCommandResult(it))
            return true
        }

        // 开关类指令（必须放在“打开 XX 应用”之前）。
        if (handleExitAppCommand(normalized, callback)) return true
        handleSwitch(normalized)?.let { result ->
            callback(result)
            return true
        }

        // 导航：打开导航应用 / 导航到指定地点（必须放在“打开 XX 应用”之前）。
        if (handleNavigationCommand(text, normalized, callback)) return true

        // 窗口应用打开 / 关闭。
        if (handleAppCommand(normalized, callback)) return true

        return false
    }

    // ---------------------------------------------------------------- 导航

    private data class NavigationCommand(
        val destination: String?,
        val askDestination: Boolean = false
    )

    private fun handleNavigationCommand(
        rawText: String,
        normalized: String,
        callback: (VoiceQuickCommandResult) -> Unit
    ): Boolean {
        val command = parseNavigationCommand(rawText, normalized) ?: return false
        if (command.askDestination) {
            callback(VoiceQuickCommandResult("请告诉我要导航到哪里"))
            return true
        }
        val handler = VoiceQuickCommandUiBridge.handler
        if (handler == null) {
            callback(VoiceQuickCommandResult("桌面未就绪，请先打开车小伴"))
            return true
        }
        scope.launch {
            val reply = runCatching {
                handler.openNavigation(command.destination)
            }.getOrElse {
                AppLog.logW("VoiceQuickCommandManager 导航指令失败：${it.message}")
                "打开导航失败，请稍后再试"
            }
            callback(VoiceQuickCommandResult(reply))
        }
        return true
    }

    /**
     * 解析“打开导航 / 导航到 XX 地点”指令。
     *
     * 返回 null 表示不是导航指令；destination 为 null 表示只打开导航窗口；
     * askDestination 为 true 表示用户说了“导航到”但没有说目的地。
     */
    private fun parseNavigationCommand(
        rawText: String,
        normalized: String
    ): NavigationCommand? {
        val normalizedKey = normalized.lowercase()
        if (normalizedKey in OPEN_NAVIGATION_COMMANDS) {
            return NavigationCommand(destination = null)
        }
        if (normalizedKey in EMPTY_NAV_DESTINATION_COMMANDS) {
            return NavigationCommand(destination = null, askDestination = true)
        }

        val raw = TraditionalChineseConverter.toSimplified(context, rawText).trim()
        val cleaned = raw
            .trim { it.isWhitespace() || it in LEADING_TRAILING_PUNCTUATION }
            .replace(Regex("^(请|麻烦|帮我|帮忙|给我|我要|我想|想|要)+"), "")
            .trim()
        for (prefix in NAVIGATION_DESTINATION_PREFIXES) {
            if (cleaned.startsWith(prefix)) {
                val destination = cleanNavigationDestination(cleaned.removePrefix(prefix))
                return if (destination.isBlank()) {
                    NavigationCommand(destination = null, askDestination = true)
                } else {
                    NavigationCommand(destination = destination)
                }
            }
        }
        // “导航 + 地点”（没有“到 / 去”介词），例如“导航北京西站”。
        if (cleaned.startsWith("导航") && cleaned.length > 2) {
            val destination = cleanNavigationDestination(cleaned.removePrefix("导航"))
            if (destination.isNotBlank() &&
                destination.lowercase() !in NAVIGATION_OPEN_SUFFIXES
            ) {
                return NavigationCommand(destination = destination)
            }
        }
        // 热词纠正后的文本可能修正了“导航”等关键词，再做一次归一化回退。
        for (prefix in NAVIGATION_DESTINATION_PREFIXES + "导航") {
            if (!normalized.startsWith(prefix)) continue
            val destination = normalized.removePrefix(prefix).trim()
            if (destination.isBlank()) continue
            if (prefix == "导航" &&
                destination.lowercase() in NAVIGATION_OPEN_SUFFIXES
            ) {
                continue
            }
            return NavigationCommand(destination = destination)
        }
        return null
    }

    private fun cleanNavigationDestination(value: String): String = value
        .trim()
        .trim { it.isWhitespace() || it in LEADING_TRAILING_PUNCTUATION }
        .replace(Regex("(吧|呢|啊|呀|一下|谢谢)+$"), "")
        .trim()
        .replace(Regex("\\s+"), " ")

    // ---------------------------------------------------------------- 键盘输入

    /**
     * 解析“键盘输入 ...”，返回关键字后面的文本；未命中返回 null。
     *
     * 关键字允许同音误识别（使用热词纠正后的文本定位），但写入输入框的内容始终取
     * 转换后的识别文本，避免热词纠正把用户真正想输入的文字改掉。
     */
    private fun matchKeyboardInputCommand(raw: String): String? {
        val source = TraditionalChineseConverter.toSimplified(context, raw).trim()
        if (source.isEmpty()) return null
        var keywordEnd = KEYBOARD_INPUT_PATTERN.find(source)?.range?.last?.plus(1)
        if (keywordEnd == null) {
            // 热词纠正按字符替换，长度保持不变，因此纠正后的下标可以直接用于原串。
            val corrected = VoiceCommandHotwordCorrector.correct(source)
            keywordEnd = KEYBOARD_INPUT_PATTERN.find(corrected)?.range?.last?.plus(1)
        }
        if (keywordEnd == null) return null
        return source.substring(keywordEnd)
            .trimStart { it.isWhitespace() || it in KEYBOARD_INPUT_SEPARATORS }
            .trim()
    }

    private fun handleKeyboardInput(
        content: String,
        callback: (VoiceQuickCommandResult) -> Unit
    ) {
        if (content.isBlank()) {
            callback(VoiceQuickCommandResult("请说出要输入的内容"))
            return
        }
        scope.launch {
            val reply = runCatching {
                VoiceKeyboardInput.submit(context, content)
            }.getOrElse {
                AppLog.logW("VoiceQuickCommandManager 键盘输入失败：${it.message}")
                "键盘输入失败，请稍后再试"
            }
            callback(VoiceQuickCommandResult(reply))
        }
    }

    // ---------------------------------------------------------------- 音乐 / 音量 / 主题

    private fun handleMusic(text: String): String? = when {
        text.contains("上一曲") || text.contains("上一首") -> {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            "已切换到上一曲"
        }

        text.contains("下一曲") || text.contains("下一首") || text.contains("切歌") -> {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            "已切换到下一曲"
        }

        text == "暂停" || text.contains("暂停播放") || text.contains("暂停音乐") -> {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            "已暂停播放"
        }

        text == "播放" || text.contains("继续播放") || text.contains("播放音乐") -> {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            "已继续播放"
        }

        else -> null
    }

    // ---------------------------------------------------------------- 打开音乐 / 播放歌曲

    private data class MusicRequest(
        val query: String?,
        val artistOnly: Boolean = false,
        val askQuery: Boolean = false
    )

    private fun handleMusicOpenOrPlayCommand(
        rawText: String,
        normalized: String,
        callback: (VoiceQuickCommandResult) -> Unit
    ): Boolean {
        val request = parseMusicRequest(rawText, normalized) ?: return false
        if (request.askQuery) {
            callback(VoiceQuickCommandResult("请告诉我想听什么歌"))
            return true
        }
        val handler = VoiceQuickCommandUiBridge.handler
        if (handler == null) {
            callback(VoiceQuickCommandResult("桌面未就绪，请先打开车小伴"))
            return true
        }
        scope.launch {
            val reply = runCatching {
                handler.openMusic(request.query, request.artistOnly)
            }.getOrElse {
                AppLog.logW("VoiceQuickCommandManager 音乐指令失败：${it.message}")
                "打开音乐失败，请稍后再试"
            }
            callback(VoiceQuickCommandResult(reply))
        }
        return true
    }

    /**
     * 解析“打开音乐 / 我想听周杰伦的歌 / 想听某某歌曲”等指令。
     */
    private fun parseMusicRequest(
        rawText: String,
        normalized: String
    ): MusicRequest? {
        val normalizedKey = normalized.lowercase()
        if (normalizedKey in OPEN_MUSIC_COMMANDS) {
            return MusicRequest(query = null)
        }
        if (normalizedKey in EMPTY_MUSIC_QUERY_COMMANDS) {
            return MusicRequest(query = null, askQuery = true)
        }

        val raw = TraditionalChineseConverter.toSimplified(context, rawText).trim()
        val cleaned = raw
            .trim { it.isWhitespace() || it in LEADING_TRAILING_PUNCTUATION }
            .trim()
        val patterns = listOf(
            Regex("^(?:请|麻烦)?(?:帮我|帮忙|给我)?(?:我想|我要|想要|想|要)?听(?:一下|一首|首|点)?(.+)$"),
            Regex("^(?:请|麻烦)?(?:帮我|帮忙|给我)?(?:播放|放|来)(?:一下|一首|首|点)?(.+)$")
        )
        for (pattern in patterns) {
            val match = pattern.find(cleaned) ?: continue
            val parsed = parseMusicQuery(match.groupValues[1])
            if (parsed.askQuery) return parsed
            if (!parsed.query.isNullOrBlank()) return parsed
        }
        // 热词纠正后的 normalized 回退：例如“播放”被纠正后原文不匹配。
        for (prefix in MUSIC_QUERY_PREFIXES) {
            if (!normalized.startsWith(prefix)) continue
            val rest = normalized.removePrefix(prefix).trim()
            if (rest.isNotBlank()) {
                return parseMusicQuery(rest)
            }
        }
        return null
    }

    private fun parseMusicQuery(value: String): MusicRequest {
        var query = value
            .trim()
            .trim { it.isWhitespace() || it in LEADING_TRAILING_PUNCTUATION }
            .trim()
        if (query.isBlank()) return MusicRequest(query = null, askQuery = true)
        var artistOnly = false
        if (query.endsWith("的歌")) {
            artistOnly = true
            query = query.removeSuffix("的歌").trim()
        } else {
            for (suffix in listOf("这首歌", "这首歌曲", "这首", "歌曲")) {
                if (query.endsWith(suffix)) {
                    query = query.removeSuffix(suffix).trim()
                    break
                }
            }
        }
        query = query.replace(Regex("(吧|呢|啊|呀|一下|谢谢)+$"), "").trim()
        if (query.isBlank()) return MusicRequest(query = null, askQuery = true)
        return MusicRequest(query = query, artistOnly = artistOnly)
    }

    private fun handleVolume(text: String): String? {
        val up = text.contains("大声") || text.contains("调大音量") ||
                text.contains("调高音量") || text.contains("音量大") ||
                text.contains("音量高") || text.contains("声音大")
        val down = text.contains("小声") || text.contains("调小音量") ||
                text.contains("调低音量") || text.contains("音量小") ||
                text.contains("音量低") || text.contains("声音小")
        if (!up && !down && !text.contains("音量") && !text.contains("声音")) return null

        val manager = audioManager ?: return "当前设备不支持音量控制"
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        if (up) {
            manager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_RAISE,
                AudioManager.FLAG_SHOW_UI
            )
        } else if (down) {
            manager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI
            )
        } else {
            val percent = parseVolumePercent(text)
                ?: return "请告诉我音量要调到多少"
            val target = (max * percent / 100f).roundToInt().coerceIn(0, max)
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            return "音量已调到${percent}%"
        }
        val current = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val percent = (current * 100f / max).roundToInt()
        return if (up) "音量已调高到${percent}%" else "音量已调低到${percent}%"
    }

    private fun parseVolumePercent(text: String): Int? {
        Regex("(\\d{1,3})").find(text)?.value?.toIntOrNull()?.let {
            return it.coerceIn(0, 100)
        }
        if (text.contains("一百")) return 100
        val digits = mapOf(
            '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9
        )
        val tenIndex = text.indexOf('十')
        if (tenIndex >= 0) {
            val tens = if (tenIndex == 0) {
                1
            } else {
                digits[text[tenIndex - 1]] ?: return null
            }
            val ones = if (tenIndex + 1 < text.length) {
                digits[text[tenIndex + 1]] ?: 0
            } else {
                0
            }
            return (tens * 10 + ones).coerceIn(0, 100)
        }
        val numbers = text.mapNotNull { digits[it] }
        return numbers.joinToString("").toIntOrNull()?.coerceIn(0, 100)
    }

    private fun handleEyeCare(text: String): String? {
        if (!text.contains("护眼")) return null
        val preferences = DesktopPreferences(context)
        val close = text.contains("关闭") || text.contains("关掉") || text.contains("取消")
        val open = text.contains("打开") || text.contains("开启") || text.contains("启用")
        val enabled = when {
            close -> false
            open -> true
            else -> return null
        }
        preferences.eyeCareEnabled = enabled
        EyeCareController.notifyChanged()
        AppLog.logI("语音快捷指令${if (enabled) "打开" else "关闭"}护眼模式")
        return if (enabled) "已打开护眼模式" else "已关闭护眼模式"
    }

    // ---------------------------------------------------------------- 开关

    /** “退出 APP / 退出应用”：退出整个车小伴 APP。 */
    private fun handleExitAppCommand(
        text: String,
        callback: (VoiceQuickCommandResult) -> Unit
    ): Boolean {
        val command = text.lowercase()
        if (command !in EXIT_APP_COMMANDS) return false
        val handler = VoiceQuickCommandUiBridge.handler
        if (handler == null) {
            callback(VoiceQuickCommandResult("桌面未就绪，请先打开车小伴"))
            return true
        }
        scope.launch {
            val reply = runCatching {
                handler.exitApp()
            }.getOrElse {
                AppLog.logW("VoiceQuickCommandManager 退出车小伴失败：${it.message}")
                "退出车小伴失败"
            }
            callback(VoiceQuickCommandResult(reply))
        }
        return true
    }

    private fun handleSwitch(text: String): VoiceQuickCommandResult? {
        val enablePrefixes = listOf("打开", "开启", "开")
        val disablePrefixes = listOf("关闭", "关掉", "关")
        val enable = enablePrefixes.firstOrNull { text.startsWith(it) }
        val disable = disablePrefixes.firstOrNull { text.startsWith(it) }
        val prefix = enable ?: disable ?: return null
        val target = text.removePrefix(prefix).lowercase()
        val on = enable != null

        return when (target) {
            "接单助手" -> {
                preferences.orderAssistantEnabled = on
                if (on) {
                    OrderAccessibilityHelper.ensureEnabled(context)
                    OrderAssistantEngine.refreshConfig()
                } else {
                    OrderAssistantEngine.onAssistantDisabled()
                }
                MediaKeyRouter.syncConfig(context)
                VoiceQuickCommandResult(
                    if (on) "接单助手已开启" else "接单助手已关闭"
                )
            }

            "语音助手" -> {
                if (on && !MemberAccess.canUseVoiceAssistant(context)) {
                    return VoiceQuickCommandResult(MemberAccess.MEMBER_REQUIRED_MESSAGE)
                }
                preferences.voiceAssistantEnabled = on
                MediaKeyRouter.syncConfig(context)
                if (on) {
                    VoiceAssistantService.start(context)
                    VoiceQuickCommandResult("语音助手已开启")
                } else {
                    VoiceQuickCommandResult(
                        "语音助手已关闭",
                        stopVoiceAssistant = true
                    )
                }
            }

            "蓝牙", "蓝牙设置" -> VoiceQuickCommandResult(setBluetooth(on))

            "wifi", "wi-fi", "无线网络", "无线网", "wifi设置", "wi-fi设置", "无线网络设置", "无线网设置" ->
                VoiceQuickCommandResult(setWifi(on))

            else -> null
        }
    }

    private fun setBluetooth(enable: Boolean): String {
        // 优先走 SuperServer 进程内 UserService（独立系统签名 SuperServer APP
        // 持有 BLUETOOTH_PRIVILEGED / BLUETOOTH_CONNECT 权限），业务 APP 无需
        // 系统签名权限；SuperServer 未连接时再回退当前进程直接调用。
        if (UserServiceClient.setBluetoothEnabled(context, enable)) {
            return if (enable) "正在打开蓝牙" else "正在关闭蓝牙"
        }
        val adapter = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter
        }.getOrNull() ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) return "当前设备不支持蓝牙"
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            val enabled = runCatching {
                @Suppress("DEPRECATION")
                if (enable) adapter.enable() else adapter.disable()
            }.getOrDefault(false)
            if (enabled) return if (enable) "正在打开蓝牙" else "正在关闭蓝牙"
        }
        openSystemSettings(Settings.ACTION_BLUETOOTH_SETTINGS)
        return if (enable) "请在设置中打开蓝牙" else "请在设置中关闭蓝牙"
    }

    private fun setWifi(enable: Boolean): String {
        // 优先走 SuperServer 进程内 UserService（使用 SuperServer APP 的
        // NETWORK_SETTINGS / CHANGE_WIFI_STATE 权限）。
        if (UserServiceClient.setWifiEnabled(context, enable)) {
            return if (enable) "正在打开 WiFi" else "正在关闭 WiFi"
        }
        val manager = context.applicationContext.getSystemService(WifiManager::class.java)
        if (manager == null) {
            openSystemSettings(Settings.ACTION_WIFI_SETTINGS)
            return "请在设置中打开 WiFi"
        }
        @Suppress("DEPRECATION")
        val enabled = runCatching {
            manager.setWifiEnabled(enable)
        }.getOrDefault(false)
        if (enabled) return if (enable) "正在打开 WiFi" else "正在关闭 WiFi"
        openSystemSettings(Settings.ACTION_WIFI_SETTINGS)
        return if (enable) "请在设置中打开 WiFi" else "请在设置中关闭 WiFi"
    }

    private fun openSystemSettings(action: String) {
        runCatching {
            context.startActivity(
                Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure {
            AppLog.logW("VoiceQuickCommandManager 打开系统设置失败：${it.message}")
        }
    }

    // ---------------------------------------------------------------- 窗口应用

    private fun handleAppCommand(
        text: String,
        callback: (VoiceQuickCommandResult) -> Unit
    ): Boolean {
        val openPrefix = listOf("打开", "开启", "启动").firstOrNull {
            text.startsWith(it)
        }
        val closePrefix = listOf("关闭", "退出", "关掉").firstOrNull {
            text.startsWith(it)
        }
        val prefix = openPrefix ?: closePrefix ?: return false
        val open = openPrefix != null
        val query = text.removePrefix(prefix)
            .removeSuffix("应用")
            .removeSuffix("app")
            .removeSuffix("APP")
            .trim()
        if (query.isBlank()) return false

        val handler = VoiceQuickCommandUiBridge.handler
        if (handler == null) {
            callback(VoiceQuickCommandResult("桌面未就绪，请先打开车小伴"))
            return true
        }
        scope.launch {
            val reply = runCatching {
                if (open) handler.openApp(query) else handler.closeApp(query)
            }.getOrElse {
                AppLog.logW("VoiceQuickCommandManager 窗口操作失败：${it.message}")
                if (open) "打开${query}失败" else "关闭${query}失败"
            }
            callback(VoiceQuickCommandResult(reply))
        }
        return true
    }

    // ---------------------------------------------------------------- 接单助手动作

    private fun handleOrderAssistantAction(text: String): String? = when (text) {
        "开始听单", "开始听", "开始单" -> OrderAssistantEngine.executeVoiceCommand("开始听单")
        "停止听单", "停止听", "停止单" -> OrderAssistantEngine.executeVoiceCommand("停止听单")
        "确认行程", "确认订单" -> OrderAssistantEngine.executeVoiceCommand("确认行程")
        "结束行程", "结束订单", "完成行程", "完成订单" ->
            OrderAssistantEngine.executeVoiceCommand("结束行程")

        "打乘客电话", "打乘客的电话", "拨打乘客电话", "拨打乘客的电话",
        "联系乘客", "给乘客打电话", "给乘客打个电话", "打给乘客" ->
            OrderAssistantEngine.executeVoiceCommand("打乘客电话")

        else -> null
    }

    // ---------------------------------------------------------------- 航班 / 列车

    private fun fetchTransport(
        type: String,
        place: String?,
        callback: (VoiceQuickCommandResult) -> Unit
    ) {
        scope.launch {
            val city = CityResolver.resolveCity(context)
            val result = withTimeoutOrNull(TRANSPORT_TIMEOUT_MS) {
                TransportArrivalRepository.fetch(context, city, type, place)
            }
            val data = result?.getOrNull()
            val isFlight = type == TransportArrivalRepository.TYPE_FLIGHT
            if (data != null) {
                // 服务端已经按当前城市解析出实际机场 / 车站，播报时优先用它。
                val target = data.placeName?.takeIf { it.isNotBlank() } ?: city
                callback(
                    VoiceQuickCommandResult(
                        reply = if (isFlight) {
                            "已找到${target}的航班到站信息"
                        } else {
                            "已找到${target}的列车到站信息"
                        },
                        transport = data.copy(type = type),
                        transportCity = city,
                        transportType = type
                    )
                )
            } else {
                callback(
                    VoiceQuickCommandResult(
                        reply = if (isFlight) {
                            "暂时无法获取航班到站信息，请稍后再试"
                        } else {
                            "暂时无法获取列车到站信息，请稍后再试"
                        },
                        transportCity = city,
                        transportType = type,
                        transportError = result?.exceptionOrNull()?.message
                            ?: "请求超时，请检查网络后重试"
                    )
                )
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun dispatchMediaKey(keyCode: Int): Boolean {
        val manager = audioManager ?: return false
        manager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        manager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return true
    }

    private fun normalize(text: String): String = TraditionalChineseConverter
        .toSimplified(context, text)
        .trim()
        .replace(Regex("[\\s，。！？、,.!?；;：:\"'“”‘’（）()]"), "")
        .replace(Regex("^(请|麻烦|帮我|帮忙|给我)+"), "")
        .replace(Regex("(一下|吧)$"), "")

    /**
     * 解析“地点 + 航班 / 列车 + 信息”指令，返回类型与地点。
     *
     * 例：厦门北站列车信息 → train / 厦门北站；浦东机场航班信息 → flight / 浦东机场；
     * 航班信息 → flight / null（使用当前城市默认机场）。
     * 只匹配明确的信息查询后缀，避免误伤“打开航班管家”等应用名。
     */
    private fun matchTransportCommand(text: String): Pair<String, String?>? {
        for ((type, keyword) in TRANSPORT_KEYWORDS) {
            val index = text.lastIndexOf(keyword)
            if (index < 0) continue
            val suffix = text.substring(index + keyword.length)
            if (suffix !in TRANSPORT_SUFFIXES) continue

            val place = text.substring(0, index)
                .replace(Regex("^(我想|我要|想|要|请|麻烦|帮我|帮忙)+"), "")
                .replace(Regex("^(查一下|查询|查看|查|看看|看|播报)+"), "")
                .removeSuffix("的")
                .trim()
            if (place.startsWith("打开") || place.startsWith("关闭")) continue
            return type to place.ifBlank { null }
        }
        return null
    }

    private companion object {
        const val TRANSPORT_TIMEOUT_MS = 20_000L

        /** “键盘输入”关键字；允许识别结果在汉字之间插入空格。 */
        val KEYBOARD_INPUT_PATTERN = Regex("键\\s*盘\\s*输\\s*入")

        /** 关键字与正文之间允许被识别出来的分隔符。 */
        const val KEYBOARD_INPUT_SEPARATORS = "，,：:。.、;；"

        val EXIT_APP_COMMANDS = setOf(
            "退出app", "退出应用", "退出当前app", "退出当前应用"
        )

        /** “打开导航 / 打开地图”等只打开导航应用窗口的指令。 */
        val OPEN_NAVIGATION_COMMANDS = setOf(
            "导航", "打开导航", "开启导航", "启动导航",
            "打开地图", "开启地图", "启动地图",
            "打开导航软件", "打开导航应用", "打开导航app", "打开导航地图",
            "打开地图软件", "打开地图应用", "打开地图app", "打开地图导航",
            "导航软件", "导航应用", "导航app"
        )

        /** 只说了“导航到 / 导航去”但没有目的地的指令。 */
        val EMPTY_NAV_DESTINATION_COMMANDS = setOf(
            "导航到", "导航去", "导航前往", "导航至",
            "带我去", "带我到", "前往", "去往"
        )

        /** 导航到目的地的前缀，按长前缀优先排列。 */
        val NAVIGATION_DESTINATION_PREFIXES = listOf(
            "导航前往", "导航到", "导航去", "导航至",
            "带我去往", "带我到", "带我去", "前往", "去往"
        )

        /** “打开导航 + 这些词”属于打开导航应用而不是目的地。 */
        val NAVIGATION_OPEN_SUFFIXES = setOf(
            "软件", "应用", "app", "地图", "导航", "一下"
        )

        val LEADING_TRAILING_PUNCTUATION = "，。！？,.!?；;：:\"'“”‘’（）() \t\n".toSet()

        /** “打开音乐 / 放首歌 / 我想听歌”等打开音乐应用窗口的指令。 */
        val OPEN_MUSIC_COMMANDS = setOf(
            "打开音乐", "开启音乐", "启动音乐",
            "打开音乐软件", "打开音乐应用", "打开音乐app",
            "打开音乐播放器", "打开播放器", "打开听歌软件", "打开听歌应用",
            "打开车载音乐", "打开本地音乐",
            "我想听歌", "我要听歌", "想听歌", "听歌", "听音乐", "想听音乐",
            "来首歌", "放首歌", "放点音乐", "随便放首歌", "播放歌曲"
        )

        /** 只表达了想听但没说歌曲 / 歌手的指令。 */
        val EMPTY_MUSIC_QUERY_COMMANDS = setOf(
            "我想听", "我要听", "想听", "听", "我要听一首", "我想听一首"
        )

        /** 热词纠正后的音乐指令前缀。 */
        val MUSIC_QUERY_PREFIXES = listOf(
            "我想听", "我要听", "想要听", "想听", "要听",
            "帮我播放", "给我播放", "帮我放", "给我放",
            "播放", "放一首", "来一首", "来首", "放"
        )

        val TRANSPORT_KEYWORDS = listOf(
            TransportArrivalRepository.TYPE_FLIGHT to "航班",
            TransportArrivalRepository.TYPE_TRAIN to "列车",
            TransportArrivalRepository.TYPE_TRAIN to "火车"
        )

        val TRANSPORT_SUFFIXES = setOf(
            "", "信息", "到站", "动态", "查询", "情况", "实时",
            "实时信息", "到站信息", "动态信息", "信息查询", "到站查询"
        )
    }
}
