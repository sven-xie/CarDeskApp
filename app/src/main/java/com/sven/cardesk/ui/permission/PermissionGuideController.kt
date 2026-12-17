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
import com.sven.cardesk.account.LoginQrActivity
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.location.LocationProvider
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.DialogPermissionGuideBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.media.MediaNotificationAccess
import com.sven.cardesk.utils.ToastUtils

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
    private val qrLoginLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (LoginStore.isLoggedIn(activity)) {
                AppLog.logI("PermissionGuide 微信扫码登录成功")
                showCompletedDialog()
            } else {
                AppLog.logW("PermissionGuide 微信扫码登录未完成")
                showLoginPrompt(denied = true)
            }
        }

    private var allSpecs: List<PermissionSpec> = emptyList()
    private var pendingSpecs: List<PermissionSpec> = emptyList()
    private var totalSteps = 0
    private var stepIndex = 0
    private var pendingSpecKey: String? = null
    private var awaitingSettingsKey: String? = null
    private val attempts = mutableMapOf<String, Int>()
    private var sequence = 0
    private var started = false
    private var activeDialogToken: String? = null

    fun startIfNeeded() {
        if (started) return
        started = true

        allSpecs = buildRequiredSpecs()
        pendingSpecs = allSpecs.filterNot { it.isGranted() }
        val completed = preferences.permissionGuideCompleted
        if (completed && pendingSpecs.isEmpty()) {
            if (!LoginStore.isLoggedIn(activity)) {
                showLoginPrompt(denied = false)
            }
            return
        }
        if (completed && pendingSpecs.isNotEmpty()) {
            // 必要权限被关闭后重新进入强制引导，不能因为首次设置完成就跳过。
            AppLog.logW("PermissionGuide 检测到必要权限被关闭，重新强制引导")
            preferences.permissionGuideCompleted = false
        }

        totalSteps = pendingSpecs.size
        if (pendingSpecs.isEmpty()) {
            // 权限已经全部开启：结束强制引导，再单独询问是否登录账号。
            preferences.permissionGuideCompleted = true
            onPermissionsChanged()
            if (LoginStore.isLoggedIn(activity)) {
                showCompletedDialog()
            } else {
                showLoginPrompt(denied = false)
            }
            return
        }
        showOverviewDialog()
    }

    /** 从系统设置页返回时继续当前步骤。 */
    fun onResume() {
        val key = awaitingSettingsKey
        if (key == null) {
            // 已完成引导后，如果用户又在系统设置里关闭了必要权限，
            // 回到 APP 时重新进入强制引导，不能继续使用桌面。
            if (started && preferences.permissionGuideCompleted &&
                !hasAllRequiredPermissions()
            ) {
                AppLog.logW("PermissionGuide 检测到必要权限被关闭，重新强制引导")
                preferences.permissionGuideCompleted = false
                started = false
                dismissActiveDialog()
                mainHandler.post { startIfNeeded() }
            }
            return
        }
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
        if (preferences.voiceAssistantEnabled) {
            specs += PermissionSpec(
                key = "microphone",
                titleRes = R.string.permission_microphone_title,
                reasonRes = R.string.permission_microphone_reason,
                runtimePermissions = listOf(Manifest.permission.RECORD_AUDIO),
                isGranted = { isGranted(Manifest.permission.RECORD_AUDIO) }
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            specs += PermissionSpec(
                key = "notifications",
                titleRes = R.string.permission_post_notifications_title,
                reasonRes = R.string.permission_post_notifications_reason,
                runtimePermissions = listOf(Manifest.permission.POST_NOTIFICATIONS),
                isGranted = { isGranted(Manifest.permission.POST_NOTIFICATIONS) }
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
        if (canOpenWriteSettings()) {
            specs += PermissionSpec(
                key = "write_settings",
                titleRes = R.string.permission_write_settings_title,
                reasonRes = R.string.permission_write_settings_reason,
                isGranted = { Settings.System.canWrite(activity) },
                openSpecialSettings = { activity.startActivity(writeSettingsIntent()) }
            )
        }
        return specs
    }

    private fun writeSettingsIntent(): Intent = Intent(
        Settings.ACTION_MANAGE_WRITE_SETTINGS,
        Uri.parse("package:${activity.packageName}")
    )

    /** 部分定制系统没有“修改系统设置”入口，缺少入口时不做强制要求，避免死循环。 */
    private fun canOpenWriteSettings(): Boolean =
        writeSettingsIntent().resolveActivity(activity.packageManager) != null

    /** 全部必需权限是否已经满足；MainActivity 用它做功能启动门禁。 */
    fun hasAllRequiredPermissions(): Boolean =
        buildRequiredSpecs().all { it.isGranted() }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(activity, permission) ==
                PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- 弹窗

    private fun showOverviewDialog() {
        val token = nextToken("permission_overview")
        activeDialogToken = token
        val config = AppDialogConfig(
            title = activity.getString(R.string.permission_guide_title),
            message = buildOverviewMessage(
                allSpecs,
                !LoginStore.isLoggedIn(activity)
            ),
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
            onConfirm = {
                stepIndex = 0
                mainHandler.post { advanceToNextStep() }
            }
        )
    }

    private fun showStepDialog(spec: PermissionSpec) {
        if (stepIndex >= pendingSpecs.size) {
            finishPermissionsAndShowLogin()
            return
        }
        val token = nextToken("permission_step_${spec.key}")
        activeDialogToken = token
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
                    total = totalSteps,
                    active = (stepIndex + 1).coerceAtMost(totalSteps),
                    label = activity.getString(
                        R.string.permission_guide_step_progress,
                        stepIndex + 1,
                        totalSteps
                    )
                )
                binding.root
            },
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
        activeDialogToken = token
        val config = AppDialogConfig(
            title = activity.getString(spec.titleRes),
            message = message,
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
                    total = totalSteps,
                    active = (stepIndex + 1).coerceAtMost(totalSteps),
                    label = activity.getString(
                        R.string.permission_guide_step_progress,
                        stepIndex + 1,
                        totalSteps
                    )
                )
                binding.root
            },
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
        activeDialogToken = token
        val total = maxOf(totalSteps, allSpecs.size)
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
                    total = total,
                    active = total,
                    label = activity.getString(R.string.permission_guide_complete_progress)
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
            finishPermissionsAndShowLogin()
        } else {
            showStepDialog(pendingSpecs[stepIndex])
        }
    }

    /** 必要权限全部通过后结束强制引导；登录作为独立可选提示。 */
    private fun finishPermissionsAndShowLogin() {
        if (!hasAllRequiredPermissions()) {
            // 引导过程中权限可能又被关闭（例如用户从快捷设置里撤销），
            // 必须重新收集缺失项并回到对应步骤，不能直接结束引导。
            AppLog.logW("PermissionGuide 仍有必要权限未开启，重新检查")
            preferences.permissionGuideCompleted = false
            allSpecs = buildRequiredSpecs()
            pendingSpecs = allSpecs.filterNot { it.isGranted() }
            totalSteps = pendingSpecs.size
            stepIndex = 0
            advanceToNextStep()
            return
        }
        if (!preferences.permissionGuideCompleted) {
            preferences.permissionGuideCompleted = true
            AppLog.logI("PermissionGuide 所有必要权限已通过")
            onPermissionsChanged()
        }
        if (LoginStore.isLoggedIn(activity)) {
            showCompletedDialog()
        } else {
            showLoginPrompt(denied = false)
        }
    }

    /** 最后一步登录提示：可以微信扫码登录，也可以稍后在设置页登录。 */
    private fun showLoginPrompt(denied: Boolean) {
        if (LoginStore.isLoggedIn(activity)) {
            showCompletedDialog()
            return
        }
        val message = SpannableStringBuilder(
            activity.getString(R.string.permission_guide_login_reason)
        ).append("\n\n")
        if (denied) {
            val errorStart = message.length
            message.append(activity.getString(R.string.permission_guide_login_denied))
            message.setSpan(
                ForegroundColorSpan(ContextCompat.getColor(activity, R.color.accent_red)),
                errorStart,
                message.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            message.append("\n")
        }
        message.append(activity.getString(R.string.permission_guide_login_hint))

        val token = nextToken("permission_login")
        activeDialogToken = token
        val config = AppDialogConfig(
            title = activity.getString(R.string.permission_guide_login_title),
            message = message,
            cancelText = activity.getString(R.string.permission_guide_login_later),
            confirmText = activity.getString(R.string.permission_guide_login_action),
            widthDp = DIALOG_WIDTH_DP,
            dismissOnTouchOutside = false,
            dismissOnBack = false,
            token = token
        )
        AppDialogManager.showConfirm(
            activity,
            config,
            onCancel = {
                ToastUtils.show(
                    activity,
                    "登录路径：首页左下角【车小伴】图标 - 设置页面 - 账号",
                    durationMs = 5000
                );
            },
            onConfirm = {
                AppLog.logI("PermissionGuide 打开微信扫码登录")
                qrLoginLauncher.launch(Intent(activity, LoginQrActivity::class.java))
            }
        )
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

    private fun buildOverviewMessage(
        specs: List<PermissionSpec>,
        loginOptional: Boolean
    ): CharSequence {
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
            builder.append("（")
                .append(
                    activity.getString(
                        if (spec.isGranted()) R.string.permission_guide_status_granted
                        else R.string.permission_guide_status_pending
                    )
                )
                .append("）：")
                .append(activity.getString(spec.reasonRes))
                .append("\n")
        }
        builder.append("\n")
            .append(activity.getString(R.string.permission_guide_overview_footer))
        if (loginOptional) {
            builder.append("\n")
                .append(activity.getString(R.string.permission_guide_login_after_permissions))
        }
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

    private fun dismissActiveDialog() {
        activeDialogToken?.let { AppDialogManager.dismiss(it) }
        activeDialogToken = null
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
