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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.R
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
 * 外观设置分组：窗口分辨率与桌面背景（图片 / 视频）。
 *
 * 窗口分辨率对应创建虚拟屏时使用的默认宽度、高度与 DPI；保存后由
 * WindowUiManager 在返回桌面时刷新所有窗口。主题固定为深色模式。
 */
class AppearanceSettingsHelper(
    private val activity: AppCompatActivity,
    private val preferences: DesktopPreferences,
    private val bindingProvider: () -> SettingsSectionAppearanceBinding?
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
        setupWindowResolution()
        setupBackground()
        updateBackgroundUi()
    }

    fun onResume() {
        updateBackgroundUi()
    }

    fun onPause() {
        val binding = bindingProvider() ?: return
        (binding.backgroundPreviewImage.drawable as? AnimatedImageDrawable)?.stop()
    }

    /** 弹窗关闭时停止动画 / 取消解码任务，避免继续持有已销毁的视图。 */
    fun release() {
        cancelPreviewJob()
        stopPreviewAnimation()
    }

    private fun toast(message: String) {
        ToastUtils.show(activity, message)
    }

    // ---------------------------------------------------------------- 窗口分辨率

    private val resolutionOptions = arrayOf(
        1272 to 2772,
        1080 to 2400,
        1080 to 1920
    )
    private val resolutionButtonIds = intArrayOf(
        R.id.resolutionOption1272x2772,
        R.id.resolutionOption1080x2400,
        R.id.resolutionOption1080x1920
    )
    private val dpiOptions = intArrayOf(400, 450, 500, 550, 600)
    private val dpiButtonIds = intArrayOf(
        R.id.dpiOption400,
        R.id.dpiOption450,
        R.id.dpiOption500,
        R.id.dpiOption550,
        R.id.dpiOption600
    )

    private var updatingResolutionUi = false

    private fun setupWindowResolution() {
        val binding = bindingProvider() ?: return
        updateWindowResolutionUi()
        binding.windowResolutionGroup.addOnButtonCheckedListener { _, buttonId, checked ->
            if (!checked || updatingResolutionUi) return@addOnButtonCheckedListener
            val resolutionIndex = resolutionButtonIds.indexOf(buttonId)
            if (resolutionIndex < 0) return@addOnButtonCheckedListener
            val (width, height) = resolutionOptions[resolutionIndex]
            val currentDpiIndex = dpiButtonIds.indexOf(binding.windowDpiGroup.checkedButtonId)
            val currentDpi = dpiOptions.getOrNull(currentDpiIndex)
            if (currentDpi == null ||
                !DesktopPreferences.isWindowResolutionSupportedDpi(width, height, currentDpi)
            ) {
                val recommended = DesktopPreferences.recommendedWindowDpi(width, height)
                val recommendedIndex = dpiOptions.indexOf(recommended)
                if (recommendedIndex >= 0) {
                    binding.windowDpiGroup.check(dpiButtonIds[recommendedIndex])
                }
            }
            updateWindowResolutionOptionStates()
            updateWindowResolutionPreview()
        }
        binding.windowDpiGroup.addOnButtonCheckedListener { _, _, checked ->
            if (!checked || updatingResolutionUi) return@addOnButtonCheckedListener
            updateWindowResolutionPreview()
        }
        binding.windowResolutionApplyButton.setOnClickListener {
            applyWindowResolutionSelection()
        }
        binding.windowResolutionResetButton.setOnClickListener {
            preferences.setWindowResolution(
                DesktopPreferences.DEFAULT_WINDOW_RESOLUTION_WIDTH,
                DesktopPreferences.DEFAULT_WINDOW_RESOLUTION_HEIGHT
            )
            preferences.windowResolutionDpi = DesktopPreferences.DEFAULT_WINDOW_RESOLUTION_DPI
            updateWindowResolutionUi()
            AppLog.logI(
                "SettingsActivity 窗口分辨率恢复默认 " +
                        "${preferences.windowResolutionWidth}x" +
                        "${preferences.windowResolutionHeight}@" +
                        "${preferences.windowResolutionDpi}"
            )
            toast(activity.getString(R.string.settings_window_resolution_applied))
        }
    }

    private fun updateWindowResolutionUi() {
        val binding = bindingProvider() ?: return
        updatingResolutionUi = true
        try {
            val width = preferences.windowResolutionWidth
            val height = preferences.windowResolutionHeight
            val dpi = preferences.windowResolutionDpi
            val resolutionIndex = resolutionOptions.indexOfFirst {
                it.first == width && it.second == height
            }
            val resolutionButton = resolutionButtonIds.getOrNull(resolutionIndex) ?: -1
            if (resolutionButton != -1) {
                binding.windowResolutionGroup.check(resolutionButton)
            }
            val dpiIndex = dpiOptions.indexOf(dpi)
            val dpiButton = dpiButtonIds.getOrNull(dpiIndex) ?: -1
            if (dpiButton != -1) {
                binding.windowDpiGroup.check(dpiButton)
            }
            updateWindowResolutionOptionStates()
            updateWindowResolutionPreview()
        } finally {
            updatingResolutionUi = false
        }
    }

    private fun updateWindowResolutionOptionStates() {
        val binding = bindingProvider() ?: return
        val resolutionIndex = resolutionButtonIds.indexOf(
            binding.windowResolutionGroup.checkedButtonId
        )
        val resolution = resolutionOptions.getOrNull(resolutionIndex) ?: return
        val (width, height) = resolution
        dpiButtonIds.forEachIndexed { index, buttonId ->
            val dpi = dpiOptions[index]
            val supported = DesktopPreferences.isWindowResolutionSupportedDpi(
                width, height, dpi
            )
            val button = binding.root.findViewById<View>(buttonId)
            button.isEnabled = supported
            button.alpha = if (supported) 1f else 0.35f
        }
    }

    private fun updateWindowResolutionPreview() {
        val binding = bindingProvider() ?: return
        val resolutionIndex = resolutionButtonIds.indexOf(
            binding.windowResolutionGroup.checkedButtonId
        )
        val resolution = resolutionOptions.getOrNull(resolutionIndex)
            ?: (preferences.windowResolutionWidth to preferences.windowResolutionHeight)
        val dpiIndex = dpiButtonIds.indexOf(binding.windowDpiGroup.checkedButtonId)
        val dpi = dpiOptions.getOrNull(dpiIndex) ?: preferences.windowResolutionDpi
        val width = resolution.first
        val height = resolution.second
        val widthDp = (width * 160f / dpi).toInt()
        val heightDp = (height * 160f / dpi).toInt()
        binding.windowResolutionSummary.text = activity.getString(
            R.string.settings_window_resolution_summary,
            width,
            height,
            dpi,
            widthDp,
            heightDp
        )
    }

    private fun applyWindowResolutionSelection() {
        val binding = bindingProvider() ?: return
        val resolutionIndex = resolutionButtonIds.indexOf(
            binding.windowResolutionGroup.checkedButtonId
        )
        val dpiIndex = dpiButtonIds.indexOf(binding.windowDpiGroup.checkedButtonId)
        if (resolutionIndex < 0 || dpiIndex < 0) return
        val (width, height) = resolutionOptions[resolutionIndex]
        val dpi = dpiOptions[dpiIndex]
        preferences.setWindowResolution(width, height)
        preferences.windowResolutionDpi = dpi
        updateWindowResolutionUi()
        AppLog.logI(
            "SettingsActivity 窗口分辨率设置为 ${width}x${height}@${dpi}"
        )
        toast(activity.getString(R.string.settings_window_resolution_applied))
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
