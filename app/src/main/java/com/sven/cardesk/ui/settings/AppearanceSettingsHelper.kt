package com.sven.cardesk.ui.settings

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Size
import android.view.View
import android.widget.ImageView
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.R
import com.sven.cardesk.core.eyecare.EyeCareController
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionAppearanceBinding
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.ToastUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 外观设置分组：护眼模式与桌面背景（图片 / 视频）。
 *
 * 同时用于设置页和桌面操作栏的“护眼模式”快捷弹窗，两处共用同一份布局、
 * 持久化配置与交互逻辑。主题固定为深色模式。
 */
class AppearanceSettingsHelper(
    private val activity: AppCompatActivity,
    private val preferences: DesktopPreferences,
    private val bindingProvider: () -> SettingsSectionAppearanceBinding?,
    /** 桌面快捷弹窗只展示护眼模式；设置页仍展示桌面背景。 */
    private val showBackground: Boolean = true
) {

    private val pickImage =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { applyBackground(it) }
        }

    private val pickVideo =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { applyBackground(it) }
        }

    /** 背景预览缓存：避免每次 setup / onResume 都重新解码大图。 */
    private var previewUriKey: String? = null
    private var previewDrawable: Drawable? = null
    private var previewName: String? = null
    private var previewRequestKey: String? = null
    private var previewJob: Job? = null

    fun setup() {
        applySectionMode()
        setupEyeCare()
        if (showBackground) {
            setupBackground()
            updateBackgroundUi()
        }
    }

    fun onResume() {
        refreshEyeCareUi()
        if (showBackground) {
            updateBackgroundUi()
        }
    }

    fun onPause() {
        if (!showBackground) return
        val binding = bindingProvider() ?: return
        (binding.backgroundPreviewImage.drawable as? AnimatedImageDrawable)?.stop()
    }

    private fun applySectionMode() {
        val binding = bindingProvider() ?: return
        if (showBackground) return
        binding.appearanceTitle.setText(R.string.settings_eye_care)
        binding.backgroundDivider.visibility = View.GONE
        binding.backgroundTitle.visibility = View.GONE
        binding.backgroundSummary.visibility = View.GONE
        binding.backgroundPreviewContainer.visibility = View.GONE
        binding.backgroundButtons.visibility = View.GONE
        binding.resetBackgroundButton.visibility = View.GONE
    }

    /** 弹窗关闭时停止动画 / 取消解码任务，避免继续持有已销毁的视图。 */
    fun release() {
        cancelPreviewJob()
        stopPreviewAnimation()
    }

    private fun toast(message: String) {
        ToastUtils.show(activity, message)
    }

    // ---------------------------------------------------------------- 护眼模式

    private fun setupEyeCare() {
        val binding = bindingProvider() ?: return
        binding.eyeCareSeekBar.max = 100
        binding.eyeCareSwitch.setOnClickListener {
            preferences.eyeCareEnabled = binding.eyeCareSwitch.isChecked
            AppLog.logI("SettingsActivity 护眼模式：${if (preferences.eyeCareEnabled) "开启" else "关闭"}")
            refreshEyeCareUi()
            EyeCareController.notifyChanged()
        }
        binding.eyeCareSeekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    preferences.eyeCareIntensity = progress
                    updateEyeCareIntensityLabel(progress)
                    EyeCareController.notifyChanged()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            }
        )
        binding.eyeCareAutoTimeSwitch.setOnClickListener {
            if (!preferences.eyeCareEnabled) {
                // 未开启护眼模式时不允许单独开启定时切换。
                binding.eyeCareAutoTimeSwitch.isChecked = false
                return@setOnClickListener
            }
            preferences.eyeCareAutoTimeEnabled = binding.eyeCareAutoTimeSwitch.isChecked
            AppLog.logI(
                "SettingsActivity 护眼定时切换：${if (preferences.eyeCareAutoTimeEnabled) "开启" else "关闭"}"
            )
            refreshEyeCareUi()
            EyeCareController.notifyChanged()
        }
        binding.eyeCareStartTimeGroup.setOnClickListener {
            if (!canEditEyeCareTime()) return@setOnClickListener
            showEyeCareTimePicker(sunrise = true)
        }
        binding.eyeCareEndTimeGroup.setOnClickListener {
            if (!canEditEyeCareTime()) return@setOnClickListener
            showEyeCareTimePicker(sunrise = false)
        }
        refreshEyeCareUi()
    }

    private fun canEditEyeCareTime(): Boolean =
        preferences.eyeCareEnabled && preferences.eyeCareAutoTimeEnabled

    private fun refreshEyeCareUi() {
        val binding = bindingProvider() ?: return
        val enabled = preferences.eyeCareEnabled
        val autoTime = preferences.eyeCareAutoTimeEnabled
        val intensity = preferences.eyeCareIntensity

        binding.eyeCareSwitch.isChecked = enabled
        binding.eyeCareSwitch.jumpDrawablesToCurrentState()

        binding.eyeCareOptions.alpha = if (enabled) 1f else 0.4f
        binding.eyeCareSeekBar.isEnabled = enabled
        binding.eyeCareSeekBar.progress = intensity
        updateEyeCareIntensityLabel(intensity)

        binding.eyeCareAutoTimeSwitch.isEnabled = enabled
        binding.eyeCareAutoTimeSwitch.isChecked = enabled && autoTime

        val timeEditable = enabled && autoTime
        binding.eyeCareTimeRow.alpha = if (timeEditable) 1f else 0.4f
        binding.eyeCareStartTimeGroup.isEnabled = timeEditable
        binding.eyeCareEndTimeGroup.isEnabled = timeEditable
        binding.eyeCareStartTime.text = preferences.eyeCareSunriseTime
        binding.eyeCareEndTime.text = preferences.eyeCareSunsetTime

        binding.eyeCareSummary.text = when {
            !enabled -> activity.getString(R.string.settings_eye_care_summary)
            autoTime -> activity.getString(R.string.settings_eye_care_summary_auto)
            else -> activity.getString(R.string.settings_eye_care_summary_active, intensity)
        }
    }

    private fun updateEyeCareIntensityLabel(progress: Int) {
        val binding = bindingProvider() ?: return
        binding.eyeCareIntensityValue.text =
            activity.getString(R.string.settings_eye_care_intensity_value, progress)
    }

    private fun showEyeCareTimePicker(sunrise: Boolean) {
        val titleRes = if (sunrise) {
            R.string.settings_eye_care_sunrise
        } else {
            R.string.settings_eye_care_sunset
        }
        val current = if (sunrise) {
            preferences.eyeCareSunriseTime
        } else {
            preferences.eyeCareSunsetTime
        }
        val invalidRes = if (sunrise) {
            R.string.settings_eye_care_sunrise_invalid
        } else {
            R.string.settings_eye_care_sunset_invalid
        }
        EyeCareTimePickerDialog(
            context = activity,
            title = activity.getString(titleRes),
            initialTime = current,
            validate = { hour, minute ->
                val time = EyeCareController.formatTime(hour, minute)
                if (sunrise) {
                    EyeCareController.isSunriseTimeValid(time)
                } else {
                    EyeCareController.isSunsetTimeValid(time)
                }
            },
            invalidMessage = activity.getString(invalidRes),
            onConfirm = { time ->
                AppLog.logI("SettingsActivity 护眼${activity.getString(titleRes)} -> $time")
                if (sunrise) {
                    preferences.eyeCareSunriseTime = time
                } else {
                    preferences.eyeCareSunsetTime = time
                }
                refreshEyeCareUi()
                EyeCareController.notifyChanged()
            }
        ).show()
    }

    private fun setupBackground() {
        val binding = bindingProvider() ?: return
        val screenWidth = DisplayUtils.getScreenWidth()
        val screenHeight = DisplayUtils.getScreenRealHeight()
        val layoutParams = binding.backgroundPreviewContainer.layoutParams
        layoutParams.width = (layoutParams.height * 1.0F / screenHeight * screenWidth).toInt()
        binding.backgroundPreviewContainer.layoutParams = layoutParams
        binding.pickImageButton.setOnClickListener {
            pickImage.launch(arrayOf("image/*"))
        }
        binding.pickVideoButton.setOnClickListener {
            pickVideo.launch(arrayOf("video/*"))
        }
        binding.resetBackgroundButton.setOnClickListener {
            preferences.clearBackground()
            updateBackgroundUi()
        }
    }

    private fun applyBackground(uri: Uri) {
        val mimeType = activity.contentResolver.getType(uri).orEmpty()
        val fileName = displayName(uri)?.lowercase(Locale.getDefault()).orEmpty()
        val type = when {
            mimeType.startsWith("image/") -> DesktopPreferences.BackgroundType.IMAGE
            mimeType.startsWith("video/") -> DesktopPreferences.BackgroundType.VIDEO
            fileName.endsWith(".gif") ||
                    fileName.endsWith(".webp") ||
                    fileName.endsWith(".png") ||
                    fileName.endsWith(".jpg") ||
                    fileName.endsWith(".jpeg") -> DesktopPreferences.BackgroundType.IMAGE

            fileName.endsWith(".mp4") ||
                    fileName.endsWith(".webm") ||
                    fileName.endsWith(".mkv") ||
                    fileName.endsWith(".mov") -> DesktopPreferences.BackgroundType.VIDEO

            else -> {
                AppLog.logW("SettingsActivity 无法识别的背景文件类型")
                toast(activity.getString(R.string.settings_background_unavailable))
                return
            }
        }
        AppLog.logI(
            "SettingsActivity 已选择" +
                    "${if (type == DesktopPreferences.BackgroundType.VIDEO) "视频" else "图片"}背景"
        )
        runCatching {
            activity.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        preferences.backgroundUri = uri.toString()
        preferences.backgroundType = type
        updateBackgroundUi()
        val label = displayName(uri) ?: activity.getString(
            if (type == DesktopPreferences.BackgroundType.VIDEO) {
                R.string.settings_background_type_video
            } else {
                R.string.settings_background_type_image
            }
        )
        toast(activity.getString(R.string.settings_background_selected, label))
    }

    private fun updateBackgroundUi() {
        val binding = bindingProvider() ?: return
        val uri = preferences.backgroundUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val type = preferences.backgroundType
        when {
            uri == null || type == null -> showDefaultPreview()
            type == DesktopPreferences.BackgroundType.VIDEO -> showVideoPreview(uri)
            else -> showImagePreview(uri)
        }
    }

    private fun showDefaultPreview() {
        val binding = bindingProvider() ?: return
        cancelPreviewJob()
        previewUriKey = null
        previewDrawable = null
        previewName = null
        binding.backgroundSummary.text =
            activity.getString(R.string.settings_background_default)
        stopPreviewAnimation()
        binding.backgroundPreviewImage.scaleType = ImageView.ScaleType.CENTER_CROP
        ImageViewCompat.setImageTintList(binding.backgroundPreviewImage, null)
        binding.backgroundPreviewImage.setImageResource(R.drawable.main_default_bg_1)
        binding.backgroundPreviewImage.visibility = View.VISIBLE
        binding.backgroundPreviewLabel.visibility = View.GONE
    }

    private fun showVideoPreview(uri: Uri) {
        val binding = bindingProvider() ?: return
        cancelPreviewJob()
        previewUriKey = null
        previewDrawable = null
        previewName = null
        val name = displayName(uri) ?: activity.getString(R.string.settings_background_type_video)
        binding.backgroundSummary.text =
            activity.getString(R.string.settings_background_selected, name)
        stopPreviewAnimation()
        binding.backgroundPreviewImage.scaleType = ImageView.ScaleType.CENTER
        ImageViewCompat.setImageTintList(
            binding.backgroundPreviewImage,
            ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.text_secondary)
            )
        )
        binding.backgroundPreviewImage.setImageResource(R.drawable.ic_video)
        binding.backgroundPreviewImage.visibility = View.VISIBLE
        binding.backgroundPreviewLabel.visibility = View.VISIBLE
        binding.backgroundPreviewLabel.text = name
    }

    private fun showImagePreview(uri: Uri) {
        val binding = bindingProvider() ?: return
        val key = uri.toString()
        val name = previewName?.takeIf { previewUriKey == key }
            ?: displayName(uri)
            ?: activity.getString(R.string.settings_background_type_image)
        previewName = name
        binding.backgroundSummary.text =
            activity.getString(R.string.settings_background_selected, name)
        binding.backgroundPreviewLabel.visibility = View.GONE
        binding.backgroundPreviewImage.scaleType = ImageView.ScaleType.CENTER_CROP

        val cached = previewDrawable
        if (previewUriKey == key && cached != null) {
            applyPreviewDrawable(cached, key)
            return
        }
        if (previewRequestKey == key) return

        cancelPreviewJob()
        previewRequestKey = key
        val previewParams = binding.backgroundPreviewContainer.layoutParams
        val maxWidth = binding.backgroundPreviewContainer.width
            .takeIf { it > 0 }
            ?: previewParams?.width?.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels
        val maxHeight = binding.backgroundPreviewContainer.height
            .takeIf { it > 0 }
            ?: previewParams?.height?.takeIf { it > 0 }
            ?: DisplayUtils.dip2px(activity, PREVIEW_HEIGHT_DP.toFloat())
        previewJob = activity.lifecycleScope.launch {
            // 大图 / GIF 解码放到 IO 线程，避免打开设置页时阻塞主线程。
            val drawable = withContext(Dispatchers.IO) {
                runCatching {
                    ImageDecoder.decodeDrawable(
                        ImageDecoder.createSource(activity.contentResolver, uri)
                    ) { decoder, info, _ ->
                        val target = previewTargetSize(info.size, maxWidth, maxHeight)
                        decoder.setTargetSize(target.width, target.height)
                    }
                }.onFailure {
                    AppLog.logW("SettingsActivity 背景预览解码失败：${it.message}")
                }.getOrNull()
            }
            if (previewRequestKey != key) return@launch
            previewRequestKey = null
            if (drawable == null) {
                previewUriKey = null
                previewDrawable = null
                stopPreviewAnimation()
                binding.backgroundPreviewImage.visibility = View.GONE
                binding.backgroundPreviewLabel.visibility = View.VISIBLE
                binding.backgroundPreviewLabel.text =
                    activity.getString(R.string.settings_background_unavailable)
                return@launch
            }
            previewUriKey = key
            previewDrawable = drawable
            applyPreviewDrawable(drawable, key)
        }
    }

    private fun applyPreviewDrawable(drawable: Drawable, key: String) {
        val binding = bindingProvider() ?: return
        val previous = binding.backgroundPreviewImage.drawable
        if (previous is AnimatedImageDrawable && previous !== drawable) {
            previous.stop()
        }
        ImageViewCompat.setImageTintList(binding.backgroundPreviewImage, null)
        binding.backgroundPreviewImage.scaleType = ImageView.ScaleType.CENTER_CROP
        if (binding.backgroundPreviewImage.drawable !== drawable) {
            binding.backgroundPreviewImage.setImageDrawable(drawable)
        }
        binding.backgroundPreviewImage.visibility = View.VISIBLE
        if (drawable is AnimatedImageDrawable) {
            drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
            if (!drawable.isRunning) {
                binding.backgroundPreviewImage.post {
                    if (previewUriKey == key) drawable.start()
                }
            }
        }
    }

    /** 按预览区域尺寸解码，避免整张原图进入内存。 */
    private fun previewTargetSize(source: Size, maxWidth: Int, maxHeight: Int): Size {
        if (source.width <= maxWidth && source.height <= maxHeight) return source
        val scale = min(
            maxWidth.toFloat() / source.width,
            maxHeight.toFloat() / source.height
        )
        return Size(
            (source.width * scale).roundToInt().coerceAtLeast(1),
            (source.height * scale).roundToInt().coerceAtLeast(1)
        )
    }

    private fun cancelPreviewJob() {
        previewJob?.cancel()
        previewJob = null
        previewRequestKey = null
    }

    private fun stopPreviewAnimation() {
        val binding = bindingProvider() ?: return
        (binding.backgroundPreviewImage.drawable as? AnimatedImageDrawable)?.stop()
    }

    private fun displayName(uri: Uri): String? {
        return runCatching {
            activity.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private companion object {
        const val PREVIEW_HEIGHT_DP = 170
    }
}
