package com.sven.cardesk.data

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import com.sven.cardesk.widget.WindowLayoutSpec
import kotlin.math.abs

class DesktopPreferences(context: Context) {

    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- 护眼模式

    /** 是否开启护眼模式（主页面最上层深色遮罩）。 */
    var eyeCareEnabled: Boolean
        get() = preferences.getBoolean(KEY_EYE_CARE_ENABLED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_EYE_CARE_ENABLED, value).apply()
        }

    /** 护眼遮罩强度 / 透明度，0~100，数值越大遮罩越深。 */
    var eyeCareIntensity: Int
        get() = preferences.getInt(KEY_EYE_CARE_INTENSITY, DEFAULT_EYE_CARE_INTENSITY)
            .coerceIn(0, 100)
        set(value) {
            preferences.edit()
                .putInt(KEY_EYE_CARE_INTENSITY, value.coerceIn(0, 100))
                .apply()
        }

    /** 是否启用按时段自动切换：日出至日落期间自动关闭，其余时间自动开启。 */
    var eyeCareAutoTimeEnabled: Boolean
        get() = preferences.getBoolean(KEY_EYE_CARE_AUTO_TIME_ENABLED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_EYE_CARE_AUTO_TIME_ENABLED, value).apply()
        }

    /** 日出时间（HH:mm），该时间之后至日落前自动关闭护眼模式。 */
    var eyeCareSunriseTime: String
        get() = preferences.getString(KEY_EYE_CARE_SUNRISE_TIME, DEFAULT_EYE_CARE_SUNRISE_TIME)
            ?: DEFAULT_EYE_CARE_SUNRISE_TIME
        set(value) {
            preferences.edit().putString(KEY_EYE_CARE_SUNRISE_TIME, value).apply()
        }

    /** 日落时间（HH:mm），该时间之后自动开启护眼模式。 */
    var eyeCareSunsetTime: String
        get() = preferences.getString(KEY_EYE_CARE_SUNSET_TIME, DEFAULT_EYE_CARE_SUNSET_TIME)
            ?: DEFAULT_EYE_CARE_SUNSET_TIME
        set(value) {
            preferences.edit().putString(KEY_EYE_CARE_SUNSET_TIME, value).apply()
        }

    // ---------------------------------------------------------------- 窗口分辨率

    /** 创建虚拟屏时可选的三个主流手机分辨率（宽 × 高，px）。 */
    val windowResolutionOptions: Array<IntArray>
        get() = WINDOW_RESOLUTION_OPTIONS

    /** 创建虚拟屏时可选的五个主流 DPI 档位。 */
    val windowDpiOptions: IntArray
        get() = WINDOW_DPI_OPTIONS

    private fun currentResolutionOption(): IntArray {
        val width = preferences.getInt(
            KEY_WINDOW_RESOLUTION_WIDTH,
            DEFAULT_WINDOW_RESOLUTION_WIDTH
        )
        val height = preferences.getInt(
            KEY_WINDOW_RESOLUTION_HEIGHT,
            DEFAULT_WINDOW_RESOLUTION_HEIGHT
        )
        return WINDOW_RESOLUTION_OPTIONS.firstOrNull {
            it[0] == width && it[1] == height
        } ?: intArrayOf(
            DEFAULT_WINDOW_RESOLUTION_WIDTH,
            DEFAULT_WINDOW_RESOLUTION_HEIGHT
        )
    }

    /** 创建虚拟屏时使用的默认宽度（px），仅允许三个主流分辨率档位。 */
    var windowResolutionWidth: Int
        get() = currentResolutionOption()[0]
        set(value) {
            preferences.edit().putInt(KEY_WINDOW_RESOLUTION_WIDTH, value).apply()
        }

    /** 创建虚拟屏时使用的默认高度（px），仅允许三个主流分辨率档位。 */
    var windowResolutionHeight: Int
        get() = currentResolutionOption()[1]
        set(value) {
            preferences.edit().putInt(KEY_WINDOW_RESOLUTION_HEIGHT, value).apply()
        }

    /** 原子写入一组分辨率，避免宽高分别写入时短暂落在非法组合上。 */
    fun setWindowResolution(width: Int, height: Int) {
        preferences.edit()
            .putInt(KEY_WINDOW_RESOLUTION_WIDTH, width)
            .putInt(KEY_WINDOW_RESOLUTION_HEIGHT, height)
            .apply()
    }

    /** 创建虚拟屏时使用的默认 DPI；不合理的分辨率 / DPI 组合回退到推荐值。 */
    var windowResolutionDpi: Int
        get() {
            val resolution = currentResolutionOption()
            val stored = preferences.getInt(
                KEY_WINDOW_RESOLUTION_DPI,
                DEFAULT_WINDOW_RESOLUTION_DPI
            )
            return if (stored in WINDOW_DPI_OPTIONS &&
                isWindowResolutionSupportedDpi(resolution[0], resolution[1], stored)
            ) {
                stored
            } else {
                recommendedWindowDpi(resolution[0], resolution[1])
            }
        }
        set(value) {
            preferences.edit().putInt(KEY_WINDOW_RESOLUTION_DPI, value).apply()
        }

    var backgroundUri: String?
        get() = preferences.getString(KEY_BACKGROUND_URI, null)
        set(value) {
            preferences.edit().putString(KEY_BACKGROUND_URI, value).apply()
        }

    var backgroundType: BackgroundType?
        get() = preferences.getString(KEY_BACKGROUND_TYPE, null)
            ?.let { runCatching { BackgroundType.valueOf(it) }.getOrNull() }
        set(value) {
            preferences.edit().putString(KEY_BACKGROUND_TYPE, value?.name).apply()
        }

    var windowCount: Int
        get() = preferences.getInt(KEY_WINDOW_COUNT, DEFAULT_WINDOW_COUNT)
            .coerceAtLeast(MIN_WINDOW_COUNT)
        set(value) {
            preferences.edit()
                .putInt(KEY_WINDOW_COUNT, value.coerceAtLeast(MIN_WINDOW_COUNT))
                .apply()
        }

    var windowRatiosCustomized: Boolean
        get() = preferences.getBoolean(KEY_WINDOW_RATIOS_CUSTOMIZED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_WINDOW_RATIOS_CUSTOMIZED, value).apply()
        }

    var cardRatios: FloatArray
        get() {
            val raw = preferences.getString(KEY_CARD_RATIOS, null)
            val values = raw?.split(',')?.mapNotNull { it.toFloatOrNull() }.orEmpty()
            return if (values.isNotEmpty() && values.all { it > 0f }) {
                normalize(values.toFloatArray(), values.size)
            } else {
                FloatArray(windowCount) { 1f / windowCount }
            }
        }
        set(value) {
            if (value.isEmpty()) return
            val normalized = normalize(value, value.size)
            preferences.edit()
                .putString(KEY_CARD_RATIOS, normalized.joinToString(","))
                .apply()
        }

    /**
     * [cardRatios] 对应的窗口板横屏可用高度（px）。
     *
     * <p>窗口宽度比例以“可用宽度 × 高度比例”为基准，窗口实际宽高比还取决于
     * 窗口板可用高度。记录该基准高度后，状态栏高度调整导致窗口板高度变化时可以
     * 等比换算出新的宽度比例，避免窗口变矮而宽度不变产生上下黑边。</p>
     */
    var cardRatiosReferenceHeight: Int
        get() = preferences.getInt(KEY_CARD_RATIOS_REFERENCE_HEIGHT, 0).coerceAtLeast(0)
        set(value) {
            preferences.edit()
                .putInt(KEY_CARD_RATIOS_REFERENCE_HEIGHT, value.coerceAtLeast(0))
                .apply()
        }

    /**
     * [cardRatiosReferenceHeight] 对应的布局数据版本。
     *
     * <p>旧版本没有记录基准高度 / 旧比例可能与当前窗口板高度不匹配，版本低于
     * [CARD_RATIOS_LAYOUT_VERSION] 时忽略旧基准高度并在首次布局重新校准 / 迁移。</p>
     */
    var cardRatiosLayoutVersion: Int
        get() = preferences.getInt(KEY_CARD_RATIOS_LAYOUT_VERSION, 0)
        set(value) {
            preferences.edit()
                .putInt(KEY_CARD_RATIOS_LAYOUT_VERSION, value)
                .apply()
        }

    var bottomBarWidthDp: Int
        get() = preferences.getInt(KEY_BOTTOM_BAR_WIDTH, DEFAULT_BOTTOM_BAR_WIDTH)
            .coerceIn(MIN_BOTTOM_BAR_WIDTH, MAX_BOTTOM_BAR_WIDTH)
        set(value) {
            preferences.edit()
                .putInt(
                    KEY_BOTTOM_BAR_WIDTH,
                    value.coerceIn(MIN_BOTTOM_BAR_WIDTH, MAX_BOTTOM_BAR_WIDTH)
                )
                .apply()
        }

    /**
     * 所有窗口的高度占窗口板可用高度的比例。
     * 调节后所有窗口按同一比例缩放宽高，并作为以后打开窗口的默认高度持久化。
     */
    var windowHeightRatio: Float
        get() = preferences.getFloat(
            KEY_WINDOW_HEIGHT_RATIO,
            WindowLayoutSpec.DEFAULT_HEIGHT_RATIO
        ).coerceIn(
            WindowLayoutSpec.MIN_HEIGHT_RATIO,
            WindowLayoutSpec.MAX_HEIGHT_RATIO
        )
        set(value) {
            preferences.edit()
                .putFloat(
                    KEY_WINDOW_HEIGHT_RATIO,
                    value.coerceIn(
                        WindowLayoutSpec.MIN_HEIGHT_RATIO,
                        WindowLayoutSpec.MAX_HEIGHT_RATIO
                    )
                )
                .apply()
        }

    /**
     * 竖屏窗口高度占可用高度的比例；0 表示“自动”，即保持横屏的窗口大小。
     * 竖屏单独缓存，避免调整竖屏高度时覆盖横屏的比例。
     */
    var portraitWindowHeightRatio: Float
        get() = preferences.getFloat(KEY_PORTRAIT_WINDOW_HEIGHT_RATIO, 0f)
            .takeIf { it > 0f }
            ?.coerceIn(
                WindowLayoutSpec.MIN_HEIGHT_RATIO,
                WindowLayoutSpec.MAX_HEIGHT_RATIO
            )
            ?: 0f
        set(value) {
            if (value <= 0f) {
                preferences.edit().remove(KEY_PORTRAIT_WINDOW_HEIGHT_RATIO).apply()
            } else {
                preferences.edit()
                    .putFloat(
                        KEY_PORTRAIT_WINDOW_HEIGHT_RATIO,
                        value.coerceIn(
                            WindowLayoutSpec.MIN_HEIGHT_RATIO,
                            WindowLayoutSpec.MAX_HEIGHT_RATIO
                        )
                    )
                    .apply()
            }
        }

    /** 色板中选择的原始值；COLOR_DEFAULT 表示使用默认颜色。 */
    var dockBackgroundColorChoice: Int
        get() = preferences.getInt(KEY_DOCK_BACKGROUND_COLOR, COLOR_DEFAULT)
        set(value) {
            preferences.edit().putInt(KEY_DOCK_BACKGROUND_COLOR, value).apply()
        }

    var dockBackgroundColor: Int
        get() = dockBackgroundColorChoice.takeUnless { it == COLOR_DEFAULT }
            ?: DEFAULT_DOCK_BACKGROUND_COLOR
        set(value) {
            dockBackgroundColorChoice = value
        }

    var dockBackgroundAlpha: Int
        get() = preferences.getInt(KEY_DOCK_BACKGROUND_ALPHA, DEFAULT_DOCK_BACKGROUND_ALPHA)
            .coerceIn(0, MAX_DOCK_BACKGROUND_ALPHA)
        set(value) {
            preferences.edit()
                .putInt(
                    KEY_DOCK_BACKGROUND_ALPHA,
                    value.coerceIn(0, MAX_DOCK_BACKGROUND_ALPHA)
                )
                .apply()
        }

    var dockIconBackgroundColorChoice: Int
        get() = preferences.getInt(KEY_DOCK_ICON_BACKGROUND_COLOR, COLOR_DEFAULT)
        set(value) {
            preferences.edit().putInt(KEY_DOCK_ICON_BACKGROUND_COLOR, value).apply()
        }

    var dockIconBackgroundColor: Int
        get() = dockIconBackgroundColorChoice.takeUnless { it == COLOR_DEFAULT }
            ?: DEFAULT_DOCK_ICON_BACKGROUND_COLOR
        set(value) {
            dockIconBackgroundColorChoice = value
        }

    var deviceUUID: String?
        get() = preferences.getString(KEY_DEVICE_UUID, null)
        set(value) {
            preferences.edit().putString(KEY_DEVICE_UUID, value).apply()
        }

    var dockIconColorChoice: Int
        get() = preferences.getInt(KEY_DOCK_ICON_COLOR, COLOR_DEFAULT)
        set(value) {
            preferences.edit().putInt(KEY_DOCK_ICON_COLOR, value).apply()
        }

    var dockIconColor: Int
        get() = dockIconColorChoice.takeUnless { it == COLOR_DEFAULT }
            ?: DEFAULT_DOCK_ICON_COLOR
        set(value) {
            dockIconColorChoice = value
        }

    var topBarVisible: Boolean
        get() = preferences.getBoolean(KEY_TOP_BAR_VISIBLE, true)
        set(value) {
            preferences.edit().putBoolean(KEY_TOP_BAR_VISIBLE, value).apply()
        }

    var topBarHeightDp: Int
        get() = preferences.getInt(KEY_TOP_BAR_HEIGHT, DEFAULT_TOP_BAR_HEIGHT)
            .coerceIn(MIN_TOP_BAR_HEIGHT, MAX_TOP_BAR_HEIGHT)
        set(value) {
            preferences.edit()
                .putInt(
                    KEY_TOP_BAR_HEIGHT,
                    value.coerceIn(MIN_TOP_BAR_HEIGHT, MAX_TOP_BAR_HEIGHT)
                )
                .apply()
        }

    var topBarColorStyle: Int
        get() = preferences.getInt(KEY_TOP_BAR_COLOR_STYLE, TOP_BAR_STYLE_LIGHT)
            .coerceIn(TOP_BAR_STYLE_AUTO, TOP_BAR_STYLE_LIGHT)
        set(value) {
            preferences.edit()
                .putInt(
                    KEY_TOP_BAR_COLOR_STYLE,
                    value.coerceIn(TOP_BAR_STYLE_AUTO, TOP_BAR_STYLE_LIGHT)
                )
                .apply()
        }

    var topBarBackgroundColor: Int
        get() = preferences.getInt(KEY_TOP_BAR_BACKGROUND_COLOR, Color.TRANSPARENT)
        set(value) {
            preferences.edit().putInt(KEY_TOP_BAR_BACKGROUND_COLOR, value).apply()
        }

    var topBarBackgroundAlpha: Int
        get() = preferences.getInt(KEY_TOP_BAR_BACKGROUND_ALPHA, DEFAULT_TOP_BAR_BACKGROUND_ALPHA)
            .coerceIn(0, 255)
        set(value) {
            preferences.edit()
                .putInt(KEY_TOP_BAR_BACKGROUND_ALPHA, value.coerceIn(0, 255))
                .apply()
        }

    // ------------------------------------------------ 状态栏可选显示内容
    // 时间、电量、WiFi、蓝牙、GPS、移动网络固定显示，不需要开关。
    // 以下内容默认显示（日期默认隐藏），隐藏后对应数据不再定时刷新。

    /** 是否显示日期；默认不显示。 */
    var topBarShowDate: Boolean
        get() = preferences.getBoolean(KEY_TOP_BAR_SHOW_DATE, false)
        set(value) {
            preferences.edit().putBoolean(KEY_TOP_BAR_SHOW_DATE, value).apply()
        }

    var topBarShowWeather: Boolean
        get() = preferences.getBoolean(KEY_TOP_BAR_SHOW_WEATHER, true)
        set(value) {
            preferences.edit().putBoolean(KEY_TOP_BAR_SHOW_WEATHER, value).apply()
        }

    /** 总距离（巡航里程）。 */
    var topBarShowDistance: Boolean
        get() = preferences.getBoolean(KEY_TOP_BAR_SHOW_DISTANCE, true)
        set(value) {
            preferences.edit().putBoolean(KEY_TOP_BAR_SHOW_DISTANCE, value).apply()
        }

    /** 当前时速。 */
    var topBarShowSpeed: Boolean
        get() = preferences.getBoolean(KEY_TOP_BAR_SHOW_SPEED, true)
        set(value) {
            preferences.edit().putBoolean(KEY_TOP_BAR_SHOW_SPEED, value).apply()
        }

    /** 红绿灯灯态与距离。 */
    var topBarShowTrafficLight: Boolean
        get() = preferences.getBoolean(KEY_TOP_BAR_SHOW_TRAFFIC_LIGHT, true)
        set(value) {
            preferences.edit().putBoolean(KEY_TOP_BAR_SHOW_TRAFFIC_LIGHT, value).apply()
        }

    var topBarShowCpu: Boolean
        get() = preferences.getBoolean(KEY_TOP_BAR_SHOW_CPU, true)
        set(value) {
            preferences.edit().putBoolean(KEY_TOP_BAR_SHOW_CPU, value).apply()
        }

    var topBarShowMemory: Boolean
        get() = preferences.getBoolean(KEY_TOP_BAR_SHOW_MEMORY, true)
        set(value) {
            preferences.edit().putBoolean(KEY_TOP_BAR_SHOW_MEMORY, value).apply()
        }

    var topBarShowTemperature: Boolean
        get() = preferences.getBoolean(KEY_TOP_BAR_SHOW_TEMPERATURE, true)
        set(value) {
            preferences.edit().putBoolean(KEY_TOP_BAR_SHOW_TEMPERATURE, value).apply()
        }

    var privacyAgreed: Boolean
        get() = preferences.getBoolean(KEY_PRIVACY_AGREED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_PRIVACY_AGREED, value).apply()
        }

    /** 首次启动权限引导是否已经全部完成。 */
    var permissionGuideCompleted: Boolean
        get() = preferences.getBoolean(KEY_PERMISSION_GUIDE_COMPLETED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_PERMISSION_GUIDE_COMPLETED, value).apply()
        }

    /**
     * 用户是否已经成功使用过三指左右滑动窗口板。
     * 为 true 后不再展示“三指左右滑动可移动窗口位置”的引导提示。
     */
    var threeFingerScrollGuideDone: Boolean
        get() = preferences.getBoolean(KEY_THREE_FINGER_SCROLL_GUIDE_DONE, false)
        set(value) {
            preferences.edit().putBoolean(KEY_THREE_FINGER_SCROLL_GUIDE_DONE, value).apply()
        }

    /** 红绿灯领航 native SDK 授权 key，来自服务端配置。 */
    var trafficLightKey: String
        get() = preferences.getString(KEY_TRAFFIC_LIGHT_KEY, "").orEmpty()
        set(value) {
            preferences.edit().putString(KEY_TRAFFIC_LIGHT_KEY, value).apply()
        }

    /** 服务端 activeTraffic 返回的设备 ID。 */
    var trafficLightDeviceId: Long
        get() = preferences.getLong(KEY_TRAFFIC_LIGHT_DEVICE_ID, 0L)
        set(value) {
            preferences.edit().putLong(KEY_TRAFFIC_LIGHT_DEVICE_ID, value).apply()
        }

    /** 红绿灯服务过期时间（毫秒时间戳）。 */
    var trafficLightExpireTime: Long
        get() = preferences.getLong(KEY_TRAFFIC_LIGHT_EXPIRE_TIME, 0L)
        set(value) {
            preferences.edit().putLong(KEY_TRAFFIC_LIGHT_EXPIRE_TIME, value).apply()
        }

    /**
     * 调试版测试服务器地址（IP 或完整 baseUrl）。
     * 仅 BuildConfig.DEBUG 下参与接口地址解析；release 版本始终使用正式服务器。
     */
    var testServerAddress: String
        get() = preferences.getString(KEY_TEST_SERVER_ADDRESS, "").orEmpty()
        set(value) {
            preferences.edit().putString(KEY_TEST_SERVER_ADDRESS, value.trim()).apply()
        }

    var lastUpdateCheckAt: Long
        get() = preferences.getLong(KEY_LAST_UPDATE_CHECK, 0L)
        set(value) {
            preferences.edit().putLong(KEY_LAST_UPDATE_CHECK, value).apply()
        }

    // ---------------------------------------------------------------- 桌面悬浮球

    /** 悬浮球位置（窗口左上角坐标）；返回 null 表示尚未拖动过，使用默认位置。 */
    fun floatingBubblePosition(): Pair<Int, Int>? {
        val x = preferences.getInt(KEY_FLOATING_BUBBLE_X, POSITION_UNSET)
        val y = preferences.getInt(KEY_FLOATING_BUBBLE_Y, POSITION_UNSET)
        if (x == POSITION_UNSET || y == POSITION_UNSET) return null
        return x to y
    }

    fun setFloatingBubblePosition(x: Int, y: Int) {
        preferences.edit()
            .putInt(KEY_FLOATING_BUBBLE_X, x)
            .putInt(KEY_FLOATING_BUBBLE_Y, y)
            .apply()
    }

    /** 用户点击“稍后更新”时忽略的版本号；服务端发布更高版本后会再次提示。 */
    var ignoredUpdateVersion: Long
        get() = runCatching {
            preferences.getLong(KEY_IGNORED_UPDATE_VERSION, 0L)
        }.getOrElse {
            // 兼容旧版本按 Int 存储的忽略版本号。
            preferences.getInt(KEY_IGNORED_UPDATE_VERSION, 0).toLong()
        }
        set(value) {
            preferences.edit().putLong(KEY_IGNORED_UPDATE_VERSION, value).apply()
        }

    var orderAssistantEnabled: Boolean
        get() = preferences.getBoolean(KEY_ORDER_ASSISTANT_ENABLED, true)
        set(value) {
            preferences.edit().putBoolean(KEY_ORDER_ASSISTANT_ENABLED, value).apply()
        }

    var orderAssistantAutoManage: Boolean
        get() = preferences.getBoolean(KEY_ORDER_ASSISTANT_AUTO_MANAGE, true)
        set(value) {
            preferences.edit().putBoolean(KEY_ORDER_ASSISTANT_AUTO_MANAGE, value).apply()
        }

    var orderAssistantTopTipStyle: Int
        get() = preferences.getInt(KEY_ORDER_ASSISTANT_TOP_TIP_STYLE, 0).coerceIn(0, 2)
        set(value) {
            preferences.edit()
                .putInt(KEY_ORDER_ASSISTANT_TOP_TIP_STYLE, value.coerceIn(0, 2))
                .apply()
        }

    /** 语音助手（“小伴小伴”语音唤醒）。 */
    var voiceAssistantEnabled: Boolean
        get() = preferences.getBoolean(KEY_VOICE_ASSISTANT_ENABLED, true)
        set(value) {
            preferences.edit().putBoolean(KEY_VOICE_ASSISTANT_ENABLED, value).apply()
        }

    /** 自定义唤醒词；默认“小伴小伴”。保存时已去除空格和标点。 */
    var voiceAssistantWakeWord: String
        get() = preferences.getString(KEY_VOICE_ASSISTANT_WAKE_WORD, "")
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_VOICE_ASSISTANT_WAKE_WORD
        set(value) {
            preferences.edit().putString(KEY_VOICE_ASSISTANT_WAKE_WORD, value.trim()).apply()
        }

    /** 唤醒灵敏度，1（稳健）～ 5（灵敏），默认 3。 */
    var voiceAssistantWakeSensitivity: Int
        get() = preferences.getInt(
            KEY_VOICE_ASSISTANT_WAKE_SENSITIVITY,
            DEFAULT_VOICE_ASSISTANT_SENSITIVITY
        )
            .coerceIn(MIN_VOICE_ASSISTANT_SENSITIVITY, MAX_VOICE_ASSISTANT_SENSITIVITY)
        set(value) {
            preferences.edit()
                .putInt(
                    KEY_VOICE_ASSISTANT_WAKE_SENSITIVITY,
                    value.coerceIn(
                        MIN_VOICE_ASSISTANT_SENSITIVITY,
                        MAX_VOICE_ASSISTANT_SENSITIVITY
                    )
                )
                .apply()
        }

    /** 最近一次解析到的城市，用于航班 / 列车信息查询在定位失败时兜底。 */
    var lastKnownCity: String
        get() = preferences.getString(KEY_LAST_KNOWN_CITY, "")?.trim().orEmpty()
        set(value) {
            preferences.edit().putString(KEY_LAST_KNOWN_CITY, value.trim()).apply()
        }

    /** 是否播报上车欢迎语；默认开启。 */
    var orderAssistantWelcomeEnabled: Boolean
        get() = preferences.getBoolean(KEY_ORDER_ASSISTANT_WELCOME_ENABLED, true)
        set(value) {
            preferences.edit().putBoolean(KEY_ORDER_ASSISTANT_WELCOME_ENABLED, value).apply()
        }

    var orderAssistantWelcomeText: String
        get() = preferences.getString(
            KEY_ORDER_ASSISTANT_WELCOME_TEXT,
            DEFAULT_ORDER_ASSISTANT_WELCOME_TEXT
        ) ?: DEFAULT_ORDER_ASSISTANT_WELCOME_TEXT
        set(value) {
            preferences.edit().putString(KEY_ORDER_ASSISTANT_WELCOME_TEXT, value).apply()
        }

    var orderAssistantTeachShown: Boolean
        get() = preferences.getBoolean(KEY_ORDER_ASSISTANT_TEACH_SHOWN, false)
        set(value) {
            preferences.edit().putBoolean(KEY_ORDER_ASSISTANT_TEACH_SHOWN, value).apply()
        }

    fun orderAssistantDisabledPackages(): Set<String> {
        val raw = preferences.getString(
            KEY_ORDER_ASSISTANT_DISABLED_PACKAGES,
            null
        ) ?: return emptySet()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun setOrderAssistantDisabledPackages(packages: Set<String>) {
        preferences.edit()
            .putString(
                KEY_ORDER_ASSISTANT_DISABLED_PACKAGES,
                packages.filter { it.isNotBlank() }.joinToString(",")
            )
            .apply()
    }

    fun windowPackage(index: Int): String? =
        preferences.getString(KEY_WINDOW_PACKAGE_PREFIX + index, null)

    fun setWindowPackage(index: Int, packageName: String?) {
        preferences.edit()
            .putString(KEY_WINDOW_PACKAGE_PREFIX + index, packageName)
            .apply()
    }

    /**
     * 每个 APP 单独记忆窗口宽度比例（宽度 / 窗口区域总宽度）。
     * 只按包名保存，与窗口位置 index、displayId 无关。
     */
    fun windowWidthRatio(packageName: String): Float? {
        if (packageName.isBlank()) return null
        val value = preferences.getFloat(KEY_WINDOW_WIDTH_RATIO_PREFIX + packageName, -1f)
        return value.takeIf { it > 0f }
    }

    fun setWindowWidthRatio(packageName: String, ratio: Float?) {
        if (packageName.isBlank()) return
        val key = KEY_WINDOW_WIDTH_RATIO_PREFIX + packageName
        val editor = preferences.edit()
        if (ratio == null || ratio <= 0f || !ratio.isFinite()) {
            editor.remove(key)
        } else {
            editor.putFloat(key, ratio)
        }
        editor.apply()
    }

    /** 窗口板可用高度变化时，按同一比例换算所有按 APP 缓存的宽度比例。 */
    fun scaleWindowWidthRatios(factor: Float) {
        if (!factor.isFinite() || factor <= 0f || abs(factor - 1f) < 0.0001f) return
        val editor = preferences.edit()
        var changed = false
        preferences.all.forEach { (key, value) ->
            if (key.startsWith(KEY_WINDOW_WIDTH_RATIO_PREFIX) && value is Float && value > 0f) {
                editor.putFloat(key, (value * factor).coerceAtLeast(0.02f))
                changed = true
            }
        }
        if (changed) editor.apply()
    }

    /** 清空按 APP 缓存的窗口宽度比例，用于旧版本数据迁移 / 分辨率重新配置。 */
    fun clearWindowWidthRatios() {
        val editor = preferences.edit()
        var changed = false
        preferences.all.keys.forEach { key ->
            if (key.startsWith(KEY_WINDOW_WIDTH_RATIO_PREFIX)) {
                editor.remove(key)
                changed = true
            }
        }
        if (changed) editor.apply()
    }

    fun commonApp(index: Int): String? =
        preferences.getString(KEY_COMMON_APP_PREFIX + index, null)

    fun setCommonApp(index: Int, packageName: String?) {
        preferences.edit()
            .putString(KEY_COMMON_APP_PREFIX + index, packageName)
            .apply()
    }

    fun commonApps(): List<String> = (0 until COMMON_APP_COUNT).mapNotNull { commonApp(it) }

    /** 快捷启动 APP 最多保存 10 个，桌面按可用高度只展示前面若干个。 */
    fun quickLaunchApps(): List<String> =
        (0 until QUICK_LAUNCH_APP_COUNT).mapNotNull { commonApp(it) }

    fun recentApps(): List<String> {
        val raw = preferences.getString(KEY_RECENT_APPS, null) ?: return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun pushRecentApp(packageName: String) {
        val updated = (listOf(packageName) + recentApps())
            .distinct()
            .take(MAX_RECENT_APPS)
        preferences.edit().putString(KEY_RECENT_APPS, updated.joinToString(",")).apply()
    }

    fun clearCommonApps() {
        val editor = preferences.edit()
        repeat(QUICK_LAUNCH_APP_COUNT) { editor.remove(KEY_COMMON_APP_PREFIX + it) }
        editor.apply()
    }

    fun clearBackground() {
        preferences.edit()
            .remove(KEY_BACKGROUND_URI)
            .remove(KEY_BACKGROUND_TYPE)
            .apply()
    }

    private fun normalize(values: FloatArray, count: Int): FloatArray {
        val fallback = 1f / count.coerceAtLeast(1)
        val safe = FloatArray(count) { index ->
            values.getOrElse(index) { fallback }.coerceAtLeast(0.05f)
        }
        return safe
    }

    enum class BackgroundType {
        IMAGE,
        VIDEO
    }

    companion object {
        private const val PREFS_NAME = "my_car_desk"
        private const val KEY_EYE_CARE_ENABLED = "eye_care_enabled"
        private const val KEY_EYE_CARE_INTENSITY = "eye_care_intensity"
        private const val KEY_EYE_CARE_AUTO_TIME_ENABLED = "eye_care_auto_time_enabled"
        private const val KEY_EYE_CARE_SUNRISE_TIME = "eye_care_sunrise_time"
        private const val KEY_EYE_CARE_SUNSET_TIME = "eye_care_sunset_time"

        const val DEFAULT_EYE_CARE_INTENSITY = 40
        const val DEFAULT_EYE_CARE_SUNRISE_TIME = "07:00"
        const val DEFAULT_EYE_CARE_SUNSET_TIME = "18:00"
        private const val KEY_WINDOW_RESOLUTION_WIDTH = "window_resolution_width"
        private const val KEY_WINDOW_RESOLUTION_HEIGHT = "window_resolution_height"
        private const val KEY_WINDOW_RESOLUTION_DPI = "window_resolution_dpi"
        const val DEFAULT_WINDOW_RESOLUTION_WIDTH = 1080
        const val DEFAULT_WINDOW_RESOLUTION_HEIGHT = 2400
        const val DEFAULT_WINDOW_RESOLUTION_DPI = 500
        val WINDOW_RESOLUTION_OPTIONS: Array<IntArray> = arrayOf(
            intArrayOf(1272, 2768),
            intArrayOf(1080, 2400),
            intArrayOf(1080, 1920)
        )
        val WINDOW_DPI_OPTIONS: IntArray = intArrayOf(400, 450, 500, 550, 600)

        /** 当前分辨率下的推荐 DPI，使逻辑宽高保持在主流手机视口范围。 */
        fun recommendedWindowDpi(width: Int, height: Int): Int = when {
            width == 1272 && height == 2768 -> 500
            width == 1080 && height == 2400 -> 450
            width == 1080 && height == 1920 -> 450
            else -> DEFAULT_WINDOW_RESOLUTION_DPI
        }

        /**
         * 校验分辨率 + DPI 组合是否适合作为主流手机窗口视口。
         *
         * 虚拟屏里的 APP 看到的逻辑尺寸 = 像素宽高 × 160 / DPI。
         * 很多页面按 360dp 作为最小设计宽度（例如滴滴接单页），
         * 逻辑宽度小于 360dp 会出现右侧卡片 / 文本被截断；
         * 高度低于 600dp 或宽度超过 480dp 也会让固定尺寸页面显示异常。
         */
        fun isWindowResolutionSupportedDpi(width: Int, height: Int, dpi: Int): Boolean {
            if (width <= 0 || height <= 0 || dpi <= 0) return false
            val widthDp = width * 160f / dpi
            val heightDp = height * 160f / dpi
            return widthDp in 360f..480f && heightDp in 600f..1100f
        }

        private const val KEY_BACKGROUND_URI = "background_uri"
        private const val KEY_BACKGROUND_TYPE = "background_type"
        private const val KEY_CARD_RATIOS = "card_ratios"
        private const val KEY_WINDOW_COUNT = "window_count"
        private const val KEY_WINDOW_RATIOS_CUSTOMIZED = "window_ratios_customized"
        private const val KEY_BOTTOM_BAR_WIDTH = "bottom_bar_width_dp"
        private const val KEY_WINDOW_HEIGHT_RATIO = "window_height_ratio"
        private const val KEY_PORTRAIT_WINDOW_HEIGHT_RATIO = "portrait_window_height_ratio"
        private const val KEY_DOCK_BACKGROUND_COLOR = "dock_background_color"
        private const val KEY_DOCK_BACKGROUND_ALPHA = "dock_background_alpha"
        private const val KEY_DOCK_ICON_BACKGROUND_COLOR = "dock_icon_background_color"
        private const val KEY_DOCK_ICON_COLOR = "dock_icon_color"
        private const val KEY_TOP_BAR_VISIBLE = "top_bar_visible"
        private const val KEY_TOP_BAR_HEIGHT = "top_bar_height_dp"
        private const val KEY_TOP_BAR_COLOR_STYLE = "top_bar_color_style"
        private const val KEY_TOP_BAR_BACKGROUND_COLOR = "top_bar_background_color"
        private const val KEY_TOP_BAR_BACKGROUND_ALPHA = "top_bar_background_alpha"
        private const val KEY_TOP_BAR_SHOW_DATE = "top_bar_show_date"
        private const val KEY_TOP_BAR_SHOW_WEATHER = "top_bar_show_weather"
        private const val KEY_TOP_BAR_SHOW_DISTANCE = "top_bar_show_distance"
        private const val KEY_TOP_BAR_SHOW_SPEED = "top_bar_show_speed"
        private const val KEY_TOP_BAR_SHOW_TRAFFIC_LIGHT = "top_bar_show_traffic_light"
        private const val KEY_TOP_BAR_SHOW_CPU = "top_bar_show_cpu"
        private const val KEY_TOP_BAR_SHOW_MEMORY = "top_bar_show_memory"
        private const val KEY_TOP_BAR_SHOW_TEMPERATURE = "top_bar_show_temperature"
        private const val KEY_LAST_UPDATE_CHECK = "last_update_check_at"
        private const val KEY_IGNORED_UPDATE_VERSION = "ignored_update_version"
        private const val KEY_FLOATING_BUBBLE_X = "floating_bubble_x"
        private const val KEY_FLOATING_BUBBLE_Y = "floating_bubble_y"
        private const val POSITION_UNSET = Int.MIN_VALUE
        private const val KEY_PRIVACY_AGREED = "privacy_agreed"
        private const val KEY_PERMISSION_GUIDE_COMPLETED = "permission_guide_completed"
        private const val KEY_THREE_FINGER_SCROLL_GUIDE_DONE = "three_finger_scroll_guide_done"
        private const val KEY_TRAFFIC_LIGHT_KEY = "traffic_light_key"
        private const val KEY_TRAFFIC_LIGHT_DEVICE_ID = "traffic_light_device_id"
        private const val KEY_TRAFFIC_LIGHT_EXPIRE_TIME = "traffic_light_expire_time"
        private const val KEY_TEST_SERVER_ADDRESS = "test_server_address"
        private const val KEY_ORDER_ASSISTANT_ENABLED = "order_assistant_enabled"
        private const val KEY_ORDER_ASSISTANT_AUTO_MANAGE = "order_assistant_auto_manage"
        private const val KEY_ORDER_ASSISTANT_NEW_ORDER_TTS = "order_assistant_new_order_tts"
        private const val KEY_ORDER_ASSISTANT_TOP_TIP_STYLE = "order_assistant_top_tip_style"
        private const val KEY_ORDER_ASSISTANT_WELCOME_ENABLED = "order_assistant_welcome_enabled"
        private const val KEY_ORDER_ASSISTANT_WELCOME_TEXT = "order_assistant_welcome_text"
        private const val KEY_ORDER_ASSISTANT_TEACH_SHOWN = "order_assistant_teach_shown"
        private const val KEY_ORDER_ASSISTANT_DISABLED_PACKAGES =
            "order_assistant_disabled_packages"
        private const val KEY_VOICE_ASSISTANT_ENABLED = "voice_assistant_enabled"
        private const val KEY_LAST_KNOWN_CITY = "last_known_city"
        private const val KEY_VOICE_ASSISTANT_WAKE_WORD = "voice_assistant_wake_word"
        private const val KEY_VOICE_ASSISTANT_WAKE_SENSITIVITY =
            "voice_assistant_wake_sensitivity"

        const val DEFAULT_VOICE_ASSISTANT_WAKE_WORD = "小伴小伴"
        const val DEFAULT_VOICE_ASSISTANT_SENSITIVITY = 3
        const val MIN_VOICE_ASSISTANT_SENSITIVITY = 1
        const val MAX_VOICE_ASSISTANT_SENSITIVITY = 5

        private const val KEY_DEVICE_UUID = "device_uuid"

        const val DEFAULT_ORDER_ASSISTANT_WELCOME_TEXT =
            "欢迎您乘坐，为了您的安全，请系好安全带"
        private const val KEY_WINDOW_PACKAGE_PREFIX = "window_package_"
        private const val KEY_WINDOW_WIDTH_RATIO_PREFIX = "window_width_ratio_"
        private const val KEY_CARD_RATIOS_REFERENCE_HEIGHT = "card_ratios_reference_height"
        private const val KEY_CARD_RATIOS_LAYOUT_VERSION = "card_ratios_layout_version"

        /** 窗口宽度比例按基准高度换算的布局数据版本。 */
        const val CARD_RATIOS_LAYOUT_VERSION = 3
        private const val KEY_COMMON_APP_PREFIX = "common_app_"
        private const val KEY_RECENT_APPS = "recent_apps"
        const val COMMON_APP_COUNT = 5

        /** 快捷启动 APP 选择上限，桌面按剩余高度动态展示前面的若干个。 */
        const val QUICK_LAUNCH_APP_COUNT = 10
        private const val MAX_RECENT_APPS = 12

        const val DEFAULT_WINDOW_COUNT = 3
        const val MIN_WINDOW_COUNT = 3
        const val MIN_BOTTOM_BAR_WIDTH = 50
        const val MAX_BOTTOM_BAR_WIDTH = 70
        const val DEFAULT_BOTTOM_BAR_WIDTH = 60

        /** 色板默认项：实际渲染时映射为各组默认颜色。 */
        const val COLOR_DEFAULT = Int.MIN_VALUE

        const val DEFAULT_DOCK_BACKGROUND_COLOR = Color.BLACK
        const val DEFAULT_DOCK_BACKGROUND_ALPHA = 60

        /** 磨砂玻璃蒙层上限，数值越大背景越不透明、模糊越弱。 */
        const val MAX_DOCK_BACKGROUND_ALPHA = 110
        const val DEFAULT_DOCK_ICON_BACKGROUND_COLOR = 0xFF6C5CE7.toInt()
        const val DEFAULT_DOCK_ICON_COLOR = Color.WHITE
        const val MIN_TOP_BAR_HEIGHT = 20
        const val MAX_TOP_BAR_HEIGHT = 45
        const val DEFAULT_TOP_BAR_HEIGHT = 30
        const val TOP_BAR_STYLE_AUTO = 0
        const val TOP_BAR_STYLE_DARK = 1
        const val TOP_BAR_STYLE_LIGHT = 2
        const val DEFAULT_TOP_BAR_BACKGROUND_ALPHA = 64
    }
}
