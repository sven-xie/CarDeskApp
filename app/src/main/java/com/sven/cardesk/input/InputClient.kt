package com.sven.cardesk.input

import android.content.Context
import android.content.Intent
import android.os.Parcel
import android.util.Log
import android.view.MotionEvent
import com.sven.cardesk.core.log.AppLog
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * [InputServer] 的客户端。该服务以 root 启动，并通过 framework
 * 注入事件，因此应用无需仅限签名权限的 INJECT_EVENTS 权限。
 */
class InputClient(private val context: Context) {

    private val lock = Any()
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var process: Process? = null

    @Volatile
    private var connected = false

    fun isConnected(): Boolean = connected

    fun start(): Boolean {
        synchronized(lock) {
            if (connected) return true
            stopLocked()
            val port = runCatching {
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            }.getOrNull() ?: run {
                AppLog.logW("InputClient 启动失败：无法分配本地端口")
                return false
            }
            val token = UUID.randomUUID().toString()
            val codePath = context.packageCodePath
            val command = "CLASSPATH=${shellQuote(codePath)} /system/bin/app_process " +
                    "/system/bin ${InputServer::class.java.name} $port $token"
            val started = runCatching {
                ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start()
            }.getOrNull() ?: run {
                AppLog.logW("InputClient 启动失败：无法通过 su 启动输入服务进程")
                return false
            }
            AppLog.logI("InputClient 正在启动输入服务进程，端口=$port")
            process = started
            Thread {
                runCatching {
                    started.inputStream.bufferedReader().forEachLine {
                        Log.d(TAG, "input server: $it")
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            Thread {
                val code = runCatching { started.waitFor() }.getOrDefault(-1)
                Log.w(TAG, "Input server exited with code $code")
            }.apply {
                isDaemon = true
                start()
            }

            val deadline = System.currentTimeMillis() + SERVER_START_TIMEOUT_MS
            var client: Socket? = null
            while (System.currentTimeMillis() < deadline) {
                val candidate = Socket()
                val ok = runCatching {
                    candidate.connect(
                        InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
                        200
                    )
                }.isSuccess
                if (ok) {
                    client = candidate
                    break
                }
                candidate.close()
                Thread.sleep(50L)
            }
            if (client == null) {
                Log.w(TAG, "Input server did not start")
                AppLog.logW("InputClient 启动失败：输入服务在 ${SERVER_START_TIMEOUT_MS}ms 内未监听端口 $port")
                stopLocked()
                return false
            }
            return runCatching {
                client.soTimeout = SERVER_RESPONSE_TIMEOUT_MS
                val stream = DataOutputStream(client.getOutputStream())
                stream.writeUTF(token)
                stream.flush()
                socket = client
                input = DataInputStream(client.getInputStream())
                output = stream
                connected = true
                Log.d(TAG, "Input server connected on port $port")
                AppLog.logI("InputClient 输入服务连接已建立，端口=$port")
                true
            }.getOrElse {
                Log.w(TAG, "Unable to handshake with input server", it)
                AppLog.logE("InputClient 输入服务握手失败，端口=$port", it)
                runCatching { client.close() }
                stopLocked()
                false
            }
        }
    }

    fun send(event: MotionEvent, displayId: Int): Boolean {
        synchronized(lock) {
            if (!connected) return false
            val stream = output ?: return false
            val parcel = Parcel.obtain()
            return try {
                event.writeToParcel(parcel, 0)
                val bytes = parcel.marshall()
                stream.writeInt(TYPE_MOTION)
                stream.writeInt(displayId)
                stream.writeInt(bytes.size)
                stream.write(bytes)
                stream.flush()
                true
            } catch (error: Throwable) {
                Log.d(
                    TAG,
                    "Input server send failed: ${error.javaClass.simpleName}: ${error.message}"
                )
                stopLocked()
                false
            } finally {
                parcel.recycle()
            }
        }
    }

    /**
     * 通过特权 app_process 服务在目标屏幕上启动 Activity。
     * 与 CarPhoneExtention 保持一致：IActivityManager.startActivityAsUser +
     * 仅设置 launchDisplayId 的 ActivityOptions（不带额外的显示/窗口标记）。
     */
    fun sendStartActivity(intent: Intent, displayId: Int, forceStop: Boolean): Boolean {
        synchronized(lock) {
            if (!connected) return false
            val stream = output ?: return false
            val response = input ?: return false
            val parcel = Parcel.obtain()
            return try {
                intent.writeToParcel(parcel, 0)
                val bytes = parcel.marshall()
                stream.writeInt(TYPE_START_APP)
                stream.writeInt(displayId)
                stream.writeInt(if (forceStop) 1 else 0)
                stream.writeInt(bytes.size)
                stream.write(bytes)
                stream.flush()
                val result = response.readInt()
                result == 0
            } catch (error: Throwable) {
                Log.d(
                    TAG,
                    "Input server start activity failed: ${error.javaClass.simpleName}: ${error.message}"
                )
                stopLocked()
                false
            } finally {
                parcel.recycle()
            }
        }
    }

    fun sendKey(event: android.view.KeyEvent, displayId: Int): Boolean {
        synchronized(lock) {
            if (!connected) return false
            val stream = output ?: return false
            val parcel = Parcel.obtain()
            return try {
                event.writeToParcel(parcel, 0)
                val bytes = parcel.marshall()
                stream.writeInt(TYPE_KEY)
                stream.writeInt(displayId)
                stream.writeInt(bytes.size)
                stream.write(bytes)
                stream.flush()
                true
            } catch (error: Throwable) {
                Log.d(
                    TAG,
                    "Input server key send failed: ${error.javaClass.simpleName}: ${error.message}"
                )
                stopLocked()
                false
            } finally {
                parcel.recycle()
            }
        }
    }

    fun sendResize(displayId: Int, width: Int, height: Int): Boolean {
        synchronized(lock) {
            if (!connected) return false
            val stream = output ?: return false
            return try {
                stream.writeInt(TYPE_RESIZE)
                stream.writeInt(displayId)
                stream.writeInt(0)
                stream.writeInt(0)
                stream.writeInt(width)
                stream.writeInt(height)
                stream.flush()
                true
            } catch (error: Throwable) {
                Log.d(
                    TAG,
                    "Input server resize failed: ${error.javaClass.simpleName}: ${error.message}"
                )
                stopLocked()
                false
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val wasConnected = connected
        connected = false
        runCatching { output?.close() }
        runCatching { input?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
        runCatching { process?.destroy() }
        process = null
        if (wasConnected) {
            AppLog.logI("InputClient 输入服务连接已断开")
        }
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val TAG = "InputClient"
        const val SERVER_START_TIMEOUT_MS = 3000L
        const val TYPE_MOTION = 0
        const val TYPE_RESIZE = 1
        const val TYPE_KEY = 2
        const val TYPE_START_APP = 3
        const val SERVER_RESPONSE_TIMEOUT_MS = 8_000
    }
}
