package com.sven.cardesk.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.sven.cardesk.core.log.AppLog
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.ArrayDeque

/**
 * 通过 NsdManager 发现本机无线调试的配对端口（_adb-tls-pairing._tcp）
 * 或连接端口（_adb-tls-connect._tcp）。
 *
 * <p>参考 CarPhoneExtention 的 AdbMdns，但只把端口回调给上层，
 * 实际连接始终使用 127.0.0.1，避免局域网内其他设备的服务干扰。</p>
 */
class AdbMdnsDiscovery(
    context: Context,
    private val serviceType: String,
    private val onPortFound: (Int) -> Unit
) {

    private val nsdManager = runCatching {
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }.getOrNull()
    private val fullServiceType = "_${serviceType}._tcp"

    private val lock = Any()
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolveInFlight = false

    @Volatile
    private var running = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun start() {
        val manager = nsdManager
        if (manager == null) {
            AppLog.logW("$TAG 当前设备不支持 NsdManager")
            return
        }
        synchronized(lock) {
            if (running) return
            running = true
            pending.clear()
            resolveInFlight = false
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                AppLog.logI("$TAG 开始发现 $fullServiceType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                synchronized(lock) {
                    if (!running) return
                    if (pending.size >= MAX_PENDING_RESOLVES) {
                        pending.removeFirst()
                    }
                    pending.addLast(serviceInfo)
                }
                resolveNext()
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) {
                AppLog.logI("$TAG 停止发现 $fullServiceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                AppLog.logW("$TAG 启动发现失败 $fullServiceType error=$errorCode")
                synchronized(lock) {
                    running = false
                    pending.clear()
                    resolveInFlight = false
                    discoveryListener = null
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                AppLog.logW("$TAG 停止发现失败 $fullServiceType error=$errorCode")
            }
        }
        discoveryListener = listener
        runCatching {
            manager.discoverServices(fullServiceType, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            AppLog.logW("$TAG discoverServices 异常：${it.message}")
            synchronized(lock) {
                running = false
                pending.clear()
                discoveryListener = null
            }
        }
    }

    fun stop() {
        val manager = nsdManager ?: return
        val listener: NsdManager.DiscoveryListener?
        synchronized(lock) {
            if (!running && discoveryListener == null) return
            running = false
            pending.clear()
            resolveInFlight = false
            listener = discoveryListener
            discoveryListener = null
        }
        listener?.let {
            runCatching { manager.stopServiceDiscovery(it) }
        }
    }

    private fun resolveNext() {
        val manager = nsdManager ?: return
        val info: NsdServiceInfo
        synchronized(lock) {
            if (!running || resolveInFlight || pending.isEmpty()) return
            info = pending.removeFirst()
            resolveInFlight = true
        }
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                synchronized(lock) { resolveInFlight = false }
                resolveNext()
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                synchronized(lock) { resolveInFlight = false }
                handleResolved(serviceInfo)
                resolveNext()
            }
        }
        runCatching {
            manager.resolveService(info, resolveListener)
        }.onFailure {
            synchronized(lock) { resolveInFlight = false }
            AppLog.logW("$TAG resolveService 异常：${it.message}")
        }
    }

    private fun handleResolved(serviceInfo: NsdServiceInfo) {
        if (!running) return
        val host = serviceInfo.host ?: return
        val port = serviceInfo.port
        if (port <= 0 || port > 65535) return
        if (!isLocalHost(host)) {
            AppLog.logW("$TAG 忽略非本机服务 host=${host.hostAddress} port=$port")
            return
        }
        val type = serviceInfo.serviceType.orEmpty()
        if (!type.contains(serviceType)) return
        AppLog.logI("$TAG 发现本机服务 $fullServiceType port=$port host=${host.hostAddress}")
        runCatching { onPortFound(port) }
    }

    private fun isLocalHost(host: InetAddress): Boolean {
        if (host.isLoopbackAddress) return true
        return runCatching {
            val target = host.hostAddress
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val addresses = interfaces.nextElement().inetAddresses
                while (addresses.hasMoreElements()) {
                    val candidate = addresses.nextElement()
                    if (candidate.hostAddress == target) return true
                }
            }
            false
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "AdbMdnsDiscovery"
        private const val MAX_PENDING_RESOLVES = 8
        const val SERVICE_TLS_PAIRING = "adb-tls-pairing"
        const val SERVICE_TLS_CONNECT = "adb-tls-connect"
    }
}
