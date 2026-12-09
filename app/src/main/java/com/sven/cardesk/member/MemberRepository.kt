package com.sven.cardesk.member

import android.content.Context
import android.provider.Settings
import com.google.gson.Gson
import com.sven.cardesk.account.AppConfig
import com.sven.cardesk.account.AuthExpiredHandler
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.orderassistant.OrderTextRules
import com.sven.cardesk.utils.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object MemberRepository {

    private val gson = Gson()

    private const val CONFIG_CACHE_PREFS = "cardesk_config_cache"
    private const val CONFIG_CACHE_KEY_PREFIX = "config_json_"

    /** 每次调用重新创建，保证用户切换测试服务器后立即生效。 */
    private fun api(): MemberApi = MemberApi.create()

    private fun phoneId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()

    /**
     * 拉取会员状态并写入本地缓存。
     * 返回 null 表示未登录、网络失败或服务端未返回有效数据。
     */
    suspend fun refresh(context: Context): MemberInfo? = withContext(Dispatchers.IO) {
        val token = LoginStore.token(context)
        val userName = LoginStore.userName(context)
        if (token.isNullOrBlank() || userName.isNullOrBlank()) {
            AppLog.logW("MemberRepository 刷新会员信息跳过：未登录")
            return@withContext null
        }
        val envelope = runCatching {
            api().checkMember(
                token = token,
                request = MemberCheckRequest(
                    userName = userName,
                    phoneId = phoneId(context)
                )
            )
        }.onFailure {
            AppLog.logW("MemberRepository 刷新会员信息失败：${it.message}")
        }.getOrNull()
        val info = envelope?.takeIf { it.code == 200 }?.data
        if (info == null) {
            AppLog.logW("MemberRepository 刷新会员信息无效：code=${envelope?.code} msg=${envelope?.msg}")
            return@withContext null
        }
        // 同一账号仅允许一台设备登录：当前 phoneId 与服务端绑定的设备不一致时退出登录。
        if (info.bindStatus != 0) {
            AppLog.logW(
                "MemberRepository 检测到账号在其他设备登录：bindStatus=${info.bindStatus}"
            )
            AuthExpiredHandler.handleDeviceConflict()
            return@withContext null
        }
        MemberStore.save(context, info)
        AppLog.logI("MemberRepository 会员信息已更新：memberTime=${info.memberTime} payStatus=${info.payStatus}")
        info
    }

    /**
     * 通知服务端退出登录（删除 token）。
     * 本地登录态由调用方先行清理，服务端调用失败不影响退出结果。
     */
    suspend fun logout(token: String, userName: String): Boolean = withContext(Dispatchers.IO) {
        if (token.isBlank() || userName.isBlank()) {
            return@withContext true
        }
        val envelope = runCatching {
            api().logout(token = token, request = LogoutRequest(userName = userName))
        }.onFailure {
            AppLog.logW("MemberRepository 退出登录请求失败：${it.message}")
        }.getOrNull()
        val success = envelope?.code == 200
        if (success) {
            AppLog.logI("MemberRepository 服务端退出登录成功")
        } else {
            AppLog.logW("MemberRepository 服务端退出登录失败：code=${envelope?.code} msg=${envelope?.msg}")
        }
        success
    }

    /**
     * 注销账号：服务端将账号标记为注销并删除当前 token。
     * 本地登录态由调用方在成功后清理。
     */
    suspend fun deleteAccount(context: Context): Boolean = withContext(Dispatchers.IO) {
        val token = LoginStore.token(context)
        val userName = LoginStore.userName(context)
        if (token.isNullOrBlank() || userName.isNullOrBlank()) {
            return@withContext true
        }
        val envelope = runCatching {
            api().deleteAccount(token = token, request = LogoutRequest(userName = userName))
        }.onFailure {
            AppLog.logW("MemberRepository 注销账号请求失败：${it.message}")
        }.getOrNull()
        val success = envelope?.code == 200
        if (success) {
            AppLog.logI("MemberRepository 注销账号成功")
        } else {
            AppLog.logW("MemberRepository 注销账号失败：code=${envelope?.code} msg=${envelope?.msg}")
        }
        success
    }

    suspend fun loadConfig(): MemberConfig? = loadConfigByKey("my_car_config")

    /**
     * 是否需要展示购买会员入口（服务端 showPayStatus=1）。
     *
     * 直接读取本地缓存的 my_car_config，避免每次打开语音助手设置都等待网络；
     * 启动检查更新 / 设置页刷新配置后会更新缓存。
     */
    fun showPayStatus(context: Context): Int {
        val json = cachedConfigJson("my_car_config") ?: return 0
        return runCatching { gson.fromJson(json, MemberConfig::class.java) }
            .onFailure {
                AppLog.logW("MemberRepository 解析 showPayStatus 失败：${it.message}")
            }
            .getOrNull()
            ?.showPayStatus
            ?: 0
    }

    /** 主动刷新配置并返回最新的 showPayStatus；网络失败时沿用本地缓存。 */
    suspend fun refreshShowPayStatus(context: Context): Int {
        val config = loadConfig()
        val status = config?.showPayStatus ?: showPayStatus(context)
        AppLog.logI("MemberRepository showPayStatus=$status")
        return status
    }

    /**
     * 会员价格配置：配置参数接口读取失败且当前使用测试服务器时，回退正式服务器。
     */
    suspend fun loadMemberConfig(): MemberConfig? =
        loadConfigByKey("my_car_config", fallbackToProduction = true)

    /**
     * 读取配置参数接口（`car/getConfigByKey`）并解析会员价格等参数。
     *
     * 参考之前会员价格的加载方式，配置结果会缓存到本地：
     * 1. 优先使用当前接口地址（调试包可能是测试服务器）；
     * 2. [fallbackToProduction] 为 true 且测试服务器不可用时，回退正式服务器的同一配置；
     * 3. 网络仍失败时使用上次成功保存的缓存，避免购买页价格直接空白。
     */
    suspend fun loadConfigByKey(
        configKey: String,
        fallbackToProduction: Boolean = false
    ): MemberConfig? = withContext(Dispatchers.IO) {
        var json = fetchConfigJson(configKey, AppConfig.LOGIN_BASE_URL)
        if (json.isNullOrBlank() && fallbackToProduction && AppConfig.isUsingTestServer) {
            AppLog.logW("MemberRepository 测试服务器配置不可用，回退正式服务器($configKey)")
            json = fetchConfigJson(configKey, AppConfig.PRODUCTION_BASE_URL)
        }
        if (json.isNullOrBlank()) {
            json = cachedConfigJson(configKey)
            if (json.isNullOrBlank()) {
                AppLog.logW("MemberRepository 配置不可用且无本地缓存($configKey)")
                return@withContext null
            }
            AppLog.logI("MemberRepository 使用本地缓存配置($configKey)")
        } else {
            cacheConfigJson(configKey, json)
        }
        val config = runCatching { gson.fromJson(json, MemberConfig::class.java) }
            .onFailure { AppLog.logW("MemberRepository 解析配置失败($configKey)：${it.message}") }
            .getOrNull()
        if (configKey == "my_car_config" && config != null) {
            applyOrderRules(config)
        }
        config
    }

    /**
     * 把后台 my_car_config 里的接单规则 / 包名列表应用到接单助手。
     * 网络配置和本地缓存都会走这里，保证启动时也能使用上次拉取到的规则。
     */
    private fun applyOrderRules(config: MemberConfig) {
        OrderTextRules.updateRulesByConfig(
            config.robotOrderRules,
            config.driverApps
        )
        AppLog.logI(
            "MemberRepository 已应用接单规则 " +
                    "rules=${config.robotOrderRules?.size ?: 0} " +
                    "packages=${config.driverApps?.size ?: 0}"
        )
    }

    /** 请求配置参数接口，返回 data 中的配置 JSON 字符串。 */
    private suspend fun fetchConfigJson(configKey: String, baseUrl: String): String? {
        val envelope = runCatching {
            MemberApi.create(baseUrl).getConfig(ConfigRequest(configKey))
        }.onFailure {
            AppLog.logW("MemberRepository 加载配置失败($configKey, $baseUrl)：${it.message}")
        }.getOrNull()
        val json = envelope?.takeIf { it.code == 200 }?.data
        if (json.isNullOrBlank()) {
            AppLog.logW(
                "MemberRepository 配置为空($configKey, $baseUrl)：" +
                        "code=${envelope?.code} msg=${envelope?.msg}"
            )
            return null
        }
        return json
    }

    private fun configCacheKey(configKey: String): String =
        CONFIG_CACHE_KEY_PREFIX + configKey

    private fun cacheConfigJson(configKey: String, json: String) {
        runCatching {
            Utils.getContext()
                .getSharedPreferences(CONFIG_CACHE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(configCacheKey(configKey), json)
                .apply()
        }.onFailure {
            AppLog.logW("MemberRepository 保存配置缓存失败($configKey)：${it.message}")
        }
    }

    private fun cachedConfigJson(configKey: String): String? = runCatching {
        Utils.getContext()
            .getSharedPreferences(CONFIG_CACHE_PREFS, Context.MODE_PRIVATE)
            .getString(configCacheKey(configKey), null)
    }.onFailure {
        AppLog.logW("MemberRepository 读取配置缓存失败($configKey)：${it.message}")
    }.getOrNull()

    suspend fun createOrder(
        context: Context,
        price: MemberPrice,
        payType: Int,
        agentStatus: Int
    ): MemberOrderData? = withContext(Dispatchers.IO) {
        val token = LoginStore.token(context)
        val userName = LoginStore.userName(context)
        val priceId = price.id
        if (token.isNullOrBlank() || userName.isNullOrBlank() || priceId.isNullOrBlank()) {
            AppLog.logW("MemberRepository 创建订单跳过：登录信息或价格为空")
            return@withContext null
        }
        val title = "车机投屏宝-" + MemberStore.priceTitle(context, price)
        val envelope = runCatching {
            api().createOrder(
                token = token,
                request = MemberOrderRequest(
                    body = title,
                    userName = userName,
                    priceId = priceId,
                    type = payType,
                    agentStatus = agentStatus
                )
            )
        }.onFailure {
            AppLog.logW("MemberRepository 创建订单失败：${it.message}")
        }.getOrNull()
        val data = envelope?.takeIf { it.code == 200 }?.data
        if (data == null) {
            AppLog.logW("MemberRepository 创建订单无效：code=${envelope?.code} msg=${envelope?.msg}")
        } else {
            AppLog.logI("MemberRepository 创建订单成功：payType=$payType priceId=$priceId")
        }
        data
    }
}
