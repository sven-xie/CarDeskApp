//package com.sven.cardesk.core.display
//
//import android.app.ActivityOptions
//import android.content.Context
//import android.content.Intent
//import android.util.Log
//import com.sven.cardesk.core.log.AppLog
//import com.sven.cardesk.input.InputClient
//import com.sven.cardesk.data.BaseBean
//import com.sven.cardesk.superserver.MySuperServerClient
//import com.sven.cardesk.superserver.SuperServerApi
//import com.sven.cardesk.userservice.UserServiceClient
//
///**
// * 面向拒绝 `startActivity(...setLaunchDisplayId())` 的应用的兼容启动器。
// *
// * 对应 CarPhoneExtention 的实现：
// * 1. 优先使用特权 app_process server（通过 su 启动），在该进程中以与
// *    UID 匹配的调用包名（null/shell）调用 IActivityManager.startActivityAsUser，
// *    且 ActivityOptions 只携带 launchDisplayId。
// * 2. 回退到进程内 binder 调用，使用本应用自身的包名/UID。这是平台签名构建
// *    使用的路径，可避免 `am` CLI 的包名/UID 不匹配问题。
// *
// * 刻意不额外使用 ActivityOptions 的窗口/显示标记：部分 ROM 会拒绝这些标记，
// * 并在 startActivityAsUser 中抛出异常。
// */
//object ScrcpyAppLauncher {
//
//    data class Outcome(
//        val success: Boolean,
//        val usedPrivilegedPath: Boolean,
//        val message: String? = null
//    ) : BaseBean()
//
//    fun launch(
//        context: Context,
//        packageName: String,
//        displayId: Int,
//        inputClient: InputClient? = null
//    ): Outcome {
//        if (displayId == android.view.Display.DEFAULT_DISPLAY) {
//            AppLog.logW("ScrcpyAppLauncher 前置检查失败：displayId 无效（默认屏幕），packageName=$packageName")
//            return Outcome(false, false, "invalid display")
//        }
//
//        // 上一次 startActivity 可能已成功但抛出异常，或应用可能已在默认屏幕上启动。
//        // 在创建新实例之前先复用它。
//        if (SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)) {
//            AppLog.logI("ScrcpyAppLauncher $packageName 已存在于 displayId=$displayId，直接复用")
//            return Outcome(true, false)
//        }
//        if (SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId) > 0 &&
//            waitForTaskOnDisplay(packageName, displayId, 1_200L)
//        ) {
//            AppLog.logI("ScrcpyAppLauncher 已把 $packageName 的任务迁移到 displayId=$displayId")
//            return Outcome(true, false)
//        }
//        if (SecondaryDisplayManager.hasTaskForPackage(packageName)) {
//            waitForTaskOnDisplay(packageName, displayId, 1_200L)
//            if (SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)) {
//                return Outcome(true, false)
//            }
//        }
//
//        val launchIntent = resolveLaunchIntent(context, packageName)
//            ?: run {
//                AppLog.logW("ScrcpyAppLauncher 前置检查失败：未找到 $packageName 的启动 Intent")
//                return Outcome(false, false, "no launch intent")
//            }
//
//        // 0) 重试公开 API，但只带 launchDisplayId。主启动流程还会设置
//        // launchBounds，部分不可调整大小的应用/ROM 会拒绝该参数。
//        val displayOnlyStarted = runCatching {
//            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
//            context.startActivity(launchIntent, options.toBundle())
//            true
//        }.getOrElse {
//            Log.w(TAG, "Display-only startActivity failed", it)
//            false
//        }
//        if (displayOnlyStarted) {
//            if (waitForTaskOnDisplay(packageName, displayId, 2_500L)) {
//                return Outcome(true, false)
//            }
//            if (moveExistingTask(packageName, displayId)) {
//                return Outcome(true, false)
//            }
//        }
//
//        // 1) CarPhoneExtention/shizuku 风格的特权 app_process server。
//        if (inputClient != null) {
//            val connected = inputClient.isConnected() ||
//                    runCatching { inputClient.start() }.getOrDefault(false)
//            if (connected) {
//                val started = runCatching {
//                    inputClient.sendStartActivity(launchIntent, displayId, false)
//                }.getOrDefault(false)
//                if (started) {
//                    if (waitForTaskOnDisplay(packageName, displayId, 3_000L)) {
//                        return Outcome(true, true)
//                    }
//                    if (moveExistingTask(packageName, displayId)) {
//                        return Outcome(true, true)
//                    }
//                }
//                if (SecondaryDisplayManager.hasTaskForPackage(packageName)) {
//                    val restarted = runCatching {
//                        inputClient.sendStartActivity(launchIntent, displayId, true)
//                    }.getOrDefault(false)
//                    if (restarted &&
//                        waitForTaskOnDisplay(packageName, displayId, 3_000L)
//                    ) {
//                        return Outcome(true, true)
//                    }
//                    if (moveExistingTask(packageName, displayId)) {
//                        return Outcome(true, true)
//                    }
//                }
//            }
//        }
//
//        // 2) 进程内 binder 调用。在平台签名/priv-app 构建上可用；其 callingPackage
//        // 与本进程 UID 匹配，而 `am` shell 命令则不然。
//        val inAppStarted = InAppLauncher.start(context, launchIntent, displayId)
//        if (inAppStarted) {
//            if (waitForTaskOnDisplay(packageName, displayId, 3_000L)) {
//                return Outcome(true, false)
//            }
//            if (moveExistingTask(packageName, displayId)) {
//                return Outcome(true, false)
//            }
//            // startActivityAsUser 已成功返回；部分 ROM 无法在虚拟屏枚举任务，
//            // 此时以 Binder 调用结果为准，避免误报启动失败。
//            return Outcome(true, false)
//        }
//
//        if (moveExistingTask(packageName, displayId)) {
//            return Outcome(true, false)
//        }
//        AppLog.logW("ScrcpyAppLauncher 启动 $packageName 到 displayId=$displayId 失败：无法放置任务")
//        return Outcome(false, false, "unable to place task on display $displayId")
//    }
//
//    fun resolveLaunchIntent(context: Context, packageName: String): Intent? {
//        val launchIntent = runCatching {
//            context.packageManager.getLaunchIntentForPackage(packageName)
//        }.getOrNull() ?: return null
//        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
//        return launchIntent
//    }
//
//    private fun moveExistingTask(packageName: String, displayId: Int): Boolean {
//        if (SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId) > 0 &&
//            waitForTaskOnDisplay(packageName, displayId, 1_500L)
//        ) {
//            return true
//        }
//        return SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)
//    }
//
//    private fun waitForTaskOnDisplay(
//        packageName: String,
//        displayId: Int,
//        timeoutMs: Long
//    ): Boolean {
//        val deadline = System.currentTimeMillis() + timeoutMs
//        while (System.currentTimeMillis() < deadline) {
//            if (SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)) return true
//            Thread.sleep(POLL_INTERVAL_MS)
//        }
//        return SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)
//    }
//
//    private object InAppLauncher {
//
//        fun start(context: Context, intent: Intent, displayId: Int): Boolean {
//            // 优先通过 MySuperServer（root/shell）调用 IActivityManager，
//            // 这样可以规避部分 ROM 对调用方包名 / UID 的校验。
//            if (startViaSuperServer(context, intent, displayId)) {
//                return true
//            }
//            return startInProcess(context, intent, displayId)
//        }
//
//        private fun startViaSuperServer(
//            context: Context,
//            intent: Intent,
//            displayId: Int
//        ): Boolean {
//            return runCatching {
//                // 优先通过 APP 自定义的 UserService（运行在 MySuperServer 进程）
//                // 启动 Activity，直接获得 shell 权限。
//                if (UserServiceClient.startActivity(context, intent, displayId)) {
//                    return true
//                }
//                if (!MySuperServerClient.ensureStarted(context, 8_000L)) {
//                    return false
//                }
//                val service = SuperServerApi.getActivityManager() ?: return false
//                val iApplicationThread = Class.forName("android.app.IApplicationThread")
//                val profilerInfo = Class.forName("android.app.ProfilerInfo")
//                val method = service.javaClass.getMethod(
//                    "startActivityAsUser",
//                    iApplicationThread,
//                    String::class.java,
//                    Intent::class.java,
//                    String::class.java,
//                    android.os.IBinder::class.java,
//                    String::class.java,
//                    Int::class.javaPrimitiveType,
//                    Int::class.javaPrimitiveType,
//                    profilerInfo,
//                    android.os.Bundle::class.java,
//                    Int::class.javaPrimitiveType
//                )
//                val options = ActivityOptions.makeBasic()
//                    .setLaunchDisplayId(displayId)
//                    .toBundle()
//                // MySuperServer 通常以 shell(2000) 身份运行；调用包名必须属于
//                // 服务进程 uid。依次尝试 shell / null / 应用自身包名。
//                val callingPackages = arrayOf<String?>(
//                    "com.android.shell",
//                    null,
//                    context.packageName
//                )
//                for (callingPackage in callingPackages) {
//                    val result = runCatching {
//                        method.invoke(
//                            service,
//                            null,
//                            callingPackage,
//                            intent,
//                            null,
//                            null,
//                            null,
//                            0,
//                            0,
//                            null,
//                            options,
//                            -2
//                        ) as? Int
//                    }.onFailure {
//                        Log.w(TAG, "MySuperServer candidate=$callingPackage failed", it)
//                    }.getOrNull()
//                    if (result != null && result >= 0) {
//                        return true
//                    }
//                }
//                false
//            }.onFailure {
//                Log.w(TAG, "MySuperServer activity launch failed", it)
//            }.getOrDefault(false)
//        }
//
//        private fun startInProcess(context: Context, intent: Intent, displayId: Int): Boolean {
//            return runCatching {
//                val service = Class.forName("android.app.ActivityManager")
//                    .getMethod("getService")
//                    .invoke(null) ?: return false
//                val iApplicationThread = Class.forName("android.app.IApplicationThread")
//                val profilerInfo = Class.forName("android.app.ProfilerInfo")
//                val method = service.javaClass.getMethod(
//                    "startActivityAsUser",
//                    iApplicationThread,
//                    String::class.java,
//                    Intent::class.java,
//                    String::class.java,
//                    android.os.IBinder::class.java,
//                    String::class.java,
//                    Int::class.javaPrimitiveType,
//                    Int::class.javaPrimitiveType,
//                    profilerInfo,
//                    android.os.Bundle::class.java,
//                    Int::class.javaPrimitiveType
//                )
//                val options = ActivityOptions.makeBasic()
//                    .setLaunchDisplayId(displayId)
//                    .toBundle()
//                val result = method.invoke(
//                    service,
//                    null,
//                    context.packageName,
//                    intent,
//                    null,
//                    null,
//                    null,
//                    0,
//                    0,
//                    null,
//                    options,
//                    -2
//                ) as? Int ?: -1
//                result == 0
//            }.onFailure {
//                Log.w(TAG, "In-process binder launch failed", it)
//            }.getOrDefault(false)
//        }
//    }
//
//    private const val TAG = "ScrcpyAppLauncher"
//    private const val POLL_INTERVAL_MS = 250L
//}
