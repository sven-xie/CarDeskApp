package com.sven.cardesk.input

import android.app.ActivityOptions
import android.content.Intent
import android.graphics.Rect
import android.os.Parcel
import android.os.Process
import android.view.InputEvent
import android.view.MotionEvent
import com.sven.cardesk.core.log.AppLog
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket

/**
 * 极简的 scrcpy 风格输入服务。
 *
 * 由应用通过 `su -c app_process` 启动，应用 APK 位于 classpath 上。
 * 它以 root/shell 身份运行，把 MotionEvent 注入目标虚拟屏，
 * 从而绕过按应用检查的 INJECT_EVENTS 权限。
 */
object InputServer {

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toIntOrNull() ?: return
        val token = args.getOrNull(1) ?: return
        try {
            allowHiddenApis()
            val address = InetAddress.getByName("127.0.0.1")
            ServerSocket(port, 1, address).use { server ->
                AppLog.logI("InputServer 输入服务已启动，端口=$port uid=${Process.myUid()}")
                server.accept().use { client ->
                    val input = DataInputStream(client.getInputStream())
                    if (input.readUTF() != token) {
                        AppLog.logW("InputServer 客户端令牌校验失败，拒绝连接，端口=$port")
                        return
                    }
                    AppLog.logI("InputServer 客户端已连接，端口=$port")
                    val output = DataOutputStream(client.getOutputStream())
                    val injector = Injector()
                    val resizer = TaskResizer()
                    val launcher = ActivityLauncher()
                    while (true) {
                        when (input.readInt()) {
                            0 -> {
                                val displayId = input.readInt()
                                val size = input.readInt()
                                if (size <= 0) return
                                val bytes = ByteArray(size)
                                input.readFully(bytes)
                                injector.inject(bytes, displayId)
                            }

                            1 -> {
                                val displayId = input.readInt()
                                val left = input.readInt()
                                val top = input.readInt()
                                val right = input.readInt()
                                val bottom = input.readInt()
                                resizer.resize(displayId, Rect(left, top, right, bottom))
                            }

                            2 -> {
                                val displayId = input.readInt()
                                val size = input.readInt()
                                if (size <= 0) return
                                val bytes = ByteArray(size)
                                input.readFully(bytes)
                                injector.injectKey(bytes, displayId)
                            }

                            3 -> {
                                val displayId = input.readInt()
                                val forceStop = input.readInt() != 0
                                val size = input.readInt()
                                if (size <= 0) return
                                val bytes = ByteArray(size)
                                input.readFully(bytes)
                                val started = runCatching {
                                    val parcel = Parcel.obtain()
                                    try {
                                        parcel.unmarshall(bytes, 0, bytes.size)
                                        parcel.setDataPosition(0)
                                        Intent.CREATOR.createFromParcel(parcel)
                                    } finally {
                                        parcel.recycle()
                                    }
                                }.getOrNull()?.let { intent ->
                                    launcher.start(intent, displayId, forceStop)
                                } ?: false
                                output.writeInt(if (started) 0 else -1)
                                output.flush()
                            }

                            else -> return
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            System.err.println("MyCarDesk input server stopped: ${error.message}")
            AppLog.logE("InputServer 输入服务异常退出", error)
        }
    }

    private fun allowHiddenApis() {
        runCatching {
            val vmRuntime = Class.forName("dalvik.system.VMRuntime")
            val runtime = vmRuntime.getMethod("getRuntime").invoke(null)
            vmRuntime.getMethod("setHiddenApiExemptions", Array<String>::class.java)
                .invoke(runtime, arrayOf("L"))
        }
    }

    private class Injector {
        private val target: Any?
        private val injectInputEvent: java.lang.reflect.Method?
        private val setDisplayId: java.lang.reflect.Method?

        init {
            val globalClass = runCatching {
                Class.forName("android.hardware.input.InputManagerGlobal")
            }.getOrNull()
            val legacyClass = runCatching {
                Class.forName("android.hardware.input.InputManager")
            }.getOrNull()
            target = runCatching {
                globalClass?.getMethod("getInstance")?.invoke(null)
            }.getOrNull() ?: runCatching {
                legacyClass?.getMethod("getInstance")?.invoke(null)
            }.getOrNull()
            injectInputEvent = runCatching {
                target?.javaClass?.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
            setDisplayId = runCatching {
                MotionEvent::class.java.getMethod(
                    "setDisplayId",
                    Int::class.javaPrimitiveType
                )
            }.getOrNull() ?: runCatching {
                InputEvent::class.java.getMethod(
                    "setDisplayId",
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
        }

        fun inject(bytes: ByteArray, displayId: Int) {
            val target = target ?: return
            val injectInputEvent = injectInputEvent ?: return
            val setDisplayId = setDisplayId ?: return
            val parcel = Parcel.obtain()
            try {
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                val event = MotionEvent.CREATOR.createFromParcel(parcel)
                setDisplayId.invoke(event, displayId)
                injectInputEvent.invoke(target, event, 0)
            } finally {
                parcel.recycle()
            }
        }

        fun injectKey(bytes: ByteArray, displayId: Int) {
            val target = target ?: return
            val injectInputEvent = injectInputEvent ?: return
            val setDisplayId = setDisplayId ?: return
            val parcel = Parcel.obtain()
            try {
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                val event = android.view.KeyEvent.CREATOR.createFromParcel(parcel)
                setDisplayId.invoke(event, displayId)
                injectInputEvent.invoke(target, event, 0)
            } finally {
                parcel.recycle()
            }
        }
    }

    /**
     * 通过 IActivityManager 启动 Activity，与 CarPhoneExtention/shizuku 的
     * 做法一致。ActivityOptions 仅设置 launchDisplayId；在部分 ROM 上
     * 追加窗口/显示标记不受支持，并会导致 binder 调用失败。
     */
    private class ActivityLauncher {
        private val service: Any? = runCatching {
            val modern = Class.forName("android.app.ActivityManager")
            modern.getMethod("getService").invoke(null)
        }.getOrNull() ?: runCatching {
            val legacy = Class.forName("android.app.ActivityManagerNative")
            legacy.getDeclaredMethod("getDefault").invoke(null)
        }.getOrNull()

        private val startActivityAsUser: java.lang.reflect.Method? = runCatching {
            val iApplicationThread = Class.forName("android.app.IApplicationThread")
            val profilerInfo = Class.forName("android.app.ProfilerInfo")
            service?.javaClass?.getMethod(
                "startActivityAsUser",
                iApplicationThread,
                String::class.java,
                Intent::class.java,
                String::class.java,
                android.os.IBinder::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                profilerInfo,
                android.os.Bundle::class.java,
                Int::class.javaPrimitiveType
            )
        }.getOrNull()

        private val forceStopPackage: java.lang.reflect.Method? = runCatching {
            service?.javaClass?.getMethod(
                "forceStopPackage",
                String::class.java,
                Int::class.javaPrimitiveType
            )
        }.getOrNull()

        fun start(intent: Intent, displayId: Int, forceStop: Boolean): Boolean {
            val service = service ?: return false
            val method = startActivityAsUser ?: return false
            val targetPackage = intent.`package`
            if (forceStop && targetPackage != null) {
                runCatching {
                    forceStopPackage?.invoke(service, targetPackage, -2)
                }
            }
            val options = runCatching {
                ActivityOptions.makeBasic()
                    .setLaunchDisplayId(displayId)
                    .toBundle()
            }.getOrNull() ?: return false

            // `startActivityAsUser` 会校验 callingPackage 是否属于调用方 UID。
            // `am` 硬编码为 com.android.shell，这就是以应用 UID 运行它的失败原因。
            // 因此改为选择一个与本进程匹配的包名。
            val myUid = Process.myUid()
            val candidates: Array<String?> = when (myUid) {
                0 -> arrayOf(null, "com.android.shell", "com.sven.cardesk")
                2000 -> arrayOf("com.android.shell")
                else -> arrayOf("com.sven.cardesk")
            }
            for (callingPackage in candidates) {
                val result = runCatching {
                    method.invoke(
                        service,
                        null,
                        callingPackage,
                        intent,
                        null,
                        null,
                        null,
                        0,
                        0,
                        null,
                        options,
                        -2
                    ) as? Int
                }.getOrNull()
                System.err.println(
                    "MyCarDesk activity launch uid=$myUid package=$callingPackage result=$result"
                )
                if (result != null && result == 0) return true
            }
            return false
        }
    }

    private class TaskResizer {
        private val service: Any? = runCatching {
            val atmClass = Class.forName("android.app.ActivityTaskManager")
            atmClass.getMethod("getService").invoke(null)
        }.getOrNull()
        private val getTasks: java.lang.reflect.Method? = service?.let { instance ->
            instance.javaClass.methods.firstOrNull { method ->
                method.name == "getTasks" &&
                        method.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType
            }
        }
        private val resizeTask: java.lang.reflect.Method? = service?.let { instance ->
            instance.javaClass.methods.firstOrNull { method ->
                method.name == "resizeTask" &&
                        method.parameterTypes.size == 3 &&
                        method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        method.parameterTypes[1] == Rect::class.java
            }
        }

        fun resize(displayId: Int, bounds: Rect) {
            val service = service ?: return
            val getTasks = getTasks ?: return
            val resizeTask = resizeTask ?: return
            val args = arrayOfNulls<Any>(getTasks.parameterTypes.size)
            args[0] = 20
            for (index in 1 until args.size) {
                args[index] = when (getTasks.parameterTypes[index]) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType ->
                        if (index == getTasks.parameterTypes.lastIndex) displayId else 0

                    else -> null
                }
            }
            val tasks = runCatching {
                (getTasks.invoke(service, *args) as? List<*>)
                    ?.filterIsInstance<Any>()
                    .orEmpty()
            }.getOrDefault(emptyList())
            val task = tasks.firstOrNull { readInt(it, "displayId") == displayId } ?: return
            val taskId = readInt(task, "taskId") ?: return
            resizeTask.invoke(service, taskId, bounds, 0)
        }

        private fun readInt(instance: Any, fieldName: String): Int? {
            var type: Class<*>? = instance.javaClass
            while (type != null) {
                runCatching {
                    val field = type.getDeclaredField(fieldName)
                    field.isAccessible = true
                    return field.getInt(instance)
                }
                type = type.superclass
            }
            return null
        }
    }
}
