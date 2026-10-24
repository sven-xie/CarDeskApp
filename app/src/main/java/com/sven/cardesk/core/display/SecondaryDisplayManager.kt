package com.sven.cardesk.core.display

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import com.sven.cardesk.SecondaryLauncherActivity
import kotlin.math.roundToInt

object SecondaryDisplayManager {

    private const val TAG = "SecondaryDisplay"
    const val WINDOW_DISPLAY_PREFIX = "MyCarDesk-window-"

    data class DisplayInfo(
        val display: Display,
        val name: String,
        val width: Int,
        val height: Int
    )

    sealed interface LaunchResult {
        data class LaunchedSecondary(val displayName: String) : LaunchResult
        data class LaunchedPrimaryDebug(val appName: String) : LaunchResult
        data object NoSecondary : LaunchResult
        data object NoLaunchIntent : LaunchResult
        data class Failed(val message: String) : LaunchResult
    }

    fun getSecondaryDisplay(context: Context): Display? {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return null
        return manager.displays
            .asSequence()
            .filter { it.displayId != Display.DEFAULT_DISPLAY }
            .filter { !it.name.startsWith(WINDOW_DISPLAY_PREFIX) }
            .filter { it.isValid && it.state == Display.STATE_ON }
            .sortedBy { it.displayId }
            .firstOrNull()
    }

    fun getDisplayInfo(context: Context): DisplayInfo? {
        val display = getSecondaryDisplay(context) ?: return null
        val metrics = displayMetrics(context, display)
        return DisplayInfo(
            display = display,
            name = display.name,
            width = metrics.widthPixels,
            height = metrics.heightPixels
        )
    }

    fun launchApp(
        context: Context,
        packageName: String,
        label: String,
        widthRatio: Float
    ): LaunchResult {
        val packageManager = context.packageManager
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: return LaunchResult.NoLaunchIntent
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val display = getSecondaryDisplay(context)
        if (display == null) {
            return if (isDebuggable(context)) {
                runCatching { context.startActivity(launchIntent) }
                    .fold(
                        onSuccess = { LaunchResult.LaunchedPrimaryDebug(label) },
                        onFailure = { LaunchResult.Failed(it.message ?: "Unable to start app") }
                    )
            } else {
                LaunchResult.NoSecondary
            }
        }

        val options = ActivityOptions.makeBasic()
            .setLaunchDisplayId(display.displayId)
            .setLaunchBounds(boundsFor(context, display, widthRatio))

        return runCatching {
            context.startActivity(launchIntent, options.toBundle())
            LaunchResult.LaunchedSecondary(display.name)
        }.getOrElse {
            Log.w(TAG, "Unable to launch $packageName on display ${display.displayId}", it)
            LaunchResult.Failed(it.message ?: "Unable to start app")
        }
    }

    fun ensureSecondaryLauncher(context: Context): Boolean {
        val display = getSecondaryDisplay(context) ?: return false
        val intent = Intent(context, SecondaryLauncherActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(display.displayId)
        return runCatching {
            context.startActivity(intent, options.toBundle())
            true
        }.getOrDefault(false)
    }

    /**
     * Finish tasks hosted by one of CarDesk's virtual displays before the
     * display is released. Combined with VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL,
     * this prevents ActivityTaskManager from moving the task to the default display.
     */
    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    fun finishTasksOnDisplay(displayId: Int) {
        val service = activityTaskService() ?: return
        val removeTask = service.javaClass.methods.firstOrNull { method ->
            method.name == "removeTask" &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType
        } ?: return
        runningTasks(service)
            .filter { taskDisplayId(it) == displayId }
            .forEach { task ->
                runCatching { removeTask.invoke(service, task.taskId) }
            }
    }

    /** True when the app currently owns a task on the requested display. */
    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    fun hasTaskOnDisplay(packageName: String, displayId: Int): Boolean {
        val service = activityTaskService() ?: return false
        val displayTasks = tasksOnDisplay(service, displayId)
        if (displayTasks.isNotEmpty()) {
            return displayTasks.any { taskPackage(it) == packageName }
        }
        return runningTasks(service).any { task ->
            taskDisplayId(task) == displayId && taskPackage(task) == packageName
        }
    }

    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    private fun tasksOnDisplay(
        service: Any,
        displayId: Int
    ): List<ActivityManager.RunningTaskInfo> {
        val exactMethod = service.javaClass.methods.firstOrNull { method ->
            method.name == "getTasks" &&
                    method.parameterTypes.size == 4 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    method.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                    method.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                    method.parameterTypes[3] == Int::class.javaPrimitiveType
        }
        val getTasks = exactMethod ?: service.javaClass.methods.firstOrNull { method ->
            method.name == "getTasks" &&
                    method.parameterTypes.size >= 4 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    method.parameterTypes.last() == Int::class.javaPrimitiveType
        } ?: return emptyList()
        val args = arrayOfNulls<Any>(getTasks.parameterTypes.size)
        args[0] = 100
        for (index in 1 until args.size) {
            args[index] = when (getTasks.parameterTypes[index]) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType ->
                    if (index == getTasks.parameterTypes.lastIndex) displayId else 0

                else -> null
            }
        }
        return runCatching {
            (getTasks.invoke(service, *args) as? List<*>)
                ?.filterIsInstance<ActivityManager.RunningTaskInfo>()
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    /** True when the app owns a task on any display (used to avoid launching twice). */
    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    fun hasTaskForPackage(packageName: String): Boolean {
        val service = activityTaskService() ?: return false
        return runningTasks(service).any { task -> taskPackage(task) == packageName }
    }

    /**
     * Keep all tasks of the hosted app on its virtual display. Some apps start helper
     * activities with NEW_TASK through a service/application context, which can otherwise
     * default to display 0. This runs as a lightweight watchdog while the window is active.
     */
    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    fun pinTasksToDisplay(packageName: String, displayId: Int): Int {
        if (displayId == Display.DEFAULT_DISPLAY) return 0
        val service = activityTaskService() ?: return 0
        val rootTaskId = rootTaskIdOnDisplay(service, displayId, packageName)
        val tasks = runningTasks(service).filter { task ->
            taskDisplayId(task) == Display.DEFAULT_DISPLAY && taskPackage(task) == packageName
        }
        var moved = 0
        tasks.forEach { task ->
            if (moveTaskToDisplay(service, task.taskId, displayId, rootTaskId)) {
                moved++
            }
        }
        if (moved > 0) {
            Log.i(TAG, "Moved $moved task(s) of $packageName to display $displayId")
        }
        return moved
    }

    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    private fun moveTaskToDisplay(
        service: Any,
        taskId: Int,
        displayId: Int,
        rootTaskId: Int?
    ): Boolean {
        val moveTaskToRootTask = service.javaClass.methods.firstOrNull { method ->
            method.name == "moveTaskToRootTask" &&
                    method.parameterTypes.size == 3 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    method.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    method.parameterTypes[2] == Boolean::class.javaPrimitiveType
        }
        if (moveTaskToRootTask != null && rootTaskId != null) {
            val moved = runCatching {
                moveTaskToRootTask.invoke(service, taskId, rootTaskId, true)
            }.isSuccess
            if (moved) return true
        }

        val moveRootTaskToDisplay = service.javaClass.methods.firstOrNull { method ->
            method.name == "moveRootTaskToDisplay" &&
                    method.parameterTypes.size == 2 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    method.parameterTypes[1] == Int::class.javaPrimitiveType
        } ?: return false
        return runCatching {
            moveRootTaskToDisplay.invoke(service, taskId, displayId)
        }.isSuccess
    }

    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    private fun rootTaskIdOnDisplay(
        service: Any,
        displayId: Int,
        packageName: String
    ): Int? {
        getRootTaskInfoOnDisplay(service, displayId)?.let { return it }
        val allRootTaskInfos = service.javaClass.methods.firstOrNull { method ->
            method.name == "getAllRootTaskInfosOnDisplay" &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        if (allRootTaskInfos != null) {
            val roots = runCatching {
                allRootTaskInfos.invoke(service, displayId) as? List<*>
            }.getOrNull().orEmpty()
            roots.firstNotNullOfOrNull { readInt(it ?: return@firstNotNullOfOrNull null, "taskId") }
                ?.let { return it }
        }
        return runningTasks(service)
            .firstOrNull { taskDisplayId(it) == displayId && taskPackage(it) == packageName }
            ?.taskId
    }

    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    private fun getRootTaskInfoOnDisplay(service: Any, displayId: Int): Int? {
        val method = service.javaClass.methods.firstOrNull { candidate ->
            candidate.name == "getRootTaskInfoOnDisplay" &&
                    candidate.parameterTypes.size == 3 &&
                    candidate.parameterTypes.all { it == Int::class.javaPrimitiveType }
        } ?: return null
        val info = runCatching {
            method.invoke(service, 1, 1, displayId)
        }.getOrNull() ?: return null
        return readInt(info, "taskId")
    }

    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    private fun runningTasks(service: Any): List<ActivityManager.RunningTaskInfo> {
        val atmClass = runCatching {
            Class.forName("android.app.ActivityTaskManager")
        }.getOrNull()
        val staticGetTasks = atmClass?.methods?.firstOrNull { method ->
            method.name == "getTasks" &&
                    java.lang.reflect.Modifier.isStatic(method.modifiers) &&
                    method.parameterTypes.size >= 3 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    method.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                    method.parameterTypes[2] == Boolean::class.javaPrimitiveType
        }
        if (staticGetTasks != null) {
            val result = runCatching {
                staticGetTasks.invoke(null, 100, false, false)
            }.getOrNull()
            if (result is List<*>) {
                return result.filterIsInstance<ActivityManager.RunningTaskInfo>()
            }
        }

        val getTasks = service.javaClass.methods.firstOrNull { method ->
            method.name == "getTasks" &&
                    method.parameterTypes.isNotEmpty() &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType
        } ?: return emptyList()
        val args = arrayOfNulls<Any>(getTasks.parameterTypes.size)
        getTasks.parameterTypes.forEachIndexed { index, type ->
            args[index] = when (type) {
                Int::class.javaPrimitiveType ->
                    if (index == getTasks.parameterTypes.lastIndex && index > 0) {
                        Display.INVALID_DISPLAY
                    } else {
                        100
                    }

                Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }
        return runCatching {
            (getTasks.invoke(service, *args) as? List<*>)
                ?.filterIsInstance<ActivityManager.RunningTaskInfo>()
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    private fun activityTaskService(): Any? = runCatching {
        Class.forName("android.app.ActivityTaskManager")
            .getMethod("getService")
            .invoke(null)
    }.getOrNull()

    private fun taskPackage(task: Any): String? =
        componentPackage(readObject(task, "topActivity"))
            ?: componentPackage(readObject(task, "baseActivity"))
            ?: componentPackage(readObject(task, "realActivity"))

    private fun componentPackage(component: Any?): String? = when (component) {
        is ComponentName -> component.packageName
        null -> null
        else -> runCatching {
            component.javaClass.getMethod("getPackageName").invoke(component) as? String
        }.getOrNull()
    }

    private fun readObject(instance: Any, fieldName: String): Any? {
        var type: Class<*>? = instance.javaClass
        while (type != null) {
            runCatching {
                val field = type.getDeclaredField(fieldName)
                field.isAccessible = true
                return field.get(instance)
            }
            type = type.superclass
        }
        return null
    }

    /**
     * Best-effort live resize of the running task on the secondary display.
     * Some Android builds do not expose this as a public API; failure is logged and does not
     * affect the next launch, which always uses the latest width ratio.
     */
    fun applyWindowWidth(context: Context, widthRatio: Float) {
        val display = getSecondaryDisplay(context) ?: return
        val bounds = boundsFor(context, display, widthRatio)
        runCatching { resizeTopTask(display.displayId, bounds) }
            .onFailure { Log.d(TAG, "Live secondary resize is not available", it) }
    }

    /**
     * Best-effort immediate resize of the app task hosted on a virtual display.
     * VirtualDisplay.resize alone can leave the task bounds stale on some Android
     * versions, which makes the hosted app reflow a couple of seconds late.
     */
    fun resizeTaskOnDisplay(displayId: Int, width: Int, height: Int) {
        if (displayId == Display.DEFAULT_DISPLAY || width <= 0 || height <= 0) return
        runCatching { resizeTopTask(displayId, Rect(0, 0, width, height)) }
            .onFailure { Log.d(TAG, "Unable to resize task on display $displayId", it) }
    }

    fun boundsFor(context: Context, display: Display, widthRatio: Float): Rect {
        val metrics = displayMetrics(context, display)
        val width = (metrics.widthPixels * widthRatio.coerceIn(0.2f, 0.8f)).roundToInt()
            .coerceAtLeast((metrics.widthPixels * 0.2f).roundToInt())
        return Rect(0, 0, width, metrics.heightPixels)
    }

    private fun displayMetrics(context: Context, display: Display): DisplayMetrics {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val displayContext = context.createDisplayContext(display)
            val windowManager = displayContext.getSystemService(WindowManager::class.java)
            val bounds = windowManager.currentWindowMetrics.bounds
            DisplayMetrics().apply {
                widthPixels = bounds.width()
                heightPixels = bounds.height()
                density = context.resources.displayMetrics.density
                densityDpi = context.resources.displayMetrics.densityDpi
            }
        } else {
            @Suppress("DEPRECATION")
            DisplayMetrics().also { display.getRealMetrics(it) }
        }
    }

    private fun isDebuggable(context: Context): Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    private fun resizeTopTask(displayId: Int, bounds: Rect) {
        val atmClass = Class.forName("android.app.ActivityTaskManager")
        val service = atmClass.getMethod("getService").invoke(null) ?: return
        val getTasks = service.javaClass.methods.firstOrNull { method ->
            method.name == "getTasks" &&
                    method.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType
        } ?: return

        val args = arrayOfNulls<Any>(getTasks.parameterTypes.size)
        args[0] = 20
        for (index in 1 until args.size) {
            args[index] = when (getTasks.parameterTypes[index]) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> if (index == getTasks.parameterTypes.lastIndex) displayId else 0
                else -> null
            }
        }
        val tasks = runCatching {
            (getTasks.invoke(service, *args) as? List<*>)?.filterIsInstance<Any>().orEmpty()
        }.getOrDefault(emptyList())

        val task = tasks.firstOrNull { taskDisplayId(it) == displayId } ?: return
        val taskId = readInt(task, "taskId") ?: return
        val resizeTask = service.javaClass.methods.firstOrNull { method ->
            method.name == "resizeTask" &&
                    method.parameterTypes.size == 3 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    method.parameterTypes[1] == Rect::class.java
        } ?: return
        resizeTask.invoke(service, taskId, bounds, 0)
    }

    private fun taskDisplayId(task: Any): Int? = readInt(task, "displayId")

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
