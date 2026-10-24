package com.sven.cardesk.input

import android.content.Context
import android.content.Intent
import android.os.Parcel
import android.util.Log
import android.view.MotionEvent
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * Client for [InputServer]. The server is launched with root and injects events through
 * the framework, so the app does not need the signature-only INJECT_EVENTS permission.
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
            }.getOrNull() ?: return false
            val token = UUID.randomUUID().toString()
            val codePath = context.packageCodePath
            val command = "CLASSPATH=${shellQuote(codePath)} /system/bin/app_process " +
                    "/system/bin ${InputServer::class.java.name} $port $token"
            val started = runCatching {
                ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start()
            }.getOrNull() ?: return false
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
                true
            }.getOrElse {
                Log.w(TAG, "Unable to handshake with input server", it)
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
     * Starts an activity on the target display through the privileged app_process server.
     * This mirrors CarPhoneExtention: IActivityManager.startActivityAsUser + ActivityOptions
     * with only launchDisplayId set (no extra display/windowing flags).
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
        connected = false
        runCatching { output?.close() }
        runCatching { input?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
        runCatching { process?.destroy() }
        process = null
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
