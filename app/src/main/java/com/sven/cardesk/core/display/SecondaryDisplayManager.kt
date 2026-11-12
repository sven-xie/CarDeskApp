//package com.sven.cardesk.core.display
//
//import android.app.ActivityManager
//import android.app.ActivityOptions
//import android.content.ComponentName
//import android.content.Context
//import android.content.Intent
//import android.content.pm.ApplicationInfo
//import android.graphics.Rect
//import android.hardware.display.DisplayManager
//import android.os.Build
//import android.util.DisplayMetrics
//import android.util.Log
//import android.view.Display
//import android.view.WindowManager
//import com.sven.cardesk.ui.SecondaryLauncherActivity
//import com.sven.cardesk.core.log.AppLog
//import com.sven.cardesk.data.BaseBean
//import kotlin.math.roundToInt
//
//object SecondaryDisplayManager {
//
//    private const val TAG = "SecondaryDisplay"
//    private const val PIN_FAILURE_LOG_INTERVAL_MS = 30_000L
//    const val WINDOW_DISPLAY_PREFIX = "MyCarDesk-window-"
//
//    @Volatile
//    private var lastPinFailureLogAt = 0L
//
//    data class DisplayInfo(
//        val display: Display,
//        val name: String,
//        val width: Int,
//        val height: Int
//    ) : BaseBean()
//
//    sealed interface LaunchResult {
//        data class LaunchedSecondary(val displayName: String) : BaseBean(), LaunchResult
//        data class LaunchedPrimaryDebug(val appName: String) : BaseBean(), LaunchResult
//        data object NoSecondary : LaunchResult
//        data object NoLaunchIntent : LaunchResult
//        data class Failed(val message: String) : BaseBean(), LaunchResult
//    }
//
//    fun getSecondaryDisplay(context: Context): Display? {
//        val manager = context.getSystemService(DisplayManager::class.java) ?: return null
//        return manager.displays
//            .asSequence()
//            .filter { it.displayId != Display.DEFAULT_DISPLAY }
//            .filter { !it.name.startsWith(WINDOW_DISPLAY_PREFIX) }
//            .filter { it.isValid && it.state == Display.STATE_ON }
//            .sortedBy { it.displayId }
//            .firstOrNull()
//    }
//
//    fun getDisplayInfo(context: Context): DisplayInfo? {
//        val display = getSecondaryDisplay(context) ?: run {
//            AppLog.logW("SecondaryDisplayManager 未找到可用的副屏")
//            return null
//        }
//        val metrics = displayMetrics(context, display)
//        AppLog.logI(
//            "SecondaryDisplayManager 找到副屏 ${display.name} " +
//                    "displayId=${display.displayId} ${metrics.widthPixels}x${metrics.heightPixels}"
//        )
//        return DisplayInfo(
//            display = display,
//            name = display.name,
//            width = metrics.widthPixels,
//            height = metrics.heightPixels
//        )
//    }
//
//    fun launchApp(
//        context: Context,
//        packageName: String,
//        label: String,
//        widthRatio: Float
//    ): LaunchResult {
//        val packageManager = context.packageManager
//        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
//            ?: run {
//                AppLog.logW("SecondaryDisplayManager 未找到 $packageName 的启动 Intent")
//                return LaunchResult.NoLaunchIntent
//            }
//        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
//
//        val display = getSecondaryDisplay(context)
//        if (display == null) {
//            AppLog.logW("SecondaryDisplayManager 未找到副屏，无法启动 $packageName")
//            return if (isDebuggable(context)) {
//                runCatching { context.startActivity(launchIntent) }
//                    .fold(
//                        onSuccess = {
//                            AppLog.logI("SecondaryDisplayManager 副屏缺失，已在主屏启动 $packageName（调试包）")
//                            LaunchResult.LaunchedPrimaryDebug(label)
//                        },
//                        onFailure = {
//                            AppLog.logE("SecondaryDisplayManager 启动 $packageName 失败", it)
//                            LaunchResult.Failed(it.message ?: "Unable to start app")
//                        }
//                    )
//            } else {
//                LaunchResult.NoSecondary
//            }
//        }
//
//        val options = ActivityOptions.makeBasic()
//            .setLaunchDisplayId(display.displayId)
//            .setLaunchBounds(boundsFor(context, display, widthRatio))
//
//        return runCatching {
//            context.startActivity(launchIntent, options.toBundle())
//            AppLog.logI("SecondaryDisplayManager 启动 $packageName 到副屏 ${display.name}")
//            LaunchResult.LaunchedSecondary(display.name)
//        }.getOrElse {
//            Log.w(TAG, "Unable to launch $packageName on display ${display.displayId}", it)
//            AppLog.logE(
//                "SecondaryDisplayManager 启动 $packageName 到副屏 ${display.displayId} 失败",
//                it
//            )
//            LaunchResult.Failed(it.message ?: "Unable to start app")
//        }
//    }
//
//    fun ensureSecondaryLauncher(context: Context): Boolean {
//        val display = getSecondaryDisplay(context) ?: return false
//        val intent = Intent(context, SecondaryLauncherActivity::class.java)
//            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
//        val options = ActivityOptions.makeBasic().setLaunchDisplayId(display.displayId)
//        return runCatching {
//            context.startActivity(intent, options.toBundle())
//            true
//        }.getOrDefault(false)
//    }
//
//    /**
//     * 在释放虚拟屏之前，结束由 CarDesk 某个虚拟屏承载的任务。
//     * 配合 VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL 使用，
//     * 可防止 ActivityTaskManager 将任务迁移到默认屏幕。
//     */
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    fun finishTasksOnDisplay(displayId: Int) {
//        val service = activityTaskService() ?: return
//        val removeTask = service.javaClass.methods.firstOrNull { method ->
//            method.name == "removeTask" &&
//                    method.parameterTypes.size == 1 &&
//                    method.parameterTypes[0] == Int::class.javaPrimitiveType
//        } ?: return
//        runningTasks(service)
//            .filter { taskDisplayId(it) == displayId }
//            .forEach { task ->
//                runCatching { removeTask.invoke(service, task.taskId) }
//            }
//    }
//
//    /** 当应用当前在目标屏幕上拥有任务时返回 true。 */
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    fun hasTaskOnDisplay(packageName: String, displayId: Int): Boolean {
//        val service = activityTaskService() ?: return false
//        val displayTasks = tasksOnDisplay(service, displayId)
//        if (displayTasks.isNotEmpty()) {
//            return displayTasks.any { taskPackage(it) == packageName }
//        }
//        return runningTasks(service).any { task ->
//            taskDisplayId(task) == displayId && taskPackage(task) == packageName
//        }
//    }
//
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    private fun tasksOnDisplay(
//        service: Any,
//        displayId: Int
//    ): List<ActivityManager.RunningTaskInfo> {
//        val exactMethod = service.javaClass.methods.firstOrNull { method ->
//            method.name == "getTasks" &&
//                    method.parameterTypes.size == 4 &&
//                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
//                    method.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
//                    method.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
//                    method.parameterTypes[3] == Int::class.javaPrimitiveType
//        }
//        val getTasks = exactMethod ?: service.javaClass.methods.firstOrNull { method ->
//            method.name == "getTasks" &&
//                    method.parameterTypes.size >= 4 &&
//                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
//                    method.parameterTypes.last() == Int::class.javaPrimitiveType
//        } ?: return emptyList()
//        val args = arrayOfNulls<Any>(getTasks.parameterTypes.size)
//        args[0] = 100
//        for (index in 1 until args.size) {
//            args[index] = when (getTasks.parameterTypes[index]) {
//                Boolean::class.javaPrimitiveType -> false
//                Int::class.javaPrimitiveType ->
//                    if (index == getTasks.parameterTypes.lastIndex) displayId else 0
//
//                else -> null
//            }
//        }
//        return runCatching {
//            (getTasks.invoke(service, *args) as? List<*>)
//                ?.filterIsInstance<ActivityManager.RunningTaskInfo>()
//                .orEmpty()
//        }.getOrDefault(emptyList())
//    }
//
//    /** 当应用在任意屏幕上拥有任务时返回 true（用于避免重复启动）。 */
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    fun hasTaskForPackage(packageName: String): Boolean {
//        val service = activityTaskService() ?: return false
//        return runningTasks(service).any { task -> taskPackage(task) == packageName }
//    }
//
//    /**
//     * 把被托管应用的所有任务保持在它的虚拟屏上。部分应用会通过
//     * service/application context 以 NEW_TASK 启动辅助 Activity，否则
//     * 这些 Activity 会默认落到 display 0。窗口处于活动状态时，该方法
//     * 作为轻量看门狗持续运行。
//     */
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    fun pinTasksToDisplay(packageName: String, displayId: Int): Int {
//        if (displayId == Display.DEFAULT_DISPLAY) return 0
//        val service = activityTaskService() ?: return 0
//        val rootTaskId = rootTaskIdOnDisplay(service, displayId, packageName)
//        val tasks = runningTasks(service).filter { task ->
//            taskDisplayId(task) == Display.DEFAULT_DISPLAY && taskPackage(task) == packageName
//        }
//        var moved = 0
//        tasks.forEach { task ->
//            if (moveTaskToDisplay(service, task.taskId, displayId, rootTaskId)) {
//                moved++
//            }
//        }
//        if (moved > 0) {
//            Log.i(TAG, "Moved $moved task(s) of $packageName to display $displayId")
//            AppLog.logI(
//                "SecondaryDisplayManager 固定 $packageName 的任务到副屏 displayId=$displayId，" +
//                        "迁移 $moved/${tasks.size} 个任务"
//            )
//        } else if (tasks.isNotEmpty()) {
//            // 看门狗每 700ms 轮询一次，迁移持续失败时限制日志频率，避免刷屏。
//            val now = System.currentTimeMillis()
//            if (now - lastPinFailureLogAt >= PIN_FAILURE_LOG_INTERVAL_MS) {
//                lastPinFailureLogAt = now
//                AppLog.logW(
//                    "SecondaryDisplayManager 固定 $packageName 的任务失败，" +
//                            "displayId=$displayId 仍有 ${tasks.size} 个任务停留在默认屏幕"
//                )
//            }
//        }
//        return moved
//    }
//
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    private fun moveTaskToDisplay(
//        service: Any,
//        taskId: Int,
//        displayId: Int,
//        rootTaskId: Int?
//    ): Boolean {
//        val moveTaskToRootTask = service.javaClass.methods.firstOrNull { method ->
//            method.name == "moveTaskToRootTask" &&
//                    method.parameterTypes.size == 3 &&
//                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
//                    method.parameterTypes[1] == Int::class.javaPrimitiveType &&
//                    method.parameterTypes[2] == Boolean::class.javaPrimitiveType
//        }
//        if (moveTaskToRootTask != null && rootTaskId != null) {
//            val moved = runCatching {
//                moveTaskToRootTask.invoke(service, taskId, rootTaskId, true)
//            }.isSuccess
//            if (moved) return true
//        }
//
//        val moveRootTaskToDisplay = service.javaClass.methods.firstOrNull { method ->
//            method.name == "moveRootTaskToDisplay" &&
//                    method.parameterTypes.size == 2 &&
//                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
//                    method.parameterTypes[1] == Int::class.javaPrimitiveType
//        } ?: run {
//            AppLog.logW(
//                "SecondaryDisplayManager 迁移任务 taskId=$taskId 失败，" +
//                        "当前系统缺少 moveRootTaskToDisplay"
//            )
//            return false
//        }
//        return runCatching {
//            moveRootTaskToDisplay.invoke(service, taskId, displayId)
//        }.isSuccess
//    }
//
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    private fun rootTaskIdOnDisplay(
//        service: Any,
//        displayId: Int,
//        packageName: String
//    ): Int? {
//        getRootTaskInfoOnDisplay(service, displayId)?.let { return it }
//        val allRootTaskInfos = service.javaClass.methods.firstOrNull { method ->
//            method.name == "getAllRootTaskInfosOnDisplay" &&
//                    method.parameterTypes.size == 1 &&
//                    method.parameterTypes[0] == Int::class.javaPrimitiveType
//        }
//        if (allRootTaskInfos != null) {
//            val roots = runCatching {
//                allRootTaskInfos.invoke(service, displayId) as? List<*>
//            }.getOrNull().orEmpty()
//            roots.firstNotNullOfOrNull { readInt(it ?: return@firstNotNullOfOrNull null, "taskId") }
//                ?.let { return it }
//        }
//        return runningTasks(service)
//            .firstOrNull { taskDisplayId(it) == displayId && taskPackage(it) == packageName }
//            ?.taskId
//    }
//
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    private fun getRootTaskInfoOnDisplay(service: Any, displayId: Int): Int? {
//        val method = service.javaClass.methods.firstOrNull { candidate ->
//            candidate.name == "getRootTaskInfoOnDisplay" &&
//                    candidate.parameterTypes.size == 3 &&
//                    candidate.parameterTypes.all { it == Int::class.javaPrimitiveType }
//        } ?: return null
//        val info = runCatching {
//            method.invoke(service, 1, 1, displayId)
//        }.getOrNull() ?: return null
//        return readInt(info, "taskId")
//    }
//
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    private fun runningTasks(service: Any): List<ActivityManager.RunningTaskInfo> {
//        val atmClass = runCatching {
//            Class.forName("android.app.ActivityTaskManager")
//        }.getOrNull()
//        val staticGetTasks = atmClass?.methods?.firstOrNull { method ->
//            method.name == "getTasks" &&
//                    java.lang.reflect.Modifier.isStatic(method.modifiers) &&
//                    method.parameterTypes.size >= 3 &&
//                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
//                    method.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
//                    method.parameterTypes[2] == Boolean::class.javaPrimitiveType
//        }
//        if (staticGetTasks != null) {
//            val result = runCatching {
//                staticGetTasks.invoke(null, 100, false, false)
//            }.getOrNull()
//            if (result is List<*>) {
//                return result.filterIsInstance<ActivityManager.RunningTaskInfo>()
//            }
//        }
//
//        val getTasks = service.javaClass.methods.firstOrNull { method ->
//            method.name == "getTasks" &&
//                    method.parameterTypes.isNotEmpty() &&
//                    method.parameterTypes[0] == Int::class.javaPrimitiveType
//        } ?: return emptyList()
//        val args = arrayOfNulls<Any>(getTasks.parameterTypes.size)
//        getTasks.parameterTypes.forEachIndexed { index, type ->
//            args[index] = when (type) {
//                Int::class.javaPrimitiveType ->
//                    if (index == getTasks.parameterTypes.lastIndex && index > 0) {
//                        Display.INVALID_DISPLAY
//                    } else {
//                        100
//                    }
//
//                Boolean::class.javaPrimitiveType -> false
//                else -> null
//            }
//        }
//        return runCatching {
//            (getTasks.invoke(service, *args) as? List<*>)
//                ?.filterIsInstance<ActivityManager.RunningTaskInfo>()
//                .orEmpty()
//        }.getOrDefault(emptyList())
//    }
//
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    private fun activityTaskService(): Any? = runCatching {
//        Class.forName("android.app.ActivityTaskManager")
//            .getMethod("getService")
//            .invoke(null)
//    }.getOrNull()
//
//    private fun taskPackage(task: Any): String? =
//        componentPackage(readObject(task, "topActivity"))
//            ?: componentPackage(readObject(task, "baseActivity"))
//            ?: componentPackage(readObject(task, "realActivity"))
//
//    private fun componentPackage(component: Any?): String? = when (component) {
//        is ComponentName -> component.packageName
//        null -> null
//        else -> runCatching {
//            component.javaClass.getMethod("getPackageName").invoke(component) as? String
//        }.getOrNull()
//    }
//
//    private fun readObject(instance: Any, fieldName: String): Any? {
//        var type: Class<*>? = instance.javaClass
//        while (type != null) {
//            runCatching {
//                val field = type.getDeclaredField(fieldName)
//                field.isAccessible = true
//                return field.get(instance)
//            }
//            type = type.superclass
//        }
//        return null
//    }
//
//    /**
//     * 尽力对副屏上正在运行的任务做实时调整大小。
//     * 部分 Android 版本未将此外露为公开 API；失败会被记录日志，且不影响
//     * 下次启动（下次启动总是使用最新的宽度比例）。
//     */
//    fun applyWindowWidth(context: Context, widthRatio: Float) {
//        val display = getSecondaryDisplay(context) ?: return
//        val bounds = boundsFor(context, display, widthRatio)
//        runCatching { resizeTopTask(display.displayId, bounds) }
//            .onFailure { Log.d(TAG, "Live secondary resize is not available", it) }
//    }
//
//    /**
//     * 尽力立即调整虚拟屏上所托管应用任务的大小。
//     * 在某些 Android 版本上，仅调用 VirtualDisplay.resize 会留下过期的任务
//     * 边界，导致被托管应用延迟数秒才重新布局。
//     */
//    fun resizeTaskOnDisplay(displayId: Int, width: Int, height: Int) {
//        if (displayId == Display.DEFAULT_DISPLAY || width <= 0 || height <= 0) return
//        runCatching { resizeTopTask(displayId, Rect(0, 0, width, height)) }
//            .onFailure { Log.d(TAG, "Unable to resize task on display $displayId", it) }
//    }
//
//    fun boundsFor(context: Context, display: Display, widthRatio: Float): Rect {
//        val metrics = displayMetrics(context, display)
//        val width = (metrics.widthPixels * widthRatio.coerceIn(0.2f, 0.8f)).roundToInt()
//            .coerceAtLeast((metrics.widthPixels * 0.2f).roundToInt())
//        return Rect(0, 0, width, metrics.heightPixels)
//    }
//
//    private fun displayMetrics(context: Context, display: Display): DisplayMetrics {
//        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
//            val displayContext = context.createDisplayContext(display)
//            val windowManager = displayContext.getSystemService(WindowManager::class.java)
//            val bounds = windowManager.currentWindowMetrics.bounds
//            DisplayMetrics().apply {
//                widthPixels = bounds.width()
//                heightPixels = bounds.height()
//                density = context.resources.displayMetrics.density
//                densityDpi = context.resources.displayMetrics.densityDpi
//            }
//        } else {
//            @Suppress("DEPRECATION")
//            DisplayMetrics().also { display.getRealMetrics(it) }
//        }
//    }
//
//    private fun isDebuggable(context: Context): Boolean =
//        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
//
//    @Suppress("PrivateApi", "DiscouragedPrivateApi")
//    private fun resizeTopTask(displayId: Int, bounds: Rect) {
//        val atmClass = Class.forName("android.app.ActivityTaskManager")
//        val service = atmClass.getMethod("getService").invoke(null) ?: return
//        val getTasks = service.javaClass.methods.firstOrNull { method ->
//            method.name == "getTasks" &&
//                    method.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType
//        } ?: return
//
//        val args = arrayOfNulls<Any>(getTasks.parameterTypes.size)
//        args[0] = 20
//        for (index in 1 until args.size) {
//            args[index] = when (getTasks.parameterTypes[index]) {
//                Boolean::class.javaPrimitiveType -> false
//                Int::class.javaPrimitiveType -> if (index == getTasks.parameterTypes.lastIndex) displayId else 0
//                else -> null
//            }
//        }
//        val tasks = runCatching {
//            (getTasks.invoke(service, *args) as? List<*>)?.filterIsInstance<Any>().orEmpty()
//        }.getOrDefault(emptyList())
//
//        val task = tasks.firstOrNull { taskDisplayId(it) == displayId } ?: return
//        val taskId = readInt(task, "taskId") ?: return
//        val resizeTask = service.javaClass.methods.firstOrNull { method ->
//            method.name == "resizeTask" &&
//                    method.parameterTypes.size == 3 &&
//                    method.parameterTypes[0] == Int::class.javaPrimitiveType &&
//                    method.parameterTypes[1] == Rect::class.java
//        } ?: return
//        resizeTask.invoke(service, taskId, bounds, 0)
//    }
//
//    private fun taskDisplayId(task: Any): Int? = readInt(task, "displayId")
//
//    private fun readInt(instance: Any, fieldName: String): Int? {
//        var type: Class<*>? = instance.javaClass
//        while (type != null) {
//            runCatching {
//                val field = type.getDeclaredField(fieldName)
//                field.isAccessible = true
//                return field.getInt(instance)
//            }
//            type = type.superclass
//        }
//        return null
//    }
//}
