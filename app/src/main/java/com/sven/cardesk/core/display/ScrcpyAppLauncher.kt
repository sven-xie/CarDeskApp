package com.sven.cardesk.core.display

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.util.Log
import com.sven.cardesk.input.InputClient

/**
 * Compatibility launcher for apps that reject `startActivity(...setLaunchDisplayId())`.
 *
 * Mirrors CarPhoneExtention:
 * 1. Prefer the privileged app_process server (started through su), where
 *    IActivityManager.startActivityAsUser is called with a calling package matching that
 *    process UID (null/shell) and ActivityOptions that only carries launchDisplayId.
 * 2. Fall back to an in-process binder call with this app's own package/UID. This is the path
 *    used by a platform-signed build and avoids the `am` CLI package/UID mismatch.
 *
 * Deliberately no extra ActivityOptions windowing/display flags are used: several ROMs reject
 * them and throw from startActivityAsUser.
 */
object ScrcpyAppLauncher {

    data class Outcome(
        val success: Boolean,
        val usedPrivilegedPath: Boolean,
        val message: String? = null
    )

    fun launch(
        context: Context,
        packageName: String,
        displayId: Int,
        inputClient: InputClient? = null
    ): Outcome {
        if (displayId == android.view.Display.DEFAULT_DISPLAY) {
            return Outcome(false, false, "invalid display")
        }

        // A previous startActivity may have succeeded despite throwing, or the app may have
        // been started on the default display. Reuse it before creating another instance.
        if (SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)) {
            return Outcome(true, false)
        }
        if (SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId) > 0 &&
            waitForTaskOnDisplay(packageName, displayId, 1_200L)
        ) {
            return Outcome(true, false)
        }
        if (SecondaryDisplayManager.hasTaskForPackage(packageName)) {
            waitForTaskOnDisplay(packageName, displayId, 1_200L)
            if (SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)) {
                return Outcome(true, false)
            }
        }

        val launchIntent = resolveLaunchIntent(context, packageName)
            ?: return Outcome(false, false, "no launch intent")

        // 0) Retry the normal public API but with launchDisplayId only. The primary launch also
        // sets launchBounds, which some non-resizable apps/ROMs reject.
        val displayOnlyStarted = runCatching {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            context.startActivity(launchIntent, options.toBundle())
            true
        }.getOrElse {
            Log.w(TAG, "Display-only startActivity failed", it)
            false
        }
        if (displayOnlyStarted) {
            if (waitForTaskOnDisplay(packageName, displayId, 2_500L)) {
                return Outcome(true, false)
            }
            if (moveExistingTask(packageName, displayId)) {
                return Outcome(true, false)
            }
        }

        // 1) CarPhoneExtention/shizuku-style privileged app_process server.
        if (inputClient != null) {
            val connected = inputClient.isConnected() ||
                    runCatching { inputClient.start() }.getOrDefault(false)
            if (connected) {
                val started = runCatching {
                    inputClient.sendStartActivity(launchIntent, displayId, false)
                }.getOrDefault(false)
                if (started) {
                    if (waitForTaskOnDisplay(packageName, displayId, 3_000L)) {
                        return Outcome(true, true)
                    }
                    if (moveExistingTask(packageName, displayId)) {
                        return Outcome(true, true)
                    }
                }
                if (SecondaryDisplayManager.hasTaskForPackage(packageName)) {
                    val restarted = runCatching {
                        inputClient.sendStartActivity(launchIntent, displayId, true)
                    }.getOrDefault(false)
                    if (restarted &&
                        waitForTaskOnDisplay(packageName, displayId, 3_000L)
                    ) {
                        return Outcome(true, true)
                    }
                    if (moveExistingTask(packageName, displayId)) {
                        return Outcome(true, true)
                    }
                }
            }
        }

        // 2) In-process binder call. Works on platform-signed/priv-app builds; callingPackage
        // matches this process UID, unlike the `am` shell command.
        val inAppStarted = InAppLauncher.start(context, launchIntent, displayId)
        if (inAppStarted) {
            if (waitForTaskOnDisplay(packageName, displayId, 3_000L)) {
                return Outcome(true, false)
            }
            if (moveExistingTask(packageName, displayId)) {
                return Outcome(true, false)
            }
        }

        if (moveExistingTask(packageName, displayId)) {
            return Outcome(true, false)
        }
        return Outcome(false, false, "unable to place task on display $displayId")
    }

    fun resolveLaunchIntent(context: Context, packageName: String): Intent? {
        val launchIntent = runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName)
        }.getOrNull() ?: return null
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return launchIntent
    }

    private fun moveExistingTask(packageName: String, displayId: Int): Boolean {
        if (SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId) > 0 &&
            waitForTaskOnDisplay(packageName, displayId, 1_500L)
        ) {
            return true
        }
        return SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)
    }

    private fun waitForTaskOnDisplay(
        packageName: String,
        displayId: Int,
        timeoutMs: Long
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)
    }

    private object InAppLauncher {

        fun start(context: Context, intent: Intent, displayId: Int): Boolean {
            return runCatching {
                val service = Class.forName("android.app.ActivityManager")
                    .getMethod("getService")
                    .invoke(null) ?: return false
                val iApplicationThread = Class.forName("android.app.IApplicationThread")
                val profilerInfo = Class.forName("android.app.ProfilerInfo")
                val method = service.javaClass.getMethod(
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
                val options = ActivityOptions.makeBasic()
                    .setLaunchDisplayId(displayId)
                    .toBundle()
                val result = method.invoke(
                    service,
                    null,
                    context.packageName,
                    intent,
                    null,
                    null,
                    null,
                    0,
                    0,
                    null,
                    options,
                    -2
                ) as? Int ?: -1
                result == 0
            }.onFailure {
                Log.w(TAG, "In-process binder launch failed", it)
            }.getOrDefault(false)
        }
    }

    private const val TAG = "ScrcpyAppLauncher"
    private const val POLL_INTERVAL_MS = 250L
}
