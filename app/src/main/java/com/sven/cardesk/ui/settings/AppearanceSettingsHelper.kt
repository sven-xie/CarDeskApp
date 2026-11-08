package com.sven.cardesk.ui.settings

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.provider.OpenableColumns
import android.view.View
import android.widget.ImageView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.theme.ThemeController
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionAppearanceBinding
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.utils.DisplayUtils
import java.util.Locale

/**
 * 外观设置分组：深浅色主题与桌面背景（图片 / 视频）。
 */
class AppearanceSettingsHelper(
    activity: SettingsActivity,
    private val binding: SettingsSectionAppearanceBinding
) : SettingsSectionHelper(activity) {

    private val pickImage =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { applyBackground(it) }
        }

    private val pickVideo =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { applyBackground(it) }
        }

    fun setup() {
        setupTheme()
        setupBackground()
        updateBackgroundUi()
    }

    fun onResume() {
        binding.themeSwitch.isChecked = preferences.isDarkTheme
        updateBackgroundUi()
    }

    fun onPause() {
        (binding.backgroundPreviewImage.drawable as? AnimatedImageDrawable)?.stop()
    }

    private fun setupTheme() {
        binding.themeSwitch.isChecked = preferences.isDarkTheme
        binding.themeSwitch.setOnCheckedChangeListener { _, checked ->
            ThemeController.setDarkTheme(activity, checked)
        }
    }

    private fun setupBackground() {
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
                AppLog.w("SettingsActivity 无法识别的背景文件类型")
                toast(activity.getString(R.string.settings_background_unavailable))
                return
            }
        }
        AppLog.i(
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
        val uri = preferences.backgroundUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val type = preferences.backgroundType
        when {
            uri == null || type == null -> {
                binding.backgroundSummary.text =
                    activity.getString(R.string.settings_background_default)
                (binding.backgroundPreviewImage.drawable as? AnimatedImageDrawable)?.stop()
                binding.backgroundPreviewImage.scaleType = ImageView.ScaleType.CENTER_CROP
                ImageViewCompat.setImageTintList(binding.backgroundPreviewImage, null)
                binding.backgroundPreviewImage.setImageResource(R.drawable.main_default_bg_1)
                binding.backgroundPreviewImage.visibility = View.VISIBLE
                binding.backgroundPreviewLabel.visibility = View.GONE
            }

            type == DesktopPreferences.BackgroundType.VIDEO -> {
                binding.backgroundSummary.text = activity.getString(
                    R.string.settings_background_selected,
                    displayName(uri) ?: activity.getString(R.string.settings_background_type_video)
                )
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
                binding.backgroundPreviewLabel.text =
                    displayName(uri) ?: activity.getString(R.string.settings_background_type_video)
            }

            else -> {
                binding.backgroundSummary.text = activity.getString(
                    R.string.settings_background_selected,
                    displayName(uri) ?: activity.getString(R.string.settings_background_type_image)
                )
                binding.backgroundPreviewImage.scaleType = ImageView.ScaleType.CENTER_CROP
                ImageViewCompat.setImageTintList(binding.backgroundPreviewImage, null)
                binding.backgroundPreviewLabel.visibility = View.GONE
                try {
                    val drawable = ImageDecoder.decodeDrawable(
                        ImageDecoder.createSource(activity.contentResolver, uri)
                    )
                    binding.backgroundPreviewImage.setImageDrawable(drawable)
                    binding.backgroundPreviewImage.visibility = View.VISIBLE
                    if (drawable is AnimatedImageDrawable) {
                        drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                        binding.backgroundPreviewImage.post { drawable.start() }
                    }
                } catch (error: Exception) {
                    AppLog.w("SettingsActivity 背景预览解码失败：${error.message}")
                    binding.backgroundPreviewImage.visibility = View.GONE
                    binding.backgroundPreviewLabel.visibility = View.VISIBLE
                    binding.backgroundPreviewLabel.text =
                        activity.getString(R.string.settings_background_unavailable)
                }
            }
        }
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
}
