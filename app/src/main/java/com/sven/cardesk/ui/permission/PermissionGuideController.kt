package com.sven.cardesk.ui.permission

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.location.LocationProvider
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.DialogPermissionGuideBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.media.MediaNotificationAccess

/**
 * 首次启动的权限引导。
 *
 * 先展示所有待授权权限及用途，然后逐项申请；每项授权完成后重新检测并进入下一项。
 * 拒绝时保留当前步骤并提示必须授权；运行时权限被永久拒绝或特殊权限未开启时，
 * 引导用户前往系统设置，返回后自动重新检测。
 */
class PermissionGuideController(
    private val activity: AppCompatActivity,
    private val preferences: DesktopPreferences,
    private val onPermissionsChanged: () -> Unit
) {

    private data class PermissionSpec(
        val key: String,
        val titleRes: Int,
        val reasonRes: Int,
        val runtimePermissions: List<String> = emptyList(),
        val isGranted: () -> Boolean,
        val openSpecialSettings: (() -> Unit)? = null
    ) {
        val isSpecial: Boolean
            get() = openSpecialSettings != null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val singlePermissionLauncher: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            onPermissionRequestResult()
        }
    private val multiplePermissionLauncher:
            ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            onPermissionRequestResult()
        }

    private var allSpecs: List<PermissionSpec> = emptyList()
    private var pendingSpecs: List<PermissionSpec> = emptyList()
    private var stepIndex = 0
    private var pendingSpecKey: String? = null
    private var awaitingSettingsKey: String? = null
    private val attempts = mutableMapOf<String, Int>()
    private var sequence = 0
    private var started = false

    fun startIfNeeded() {
        if (started) return
        started = true
        if (preferences.permissionGuideCompleted) return

        allSpecs = buildRequiredSpecs()
        pendingSpecs = allSpecs.filterNot { it.isGranted() }
        if (pendingSpecs.isEmpty()) {
            preferences.permissionGuideCompleted = true
            onPermissionsChanged()
            showCompletedDialog()
            return
        }
        showOverviewDialog()
    }

    /** 从系统设置页返回时继续当前步骤。 */
    fun onResume() {
        val key = awaitingSettingsKey ?: return
        val spec = pendingSpecs.firstOrNull { it.key == key } ?: return
        mainHandler.postDelayed({
            if (awaitingSettingsKey != key) return@postDelayed
            if (spec.isGranted()) {
                awaitingSettingsKey = null
                onPermissionsChanged()
                advanceToNextStep()
            } else {
                awaitingSettingsKey = null
                showDeniedDialog(spec, fromSettings = true)
            }
        }, SETTINGS_RECHECK_DELAY_MS)
    }

    // ---------------------------------------------------------------- 权限清单

    private fun buildRequiredSpecs(): List<PermissionSpec> {
        val specs = mutableListOf<PermissionSpec>()
        specs += PermissionSpec(
            key = "location",
            titleRes = R.string.permission_location_title,
            reasonRes = R.string.permission_location_reason,
            runtimePermissions = listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ),
            isGranted = { LocationProvider.hasPermission(activity) }
        )
        if (preferences.voiceAssistantEnabled ||
            (preferences.orderAssistantEnabled && preferences.orderAssistantVoiceInput)
        ) {
            specs += PermissionSpec(
                key = "microphone",
                titleRes = R.string.permission_microphone_title,
                reasonRes = R.string.permission_microphone_reason,
                runtimePermissions = listOf(Manifest.permission.RECORD_AUDIO),
                isGranted = { isGranted(Manifest.permission.RECORD_AUDIO) }
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            specs += PermissionSpec(
                key = "bluetooth",
                titleRes = R.string.permission_bluetooth_title,
                reasonRes = R.string.permission_bluetooth_reason,
                runtimePermissions = listOf(Manifest.permission.BLUETOOTH_CONNECT),
                isGranted = { isGranted(Manifest.permission.BLUETOOTH_CONNECT) }
            )
        }
        if (activity.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
            specs += PermissionSpec(
                key = "phone",
                titleRes = R.string.permission_phone_title,
                reasonRes = R.string.permission_phone_reason,
                runtimePermissions = listOf(Manifest.permission.READ_PHONE_STATE),
                isGranted = { isGranted(Manifest.permission.READ_PHONE_STATE) }
            )
        }
        specs += PermissionSpec(
            key = "overlay",
            titleRes = R.string.permission_overlay_title,
            reasonRes = R.string.permission_overlay_reason,
            isGranted = { Settings.canDrawOverlays(activity) },
            openSpecialSettings = {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivity(intent)
            }
        )
        specs += PermissionSpec(
            key = "notification",
            titleRes = R.string.permission_notification_title,
            reasonRes = R.string.permission_notification_reason,
            isGranted = { MediaNotificationAccess.isEnabled(activity) },
            openSpecialSettings = { MediaNotificationAccess.openSettings(activity) }
        )
        return specs
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(activity, permission) ==
                PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- 弹窗

    private fun showOverviewDialog() {
        val token = nextToken("permission_overview")
        val config = AppDialogConfig(
            title = activity.getString(R.string.permission_guide_title),
            message = buildOverviewMessage(pendingSpecs),
            cancelText = activity.getString(R.string.permission_guide_later),
            confirmText = activity.getString(R.string.permission_guide_start),
            widthDp = DIALOG_WIDTH_DP,
            dismissOnTouchOutside = false,
            dismissOnBack = false,
            token = token
        )
        AppDialogManager.showCustom(
            activity,
            config,
            { inflater, parent ->
                val binding = DialogPermissionGuideBinding.inflate(inflater, parent, false)
                bindProgress(
                    binding,
                    total = allSpecs.size,
                    active = allSpecs.count { it.isGranted() },
                    label = activity.getString(
                        R.string.permission_guide_overview_progress,
                        allSpecs.count { it.isGranted() },
                        allSpecs.size
                    )
                )
                binding.root
            },
            onCancel = { AppLog.logI("PermissionGuide 用户稍后设置权限") },
            onConfirm = {
                stepIndex = 0
                mainHandler.post { advanceToNextStep() }
            }
        )
    }

    private fun showStepDialog(spec: PermissionSpec) {
        if (stepIndex >= pendingSpecs.size) {
            completeGuide()
            return
        }
        val token = nextToken("permission_step_${spec.key}")
        val message = SpannableStringBuilder(activity.getString(spec.reasonRes))
            .append("\n\n")
            .append(
                activity.getString(
                    if (spec.isSpecial) R.string.permission_guide_special_hint
                    else R.string.permission_guide_request_hint
                )
            )
        val config = AppDialogConfig(
            title = activity.getString(spec.titleRes),
            message = message,
            cancelText = activity.getString(R.string.permission_guide_later),
            confirmText = activity.getString(
                if (spec.isSpecial) R.string.permission_guide_go_settings
                else R.string.permission_guide_authorize
            ),
            widthDp = DIALOG_WIDTH_DP,
            dismissOnTouchOutside = false,
            dismissOnBack = false,
            token = token
        )
        AppDialogManager.showCustom(
            activity,
            config,
            { inflater, parent ->
                val binding = DialogPermissionGuideBinding.inflate(inflater, parent, false)
                bindProgress(
                    binding,
                    total = pendingSpecs.size,
                    active = (stepIndex + 1).coerceAtMost(pendingSpecs.size),
                    label = activity.getString(
                        R.string.permission_guide_step_progress,
                        stepIndex + 1,
                        pendingSpecs.size
                    )
                )
                binding.root
            },
            onCancel = { AppLog.logI("PermissionGuide 用户稍后设置 ${spec.key}") },
            onConfirm = {
                AppLog.logI("PermissionGuide 请求权限 ${spec.key}")
                requestPermission(spec)
            }
        )
    }

    private fun showDeniedDialog(spec: PermissionSpec, fromSettings: Boolean) {
        val permanent = spec.isSpecial || fromSettings || isPermanentlyDenied(spec)
        val errorRes = when {
            spec.isSpecial -> R.string.permission_guide_denied_special
            permanent && fromSettings -> R.string.permission_guide_denied_again
            permanent -> R.string.permission_guide_denied_permanent
            else -> R.string.permission_guide_denied_runtime
        }
        val hintRes = when {
            spec.isSpecial -> R.string.permission_guide_special_hint
            permanent -> R.string.permission_guide_settings_hint
            else -> R.string.permission_guide_retry_hint
        }
        val message = SpannableStringBuilder(activity.getString(spec.reasonRes))
            .append("\n\n")
        val errorStart = message.length
        message.append(activity.getString(errorRes))
        message.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(activity, R.color.accent_red)),
            errorStart,
            message.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        message.append("\n").append(activity.getString(hintRes))

        val token = nextToken("permission_denied_${spec.key}")
        val config = AppDialogConfig(
            title = activity.getString(spec.titleRes),
            message = message,
            cancelText = activity.getString(R.string.permission_guide_later),
            confirmText = activity.getString(
                if (permanent) R.string.permission_guide_go_settings
                else R.string.permission_guide_retry
            ),
            widthDp = DIALOG_WIDTH_DP,
            dismissOnTouchOutside = false,
            dismissOnBack = false,
            token = token
        )
        AppDialogManager.showCustom(
            activity,
            config,
            { inflater, parent ->
                val binding = DialogPermissionGuideBinding.inflate(inflater, parent, false)
                bindProgress(
                    binding,
                    total = pendingSpecs.size,
                    active = (stepIndex + 1).coerceAtMost(pendingSpecs.size),
                    label = activity.getString(
                        R.string.permission_guide_step_progress,
                        stepIndex + 1,
                        pendingSpecs.size
                    )
                )
                binding.root
            },
            onCancel = { AppLog.logI("PermissionGuide 用户稍后设置 ${spec.key}") },
            onConfirm = {
                if (permanent) {
                    openSettings(spec)
                } else {
                    requestPermission(spec)
                }
            }
        )
    }

    private fun showCompletedDialog() {
        val token = nextToken("permission_complete")
        val config = AppDialogConfig(
            title = activity.getString(R.string.permission_guide_complete_title),
            message = activity.getString(R.string.permission_guide_complete_message),
            confirmText = activity.getString(R.string.permission_guide_finish),
            widthDp = DIALOG_WIDTH_DP,
            dismissOnTouchOutside = false,
            dismissOnBack = false,
            token = token
        )
        AppDialogManager.showCustom(
            activity,
            config,
            { inflater, parent ->
                val binding = DialogPermissionGuideBinding.inflate(inflater, parent, false)
                bindProgress(
                    binding,
                    total = allSpecs.size,
                    active = allSpecs.size,
                    label = activity.getString(
                        R.string.permission_guide_overview_progress,
                        allSpecs.size,
                        allSpecs.size
                    )
                )
                binding.root
            }
        )
    }

    // ---------------------------------------------------------------- 授权流程

    private fun requestPermission(spec: PermissionSpec) {
        if (spec.isSpecial) {
            openSettings(spec)
            return
        }
        if (spec.runtimePermissions.isEmpty()) return
        attempts[spec.key] = (attempts[spec.key] ?: 0) + 1
        pendingSpecKey = spec.key
        if (spec.runtimePermissions.size == 1) {
            singlePermissionLauncher.launch(spec.runtimePermissions.first())
        } else {
            multiplePermissionLauncher.launch(spec.runtimePermissions.toTypedArray())
        }
    }

    private fun onPermissionRequestResult() {
        val key = pendingSpecKey ?: return
        pendingSpecKey = null
        val spec = pendingSpecs.firstOrNull { it.key == key } ?: return
        if (spec.isGranted()) {
            AppLog.logI("PermissionGuide 权限已通过 ${spec.key}")
            onPermissionsChanged()
            advanceToNextStep()
        } else {
            AppLog.logW("PermissionGuide 权限未通过 ${spec.key}")
            showDeniedDialog(spec, fromSettings = false)
        }
    }

    private fun advanceToNextStep() {
        while (stepIndex < pendingSpecs.size && pendingSpecs[stepIndex].isGranted()) {
            stepIndex++
        }
        if (stepIndex >= pendingSpecs.size) {
            completeGuide()
        } else {
            showStepDialog(pendingSpecs[stepIndex])
        }
    }

    private fun completeGuide() {
        preferences.permissionGuideCompleted = true
        AppLog.logI("PermissionGuide 所有必要权限已通过")
        onPermissionsChanged()
        showCompletedDialog()
    }

    private fun openSettings(spec: PermissionSpec) {
        awaitingSettingsKey = spec.key
        runCatching {
            spec.openSpecialSettings?.invoke()
                ?: activity.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${activity.packageName}")
                    )
                )
        }.onFailure {
            awaitingSettingsKey = null
            AppLog.logW("PermissionGuide 打开权限设置失败：${it.message}")
            showDeniedDialog(spec, fromSettings = true)
        }
    }

    private fun isPermanentlyDenied(spec: PermissionSpec): Boolean {
        if (spec.isSpecial) return false
        if ((attempts[spec.key] ?: 0) < 2) return false
        return spec.runtimePermissions.all { permission ->
            !isGranted(permission) &&
                    !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
        }
    }

    // ---------------------------------------------------------------- 文案 / 进度

    private fun buildOverviewMessage(specs: List<PermissionSpec>): CharSequence {
        val builder = SpannableStringBuilder()
            .append(activity.getString(R.string.permission_guide_overview_intro))
            .append("\n\n")
        specs.forEach { spec ->
            val start = builder.length
            builder.append("• ").append(activity.getString(spec.titleRes))
            builder.setSpan(
                StyleSpan(Typeface.BOLD),
                start,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            builder.append("：")
                .append(activity.getString(spec.reasonRes))
                .append("\n")
        }
        builder.append("\n")
            .append(activity.getString(R.string.permission_guide_overview_footer))
        return builder
    }

    private fun bindProgress(
        binding: DialogPermissionGuideBinding,
        total: Int,
        active: Int,
        label: String
    ) {
        binding.permissionGuideStep.text = label
        val container: LinearLayout = binding.permissionGuideProgress
        container.removeAllViews()
        if (total <= 0) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        val activeColor = ContextCompat.getColor(activity, R.color.common_main_btn_bg)
        val inactiveColor = ContextCompat.getColor(activity, R.color.card_stroke)
        val radius = dpFloat(2f)
        repeat(total) { index ->
            val segment = View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    1f
                ).apply {
                    if (index > 0) marginStart = dp(4)
                }
                background = GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(if (index < active) activeColor else inactiveColor)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            container.addView(segment)
        }
        container.gravity = Gravity.CENTER_VERTICAL
    }

    private fun nextToken(prefix: String): String = "${prefix}_${++sequence}"

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private fun dpFloat(value: Float): Float =
        value * activity.resources.displayMetrics.density

    private companion object {
        const val DIALOG_WIDTH_DP = 560
        const val SETTINGS_RECHECK_DELAY_MS = 350L
    }
}
