package com.sven.cardesk.superserver

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.IBinder
import com.sven.cardesk.core.log.AppLog

/**
 * 独立 SuperServer APP（com.sven.cardesk.superserver）绑定客户端。
 *
 * <p>SuperServer APP 由设备厂商使用系统签名，预置到 /system/priv-app/；
 * 业务 APP 使用自己的签名单独打包 / 升级，通过显式 ComponentName 绑定
 * [SuperServerConstants.SUPERSERVER_SERVICE_CLASS] 拿到 IMySuperServer Binder。
 * 业务 APP 侧只信任同时满足以下条件的 SuperServer：</p>
 * <ul>
 *   <li>包名固定为 com.sven.cardesk.superserver；</li>
 *   <li>与系统 android 包签名一致（平台签名 / 厂商系统签名）；</li>
 *   <li>声明了导出 Service。</li>
 * </ul>
 */
internal object SuperServerAppClient {

    private const val TAG = "SuperServerAppClient"

    private val lock = Any()

    @Volatile
    private var cachedAvailable: Boolean? = null

    @Volatile
    private var cachedPlatformSigned: Boolean? = null

    @Volatile
    private var connection: ServiceConnection? = null

    @Volatile
    private var connected = false

    @Volatile
    private var binding = false

    /** 检测独立 SuperServer APP 是否已安装且为平台签名。 */
    fun isAvailable(context: Context): Boolean {
        cachedAvailable?.let { return it }
        val appContext = context.applicationContext ?: context
        val available = runCatching { checkAvailable(appContext) }.getOrDefault(false)
        cachedAvailable = available
        if (available) {
            AppLog.logI("$TAG 检测到可信 SuperServer APP（平台签名或同签名系统APP）")
        }
        return available
    }

    fun isPlatformSigned(context: Context): Boolean {
        cachedPlatformSigned?.let { return it }
        val appContext = context.applicationContext ?: context
        val signed = runCatching {
            appContext.packageManager.checkSignatures(
                SuperServerConstants.SUPERSERVER_PACKAGE,
                "android"
            ) == PackageManager.SIGNATURE_MATCH
        }.getOrDefault(false)
        cachedPlatformSigned = signed
        return signed
    }

    private fun checkAvailable(context: Context): Boolean {
        val pm = context.packageManager
        val packageName = SuperServerConstants.SUPERSERVER_PACKAGE
        // getPackageInfo 会校验包存在；Android 11+ 还需要主 APP manifest 里
        // <queries><package .../></queries>。
        val info = pm.getPackageInfo(packageName, 0)
        val platformSigned =
            pm.checkSignatures(packageName, "android") == PackageManager.SIGNATURE_MATCH
        if (!platformSigned) {
            // 调试 / 模拟系统 APP：root 设备通过 Magisk 模块把 MySuperServer.apk
            // 预置到 /system/priv-app 时，APK 无法用私有平台密钥签名，但它具备
            // FLAG_SYSTEM 且与业务 APP 使用同一签名（SuperServer 与 APP 同一
            // keystore）。普通用户无法把 APK 放进系统分区，这个条件仍然可信。
            val flags = info.applicationInfo?.flags ?: 0
            val systemApp = (flags and
                    (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            val sameSigner =
                pm.checkSignatures(packageName, context.packageName) == PackageManager.SIGNATURE_MATCH
            if (!systemApp || !sameSigner) {
                AppLog.logW(
                    "$TAG 发现 $packageName 但既非平台签名也不是同签名系统APP，忽略" +
                            " platformSigned=$platformSigned systemApp=$systemApp sameSigner=$sameSigner"
                )
                return false
            }
            AppLog.logI("$TAG 检测到同签名系统APP模式 SuperServer（模拟系统APP）")
        }
        val component = ComponentName(
            packageName,
            SuperServerConstants.SUPERSERVER_SERVICE_CLASS
        )
        pm.getServiceInfo(component, 0)
        return true
    }

    /**
     * 发起绑定（幂等）。返回 true 表示绑定已发起或已连接；是否拿到 Binder
     * 由 [MySuperServerClient.awaitBinder] 继续等待。
     */
    fun ensureBound(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        if (!isAvailable(appContext)) {
            return false
        }
        if (connected) {
            return true
        }
        synchronized(lock) {
            if (connected) return true
            if (binding && connection != null) return true
            val existing = connection
            if (existing != null) {
                // 已保存连接但还没回调 onServiceConnected（或上次失败）：
                // 先解除旧绑定再重新绑定，避免拿到僵死连接。
                runCatching { appContext.unbindService(existing) }
                connection = null
            }
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    synchronized(lock) {
                        binding = false
                        connected = binder != null
                    }
                    AppLog.logI("$TAG SuperServerService 已连接 binder=$binder")
                    if (binder != null) {
                        MySuperServerClient.onBinderRegistered(binder, true)
                    } else {
                        AppLog.logW("$TAG SuperServerService onServiceConnected binder=null")
                        MySuperServerClient.onRemoteBinderLost()
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    synchronized(lock) {
                        connected = false
                    }
                    AppLog.logW("$TAG SuperServerService 已断开，等待系统自动重连")
                    MySuperServerClient.onRemoteBinderLost()
                }

                override fun onBindingDied(name: ComponentName?) {
                    synchronized(lock) {
                        connected = false
                        binding = false
                        val old = connection
                        connection = null
                        if (old != null) {
                            runCatching { appContext.unbindService(old) }
                        }
                    }
                    AppLog.logW("$TAG SuperServerService onBindingDied，清理绑定等待重试")
                    MySuperServerClient.onRemoteBinderLost()
                }

                override fun onNullBinding(name: ComponentName?) {
                    synchronized(lock) {
                        connected = false
                        binding = false
                        val old = connection
                        connection = null
                        if (old != null) {
                            runCatching { appContext.unbindService(old) }
                        }
                    }
                    AppLog.logW("$TAG SuperServerService onNullBinding（服务拒绝绑定）")
                    MySuperServerClient.onRemoteBinderLost()
                }
            }
            val intent = Intent().apply {
                component = ComponentName(
                    SuperServerConstants.SUPERSERVER_PACKAGE,
                    SuperServerConstants.SUPERSERVER_SERVICE_CLASS
                )
            }
            val started = runCatching {
                appContext.bindService(
                    intent,
                    conn,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
                )
            }.onFailure {
                AppLog.logW("$TAG bindService 失败：${it.message}")
            }.getOrDefault(false)
            if (!started) {
                runCatching { appContext.unbindService(conn) }
                return false
            }
            connection = conn
            binding = true
            AppLog.logI("$TAG 已发起绑定 SuperServerService")
            return true
        }
    }

    /** 强制解除旧绑定并重新绑定（超时 / 异常恢复时使用）。 */
    fun forceRebind(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        synchronized(lock) {
            connected = false
            binding = false
            val old = connection
            connection = null
            if (old != null) {
                runCatching { appContext.unbindService(old) }
            }
        }
        return ensureBound(appContext)
    }

    fun unbind(context: Context) {
        val appContext = context.applicationContext ?: context
        synchronized(lock) {
            connected = false
            binding = false
            val old = connection
            connection = null
            if (old != null) {
                runCatching { appContext.unbindService(old) }
            }
        }
    }

    fun clearCache() {
        cachedAvailable = null
        cachedPlatformSigned = null
    }
}
