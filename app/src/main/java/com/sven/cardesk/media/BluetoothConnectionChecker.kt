package com.sven.cardesk.media

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context

/**
 * 车机 / 平板蓝牙连接检测，仅用于 APP 启动时的连接引导（MainActivity）。
 *
 * MySuperServer 的媒体键监听不检查蓝牙连接，收到按键即按单击 / 双击处理。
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
