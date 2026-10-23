package com.sven.cardesk.input

import android.graphics.Rect
import android.os.Parcel
import android.view.InputEvent
import android.view.MotionEvent
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Minimal scrcpy-style input server.
 *
 * Started by the app through `su -c app_process` with the app APK on the classpath.
 * It runs as root/shell and injects MotionEvents into the target virtual display,
 * bypassing the per-app INJECT_EVENTS check.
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
                server.accept().use { client ->
                    val input = DataInputStream(client.getInputStream())
                    if (input.readUTF() != token) return
                    val injector = Injector()
                    val resizer = TaskResizer()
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

                            else -> return
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            System.err.println("MyCarDesk input server stopped: ${error.message}")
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
                try {
                    setDisplayId.invoke(event, displayId)
                    injectInputEvent.invoke(target, event, 0)
                } finally {
                    event.recycle()
                }
            } finally {
                parcel.recycle()
            }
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
