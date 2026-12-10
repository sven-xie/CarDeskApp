package com.sven.cardesk.media

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context

/**
 * 车机 / 平板蓝牙连接检测。
 *
 * 同时用于：
 * - APP 启动时的连接引导（MainActivity）；
 * - MySuperServer 进程中的方向盘媒体键接管判断（UserMediaKeyRouter）。
 */
object BluetoothConnectionChecker {

    /** HID_HOST / A2DP_SINK 未暴露在公开 SDK 中，这里使用系统稳定的 profile 数值。 */
    private val CONNECTION_PROFILES = intArrayOf(
        BluetoothProfile.HEADSET,
        BluetoothProfile.A2DP,
        4,  // BluetoothProfile.HID_HOST
        11  // BluetoothProfile.A2DP_SINK
    )

    fun isConnected(context: Context?): Boolean {
        if (context == null) return false
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return false
        return runCatching {
            val adapter = manager.adapter ?: return@runCatching false
            if (!adapter.isEnabled) return@runCatching false
            if (hasConnectedProfile(manager)) return@runCatching true
            // 蓝牙方向盘 / 车机可能以 HID、SPP 等非音频 profile 连接。
            // getConnectedDevices 只覆盖公开 profile，这里再用 bonded device 的
            // ACL 连接状态兜底；root/shell 进程可直接使用隐藏方法。
            adapter.bondedDevices.orEmpty().any { device ->
                isAclConnected(device)
            }
        }.getOrDefault(false)
    }

    /**
     * MySuperServer 是 app_process，没有执行 ActivityThread#initializeMainlineModules()，
     * BluetoothAdapter 会因 BluetoothServiceManager 为空而拒绝工作。
     * 普通 APP 进程已经由 ActivityThread 初始化过，不需要调用本方法。
     *
     * 该方法只应在隐藏 API 已豁免的进程（MySuperServer root/shell）中调用。
     */
    fun ensureInitialized() {
        runCatching {
            val initializer = Class.forName("android.bluetooth.BluetoothFrameworkInitializer")
            val getter = initializer.getMethod("getBluetoothServiceManager")
            if (getter.invoke(null) != null) return
            // Android 14/16 的 Manager 实际在 android.os.BluetoothServiceManager，
            // 部分版本在 android.bluetooth；直接取 setter 的参数类型最稳妥。
            val setter = initializer.methods.firstOrNull {
                it.name == "setBluetoothServiceManager" && it.parameterTypes.size == 1
            } ?: return
            val managerClass = setter.parameterTypes[0]
            val serviceManager = managerClass.getConstructor().newInstance()
            setter.invoke(null, serviceManager)
        }
    }

    private fun hasConnectedProfile(manager: BluetoothManager): Boolean =
        CONNECTION_PROFILES.any { profile ->
            runCatching {
                manager.getConnectedDevices(profile).orEmpty().isNotEmpty()
            }.getOrDefault(false)
        }

    private fun isAclConnected(device: BluetoothDevice): Boolean = runCatching {
        val method = BluetoothDevice::class.java.getMethod("isConnected")
        method.invoke(device) as? Boolean ?: false
    }.getOrDefault(false)
}
