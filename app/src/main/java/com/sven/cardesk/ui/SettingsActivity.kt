package com.sven.cardesk.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.radiobutton.MaterialRadioButton
import com.bumptech.glide.Glide
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.R
import com.sven.cardesk.account.LoginActivity
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.display.SecondaryDisplayManager
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.theme.ThemeController
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.orderassistant.OrderTypes
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.AppRepository
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.LoginStateChangedEvent
import com.sven.cardesk.data.ShortcutAppsAdapter
import com.sven.cardesk.update.AppUpdateManager
import com.sven.cardesk.update.UpdateRepository
import com.sven.cardesk.databinding.ActivitySettingsBinding
import com.sven.cardesk.member.MemberPurchaseDialog
import com.sven.cardesk.member.MemberRepository
import com.sven.cardesk.member.MemberStore
import com.sven.cardesk.member.QrCodeGenerator
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.ToastUtils
import com.sven.cardesk.widget.MaxHeightScrollView
import com.sven.cardesk.widget.MultiAppPickerDialog
import kotlinx.coroutines.launch
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class SettingsActivity : AppCompatActivity() {

    private var privacyReady = false
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var preferences: DesktopPreferences
    private val appRepository by lazy { AppRepository.get(this) }
    private var allApps: List<AppInfo> = emptyList()
    private var pendingNavIndex: Int? = null
    private var pendingScrollY = -1
    private lateinit var shortcutAdapter: ShortcutAppsAdapter
    private var memberRefreshing = false
    private var lastMemberRefreshAt = 0L
    private val topBarSwatchColors = intArrayOf(
        Color.TRANSPARENT,
        Color.BLACK,
        Color.WHITE,
        0xFF8E8E93.toInt(),
        0xFF6C5CE7.toInt(),
        0xFF3D9BFF.toInt(),
        0xFF14A89C.toInt(),
        0xFFFF7A1A.toInt()
    )
    private val dockBackgroundSwatchColors = intArrayOf(
        0xFF1B1C21.toInt(),
        Color.BLACK,
        0xFF3A3A3D.toInt(),
        Color.WHITE,
        0xFF6C5CE7.toInt(),
        0xFF3D9BFF.toInt(),
        0xFF14A89C.toInt(),
        0xFFFF7A1A.toInt()
    )
    private val dockIconBackgroundSwatchColors = intArrayOf(
        0xFF6C5CE7.toInt(),
        Color.BLACK,
        Color.WHITE,
        0xFF8E8E93.toInt(),
        0xFF3D9BFF.toInt(),
        0xFF14A89C.toInt(),
        0xFFFF7A1A.toInt()
    )
    private val dockIconColorSwatchColors = intArrayOf(
        Color.WHITE,
        Color.BLACK,
        0xFF8E8E93.toInt(),
        0xFF6C5CE7.toInt(),
        0xFF3D9BFF.toInt(),
        0xFF14A89C.toInt(),
        0xFFFF7A1A.toInt()
    )

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { applyBackground(it) }
        }

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { applyBackground(it) }
        }

    private val requestMicrophone =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                preferences.orderAssistantVoiceInput = binding.orderAssistantVoiceSwitch.isChecked
            } else {
                preferences.orderAssistantVoiceInput = false
                binding.orderAssistantVoiceSwitch.isChecked = false
                toast(getString(R.string.order_assistant_mic_denied))
            }
            updateOrderAssistantUi()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!PrivacyGuard.ensureAgreed(this)) return
        privacyReady = true
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        preferences = DesktopPreferences(this)
        AnalyticsTracker.track("settings_open")

        binding.settingsToolbar.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        setupTheme()
        setupBackground()
        setupAccount()
        setupNavigation()
        updateSecondaryStatus()
        setupBottomBar()
        setupTopBar()
        setupShortcutApps()
        setupOrderAssistant()
        setupAbout()
        updateBackgroundUi()
    }

    override fun onStart() {
        super.onStart()
        EventBus.getDefault().register(this)
    }

    override fun onStop() {
        EventBus.getDefault().unregister(this)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (!privacyReady) return
        setupThemeSelection()
        updateAccount()
        refreshMemberInfo()
        updateSecondaryStatus()
        updateBackgroundUi()
        updateOrderAssistantUi()
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onLoginStateChanged(event: LoginStateChangedEvent) {
        if (!privacyReady) return
        lastMemberRefreshAt = 0L
        updateAccount()
        if (event.loggedIn) {
            refreshMemberInfo()
        }
    }

    override fun onPause() {
        super.onPause()
        if (!privacyReady) return
        (binding.backgroundPreviewImage.drawable as? AnimatedImageDrawable)?.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!privacyReady) return
        (binding.backgroundPreviewImage.drawable as? AnimatedImageDrawable)?.stop()
    }

    private fun setupTheme() {
        setupThemeSelection()
        binding.themeSwitch.setOnCheckedChangeListener { _, checked ->
            ThemeController.setDarkTheme(this, checked)
        }
    }

    private fun setupThemeSelection() {
        binding.themeSwitch.isChecked = preferences.isDarkTheme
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
        val mimeType = contentResolver.getType(uri).orEmpty()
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
                toast(getString(R.string.settings_background_unavailable))
                return
            }
        }
        AppLog.i("SettingsActivity 已选择${if (type == DesktopPreferences.BackgroundType.VIDEO) "视频" else "图片"}背景")
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        preferences.backgroundUri = uri.toString()
        preferences.backgroundType = type
        updateBackgroundUi()
        val label = displayName(uri) ?: getString(
            if (type == DesktopPreferences.BackgroundType.VIDEO) {
                R.string.settings_background_type_video
            } else {
                R.string.settings_background_type_image
            }
        )
        toast(getString(R.string.settings_background_selected, label))
    }

    private fun updateBackgroundUi() {
        val uri = preferences.backgroundUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val type = preferences.backgroundType
        when {
            uri == null || type == null -> {
                binding.backgroundSummary.text = getString(R.string.settings_background_default)
                (binding.backgroundPreviewImage.drawable as? AnimatedImageDrawable)?.stop()
                binding.backgroundPreviewImage.scaleType = ImageView.ScaleType.CENTER_CROP
                ImageViewCompat.setImageTintList(binding.backgroundPreviewImage, null)
                binding.backgroundPreviewImage.setImageResource(R.drawable.main_default_bg_1)
                binding.backgroundPreviewImage.visibility = View.VISIBLE
                binding.backgroundPreviewLabel.visibility = View.GONE
            }

            type == DesktopPreferences.BackgroundType.VIDEO -> {
                binding.backgroundSummary.text = getString(
                    R.string.settings_background_selected,
                    displayName(uri) ?: getString(R.string.settings_background_type_video)
                )
                binding.backgroundPreviewImage.scaleType = ImageView.ScaleType.CENTER
                ImageViewCompat.setImageTintList(
                    binding.backgroundPreviewImage,
                    ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.text_secondary)
                    )
                )
                binding.backgroundPreviewImage.setImageResource(R.drawable.ic_video)
                binding.backgroundPreviewImage.visibility = View.VISIBLE
                binding.backgroundPreviewLabel.visibility = View.VISIBLE
                binding.backgroundPreviewLabel.text =
                    displayName(uri) ?: getString(R.string.settings_background_type_video)
            }

            else -> {
                binding.backgroundSummary.text = getString(
                    R.string.settings_background_selected,
                    displayName(uri) ?: getString(R.string.settings_background_type_image)
                )
                binding.backgroundPreviewImage.scaleType = ImageView.ScaleType.CENTER_CROP
                ImageViewCompat.setImageTintList(binding.backgroundPreviewImage, null)
                binding.backgroundPreviewLabel.visibility = View.GONE
                try {
                    val drawable = ImageDecoder.decodeDrawable(
                        ImageDecoder.createSource(contentResolver, uri)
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
                    binding.backgroundPreviewLabel.text = getString(
                        R.string.settings_background_unavailable
                    )
                }
            }
        }
    }

    private fun setupBottomBar() {
        val height = preferences.bottomBarHeightDp
        binding.bottomBarHeightSeek.min = DesktopPreferences.MIN_BOTTOM_BAR_HEIGHT
        binding.bottomBarHeightSeek.max = DesktopPreferences.MAX_BOTTOM_BAR_HEIGHT
        binding.bottomBarHeightSeek.progress = height
        updateBottomBarHeightLabel(height)
        binding.bottomBarHeightSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    updateBottomBarHeightLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    preferences.bottomBarHeightDp = seekBar.progress
                }
            }
        )
        setupDockStyle()
    }

    private fun setupDockStyle() {
        val alpha = preferences.dockBackgroundAlpha
        binding.dockBackgroundAlphaSeek.progress = alpha
        updateDockAlphaLabel(alpha)
        binding.dockBackgroundAlphaSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    updateDockAlphaLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    preferences.dockBackgroundAlpha = seekBar.progress
                }
            }
        )
        renderDockColorSwatches()
    }

    private fun renderDockColorSwatches() {
        renderColorSwatches(
            binding.dockBackgroundColorSwatches,
            dockBackgroundSwatchColors,
            preferences.dockBackgroundColor
        ) {
            preferences.dockBackgroundColor = it
            renderDockColorSwatches()
        }
        renderColorSwatches(
            binding.dockIconBackgroundColorSwatches,
            dockIconBackgroundSwatchColors,
            preferences.dockIconBackgroundColor
        ) {
            preferences.dockIconBackgroundColor = it
            renderDockColorSwatches()
        }
        renderColorSwatches(
            binding.dockIconColorSwatches,
            dockIconColorSwatchColors,
            preferences.dockIconColor
        ) {
            preferences.dockIconColor = it
            renderDockColorSwatches()
        }
    }

    private fun updateDockAlphaLabel(alpha: Int) {
        val percent = (alpha * 100f / 255f).roundToInt()
        binding.dockBackgroundAlphaValue.text =
            getString(R.string.settings_dock_background_alpha_value, percent)
    }

    private fun updateBottomBarHeightLabel(height: Int) {
        binding.bottomBarHeightValue.text =
            getString(R.string.settings_bottom_bar_height_value, height)
    }

    private fun setupTopBar() {
        val visible = preferences.topBarVisible
        binding.topBarVisibleSwitch.isChecked = visible
        binding.topBarVisibleSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.topBarVisible = checked
            updateTopBarControlsEnabled(checked)
        }

        val height = preferences.topBarHeightDp
        binding.topBarHeightSeek.min = DesktopPreferences.MIN_TOP_BAR_HEIGHT
        binding.topBarHeightSeek.max = DesktopPreferences.MAX_TOP_BAR_HEIGHT
        binding.topBarHeightSeek.progress = height
        updateTopBarHeightLabel(height)
        binding.topBarHeightSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    updateTopBarHeightLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    preferences.topBarHeightDp = seekBar.progress
                }
            }
        )
        setupTopBarColorStyle()
        setupTopBarBackground()
        updateTopBarControlsEnabled(visible)
    }

    private fun setupTopBarColorStyle() {
        when (preferences.topBarColorStyle) {
            DesktopPreferences.TOP_BAR_STYLE_DARK -> binding.topBarStyleDark.isChecked = true
            DesktopPreferences.TOP_BAR_STYLE_LIGHT -> binding.topBarStyleLight.isChecked = true
            else -> binding.topBarStyleAuto.isChecked = true
        }
        binding.topBarColorStyleGroup.setOnCheckedChangeListener { _, checkedId ->
            preferences.topBarColorStyle = when (checkedId) {
                R.id.topBarStyleDark -> DesktopPreferences.TOP_BAR_STYLE_DARK
                R.id.topBarStyleLight -> DesktopPreferences.TOP_BAR_STYLE_LIGHT
                else -> DesktopPreferences.TOP_BAR_STYLE_AUTO
            }
        }
    }

    private fun setupTopBarBackground() {
        val alpha = preferences.topBarBackgroundAlpha
        binding.topBarBackgroundAlphaSeek.progress = alpha
        updateTopBarBackgroundAlphaLabel(alpha)
        binding.topBarBackgroundAlphaSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    updateTopBarBackgroundAlphaLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    preferences.topBarBackgroundAlpha = seekBar.progress
                }
            }
        )
        renderTopBarColorSwatches()
        updateTopBarBackgroundControls()
    }

    private fun renderTopBarColorSwatches() {
        renderColorSwatches(
            binding.topBarColorSwatches,
            topBarSwatchColors,
            preferences.topBarBackgroundColor
        ) { selectTopBarBackgroundColor(it) }
    }

    private fun renderColorSwatches(
        container: LinearLayout,
        colors: IntArray,
        selectedColor: Int,
        onSelect: (Int) -> Unit
    ) {
        container.removeAllViews()
        val size = dp(32)
        val margin = dp(10)
        colors.forEach { color ->
            val selected = color == selectedColor
            val swatch = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = margin
                }
                gravity = Gravity.CENTER
                text = if (color == Color.TRANSPARENT) {
                    getString(R.string.settings_top_bar_background_none)
                } else {
                    ""
                }
                textSize = 11f
                setTextColor(
                    ContextCompat.getColor(this@SettingsActivity, R.color.text_primary)
                )
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(color)
                    setStroke(
                        dp(if (selected) 2 else 1),
                        ContextCompat.getColor(
                            this@SettingsActivity,
                            if (selected) R.color.common_main_btn_bg else R.color.card_stroke
                        )
                    )
                }
                contentDescription = if (color == Color.TRANSPARENT) {
                    getString(R.string.settings_top_bar_background_none)
                } else {
                    String.format("#%06X", 0xFFFFFF and color)
                }
                setOnClickListener { onSelect(color) }
            }
            container.addView(swatch)
        }
    }

    private fun selectTopBarBackgroundColor(color: Int) {
        preferences.topBarBackgroundColor = color
        if (color != Color.TRANSPARENT && preferences.topBarBackgroundAlpha == 0) {
            preferences.topBarBackgroundAlpha =
                DesktopPreferences.DEFAULT_TOP_BAR_BACKGROUND_ALPHA
        }
        val alpha = preferences.topBarBackgroundAlpha
        binding.topBarBackgroundAlphaSeek.progress = alpha
        updateTopBarBackgroundAlphaLabel(alpha)
        updateTopBarBackgroundControls()
        renderTopBarColorSwatches()
    }

    private fun updateTopBarBackgroundAlphaLabel(alpha: Int) {
        val percent = (alpha * 100f / 255f).roundToInt()
        binding.topBarBackgroundAlphaValue.text =
            getString(R.string.settings_top_bar_background_alpha_value, percent)
    }

    private fun updateTopBarBackgroundControls() {
        val enabled = preferences.topBarBackgroundColor != Color.TRANSPARENT
        binding.topBarBackgroundAlphaSeek.isEnabled = enabled
        binding.topBarBackgroundAlphaSeek.alpha = if (enabled) 1f else 0.45f
        binding.topBarBackgroundAlphaValue.alpha = if (enabled) 1f else 0.45f
    }

    private fun updateTopBarHeightLabel(height: Int) {
        binding.topBarHeightValue.text =
            getString(R.string.settings_top_bar_height_value, height)
    }

    private fun updateTopBarControlsEnabled(enabled: Boolean) {
        binding.topBarHeightSeek.isEnabled = enabled
        binding.topBarHeightSeek.alpha = if (enabled) 1f else 0.45f
        binding.topBarHeightValue.alpha = if (enabled) 1f else 0.45f
    }

    private fun updateSecondaryStatus() {
        val info = SecondaryDisplayManager.getDisplayInfo(this)
        val virtualWindows = getString(
            R.string.settings_virtual_windows,
            preferences.windowCount
        )
        binding.secondaryStatusText.text = if (info == null) {
            virtualWindows
        } else {
            virtualWindows + "\n" + getString(
                R.string.settings_secondary_status,
                getString(R.string.settings_secondary_connected_size, info.width, info.height)
            )
        }
    }

    private fun setupAccount() {
        updateAccount()
        binding.accountAction.setOnClickListener {
            AppLog.i("SettingsActivity 跳转登录页")
            startActivity(Intent(this, LoginActivity::class.java))
        }
        binding.accountActionManager.setOnClickListener {
            showAccountManagement()
        }
        binding.memberQrButton.setOnClickListener { showMemberQr() }
        binding.memberBuyButton.setOnClickListener { showMemberPurchase() }
    }

    private fun showAccountManagement() {
        if (!LoginStore.isLoggedIn(this)) {
            startActivity(Intent(this, LoginActivity::class.java))
            return
        }
        val nickname = LoginStore.nickname(this)
            ?.takeIf { it.isNotBlank() }
            ?: getString(R.string.settings_logged_in_as, "")
        val memberTimeText = MemberStore.memberTimeText(this, MemberStore.get(this))
        val qrUserName = LoginStore.userName(this)
        val token = ACCOUNT_MANAGE_DIALOG_TOKEN
        AppDialogManager.showCustom(
            this,
            AppDialogConfig(
                title = getString(R.string.settings_account_manage),
                widthDp = 450,
                token = token
            ),
            content = { inflater, parent ->
                val view = inflater.inflate(
                    R.layout.dialog_account_management,
                    parent,
                    false
                )
                view.findViewById<MaxHeightScrollView>(R.id.accountManageScroll).maxHeight =
                    (resources.displayMetrics.heightPixels * 0.62f).toInt()
                view.findViewById<TextView>(R.id.accountManageName).text = nickname
                val memberTimeView =
                    view.findViewById<TextView>(R.id.accountManageMemberTime)
                memberTimeView.text = memberTimeText
                refreshMemberInfo(force = true) {
                    memberTimeView.text = MemberStore.memberTimeText(
                        this@SettingsActivity,
                        MemberStore.get(this@SettingsActivity)
                    )
                }
                loadAccountAvatar(view.findViewById(R.id.accountManageAvatar))

                val qrImage = view.findViewById<ImageView>(R.id.accountManageQr)
                val qrUnavailable = view.findViewById<TextView>(R.id.accountManageQrUnavailable)
                val qrBitmap = if (qrUserName.isNullOrBlank()) {
                    null
                } else {
                    QrCodeGenerator.create(
                        qrUserName,
                        DisplayUtils.dip2px(this, 130f)
                    )
                }
                if (qrBitmap != null) {
                    qrImage.setImageBitmap(qrBitmap)
                    qrUnavailable.visibility = View.GONE
                } else {
                    qrImage.setImageDrawable(null)
                    qrUnavailable.visibility = View.VISIBLE
                }
                view.findViewById<View>(R.id.accountActionDelete).setOnClickListener {
                    confirmDeleteAccount()
                }
                view.findViewById<View>(R.id.accountActionQuit).setOnClickListener {
                    confirmLogout()
                }
                view
            },
        )
    }

    private fun confirmLogout() {
        AppDialogManager.showConfirm(
            this,
            AppDialogConfig(
                title = getString(R.string.settings_logout),
                message = getString(R.string.settings_logout_confirm),
                cancelText = getString(android.R.string.cancel),
                confirmText = getString(R.string.settings_logout)
            ),
            onConfirm = {
                AppLog.i("SettingsActivity 用户确认退出登录")
                val token = LoginStore.token(this@SettingsActivity)
                val userName = LoginStore.userName(this@SettingsActivity)
                clearLocalAccount()
                if (!token.isNullOrBlank() && !userName.isNullOrBlank()) {
                    lifecycleScope.launch {
                        MemberRepository.logout(token = token, userName = userName)
                    }
                }
            }
        )
    }

    private fun confirmDeleteAccount() {
        AppDialogManager.showConfirm(
            this,
            AppDialogConfig(
                title = getString(R.string.settings_account_delete_confirm_title),
                message = getString(R.string.settings_account_delete_confirm_message),
                cancelText = getString(android.R.string.cancel),
                confirmText = getString(R.string.settings_account_delete)
            ),
            onConfirm = {
                AppLog.i("SettingsActivity 用户确认注销账号")
                AppDialogManager.dismiss(ACCOUNT_MANAGE_DIALOG_TOKEN)
                this@SettingsActivity.lifecycleScope.launch {
                    val success = MemberRepository.deleteAccount(this@SettingsActivity)
                    if (success) {
                        clearLocalAccount()
                        toast(getString(R.string.settings_account_delete_success))
                    } else if (LoginStore.isLoggedIn(this@SettingsActivity)) {
                        // 1001 已由 AuthExpiredHandler 统一弹窗引导重新登录，避免重复提示。
                        toast(getString(R.string.settings_account_delete_failed))
                    }
                }
            }
        )
    }

    private fun clearLocalAccount() {
        AppDialogManager.dismiss(ACCOUNT_MANAGE_DIALOG_TOKEN)
        LoginStore.clear(this)
        MemberStore.clear(this)
        lastMemberRefreshAt = 0L
        updateAccount()
    }

    private fun updateAccount() {
        val loggedIn = LoginStore.isLoggedIn(this)
        val nickname = LoginStore.nickname(this)
        binding.memberPanel.visibility = if (loggedIn) View.VISIBLE else View.GONE
        updateAccountAvatar(loggedIn)
        if (loggedIn) {
            binding.accountName.text = nickname ?: getString(R.string.settings_logged_in_as, "")
            binding.accountSubtitle.text = getString(R.string.settings_account_logged_in_hint)
            binding.accountAction.text = getString(R.string.settings_account_manage)
            binding.accountAction.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.card_surface_alt)
            )
            binding.accountAction.visibility = View.GONE
            binding.accountActionManager.text = getString(R.string.settings_account_manage)
            binding.accountActionManager.visibility = View.VISIBLE
            updateMemberUi()
        } else {
            binding.accountName.text = getString(R.string.settings_account_unlogged)
            binding.accountSubtitle.text = getString(R.string.settings_account_hint)
            binding.accountAction.text = getString(R.string.settings_login_wechat)
            binding.accountAction.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.common_main_btn_bg)
            )
            binding.accountAction.visibility = View.VISIBLE
            binding.accountActionManager.visibility = View.GONE
        }
    }

    private fun updateAccountAvatar(loggedIn: Boolean) {
        binding.accountAvatarBox.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                if (loggedIn) R.color.card_surface_alt else R.color.wechat_green
            )
        )
        loadAccountAvatar(binding.accountAvatarImage, loggedIn)
        binding.accountAvatarImage.visibility = View.VISIBLE
    }

    private fun loadAccountAvatar(
        target: ImageView,
        loggedIn: Boolean = LoginStore.isLoggedIn(this)
    ) {
        val avatar = if (loggedIn) LoginStore.avatar(this) else null
        val model: Any = if (avatar.isNullOrBlank()) {
            R.mipmap.ic_launcher
        } else {
            normalizeAvatarUrl(avatar)
        }
        Glide.with(this)
            .load(model)
            .placeholder(R.mipmap.ic_launcher)
            .error(R.mipmap.ic_launcher)
            .fallback(R.mipmap.ic_launcher)
            .circleCrop()
            .into(target)
    }

    /**
     * 微信头像可能是 http 地址，Android 9+ 默认禁止明文流量，统一升级为 https。
     */
    private fun normalizeAvatarUrl(url: String): String {
        val trimmed = url.trim()
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> "https://${trimmed.removePrefix("http://")}"
            else -> trimmed
        }
    }

    private fun updateMemberUi() {
        val info = MemberStore.get(this)
        binding.memberTimeValue.text = MemberStore.memberTimeText(this, info)
        binding.memberBuyButton.setText(
            if (MemberStore.isPaid(info)) R.string.settings_member_renew
            else R.string.settings_member_buy
        )
    }

    private fun refreshMemberInfo(
        force: Boolean = false,
        onUpdated: (() -> Unit)? = null
    ) {
        if (!LoginStore.isLoggedIn(this) || memberRefreshing) return
        val now = System.currentTimeMillis()
        if (!force && now - lastMemberRefreshAt < 15_000L) return
        memberRefreshing = true
        lifecycleScope.launch {
            val info = MemberRepository.refresh(this@SettingsActivity)
            memberRefreshing = false
            lastMemberRefreshAt = System.currentTimeMillis()
            if (info != null) {
                updateMemberUi()
            } else if (MemberStore.get(this@SettingsActivity) == null) {
                binding.memberTimeValue.setText(R.string.settings_member_load_failed)
            }
            onUpdated?.invoke()
        }
    }

    private fun showMemberQr() {
        val userName = LoginStore.userName(this)
        if (userName.isNullOrBlank()) {
            toast(getString(R.string.settings_member_login_required))
            return
        }
        val nickname = LoginStore.nickname(this)
            ?.takeIf { it.isNotBlank() }
            ?: getString(R.string.settings_member_qr_title)
        AppDialogManager.showCustom(
            this,
            AppDialogConfig(
                title = getString(R.string.settings_member_qr_title),
                widthDp = 420
            ),
            content = { inflater, parent ->
                val view = inflater.inflate(R.layout.dialog_member_qr, parent, false)
                view.findViewById<TextView>(R.id.memberQrName).text = nickname
                val size = DisplayUtils.dip2px(this, 170f)
                val bitmap = QrCodeGenerator.create(userName, size)
                if (bitmap != null) {
                    view.findViewById<ImageView>(R.id.memberQrImage).setImageBitmap(bitmap)
                }
                view
            }
        )
    }

    private fun showMemberPurchase() {
        val info = MemberStore.get(this)
        MemberPurchaseDialog(this, MemberStore.isPaid(info)) { updated ->
            lastMemberRefreshAt = 0L
            if (updated != null) {
                updateMemberUi()
            } else {
                refreshMemberInfo(force = true)
            }
        }.show()
    }

    private fun reorderSettingsViews(navs: List<View>, sections: List<View>) {
        (binding.navAccount.parent as? ViewGroup)?.let { parent ->
            reorderChildren(parent, navs)
        }
        reorderChildren(binding.settingsContent, sections)
    }

    private fun reorderChildren(parent: ViewGroup, views: List<View>) {
        views.forEach { parent.removeView(it) }
        views.forEach { parent.addView(it) }
    }

    private fun setupNavigation() {
        val navs = listOf(
            binding.navAccount,
            binding.navOrderAssistant,
            binding.navShortcut,
            binding.navDesktop,
            binding.navAppearance,
            binding.navTopBar,
            binding.navDock,
            binding.navAbout
        )
        val sections = listOf(
            binding.sectionAccount,
            binding.sectionOrderAssistant,
            binding.sectionShortcut,
            binding.sectionDesktop,
            binding.sectionAppearance,
            binding.sectionTopBar,
            binding.sectionDock,
            binding.sectionAbout
        )
        reorderSettingsViews(navs, sections)
        navs.forEachIndexed { index, nav ->
            nav.setOnClickListener {
                selectNavigation(navs, index)
                ensureNavVisible(nav)
                val maxScroll = (binding.settingsContent.height - binding.settingsScroll.height)
                    .coerceAtLeast(0)
                val target = if (index == sections.lastIndex) {
                    maxScroll
                } else {
                    sections[index].top.coerceAtMost(maxScroll)
                }
                pendingNavIndex = index
                pendingScrollY = target
                binding.settingsScroll.smoothScrollTo(0, target)
                binding.settingsScroll.postDelayed({
                    if (pendingNavIndex == index) {
                        pendingNavIndex = null
                        selectNavigation(navs, index)
                        ensureNavVisible(navs[index])
                    }
                }, 1800L)
            }
        }
        selectNavigation(navs, 0)
        binding.settingsScroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val maxScroll = (binding.settingsContent.height - binding.settingsScroll.height)
                .coerceAtLeast(0)
            val pending = pendingNavIndex
            if (pending != null) {
                val reached = abs(scrollY - pendingScrollY) <= dp(2) ||
                        (pendingScrollY >= maxScroll - dp(2) && scrollY >= maxScroll - dp(2))
                if (reached) {
                    pendingNavIndex = null
                    selectNavigation(navs, pending)
                    ensureNavVisible(navs[pending])
                }
                return@setOnScrollChangeListener
            }
            val selected = if (scrollY >= maxScroll - dp(2)) {
                sections.lastIndex
            } else {
                var index = 0
                sections.forEachIndexed { sectionIndex, section ->
                    if (scrollY + dp(90) >= section.top) index = sectionIndex
                }
                index
            }
            selectNavigation(navs, selected)
            ensureNavVisible(navs[selected])
        }
    }

    private fun selectNavigation(navs: List<TextView>, selected: Int) {
        navs.forEachIndexed { index, nav ->
            val active = index == selected
            nav.setBackgroundResource(
                if (active) R.drawable.bg_settings_nav_selected else R.drawable.bg_settings_nav
            )
            nav.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (active) R.color.accent_cyan else R.color.text_secondary
                )
            )
        }
    }

    private fun ensureNavVisible(nav: TextView) {
        val scroll = binding.settingsNavScroll
        scroll.post {
            val viewTop = scroll.scrollY
            val viewBottom = viewTop + scroll.height
            val target = when {
                nav.top < viewTop -> nav.top - dp(8)
                nav.bottom > viewBottom -> nav.bottom - scroll.height + dp(8)
                else -> return@post
            }
            scroll.smoothScrollTo(0, target.coerceAtLeast(0))
        }
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())

    private fun setupShortcutApps() {
        shortcutAdapter = ShortcutAppsAdapter { showShortcutPicker() }
        binding.shortcutAppsList.layoutManager = GridLayoutManager(this, 5)
        binding.shortcutAppsList.adapter = shortcutAdapter
        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                shortcutAdapter.moveItem(
                    viewHolder.bindingAdapterPosition,
                    target.bindingAdapterPosition
                )
                return true
            }

            override fun onSwiped(
                viewHolder: RecyclerView.ViewHolder,
                direction: Int
            ) = Unit

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                persistShortcutOrder()
                updateShortcutApps()
            }
        }
        ItemTouchHelper(callback).attachToRecyclerView(binding.shortcutAppsList)

        binding.chooseShortcutApps.setOnClickListener { showShortcutPicker() }
        binding.clearCommonApps.setOnClickListener {
            preferences.clearCommonApps()
            updateShortcutApps()
        }
        updateShortcutApps()
        lifecycleScope.launch {
            val cached = appRepository.loadCachedApps()
            if (cached.isNotEmpty()) {
                allApps = cached
                updateShortcutApps()
                updateOrderAssistantUi()
            }
            val refreshed = appRepository.refreshIfStale()
            if (refreshed.isNotEmpty()) {
                allApps = refreshed
                updateShortcutApps()
                updateOrderAssistantUi()
            }
        }
    }

    private fun showShortcutPicker() {
        val existing = allApps
        val dialog = if (existing.isNotEmpty()) {
            createShortcutPicker(existing).also { it.show() }
        } else {
            toast(getString(R.string.apps_loading))
            null
        }

        // 每次打开都刷新，确保新安装的应用能出现在选择器中。
        lifecycleScope.launch {
            val refreshed = appRepository.refreshApps()
            if (refreshed.isEmpty()) return@launch
            allApps = refreshed
            updateShortcutApps()
            if (dialog == null) {
                createShortcutPicker(refreshed).show()
            } else if (dialog.isShowing) {
                dialog.submitApps(refreshed)
            }
        }
    }

    private fun createShortcutPicker(apps: List<AppInfo>): MultiAppPickerDialog =
        MultiAppPickerDialog(
            this,
            apps,
            preferences.commonApps()
        ) { selectedPackages ->
            repeat(DesktopPreferences.COMMON_APP_COUNT) { index ->
                preferences.setCommonApp(index, selectedPackages.getOrNull(index))
            }
            updateShortcutApps()
        }

    private fun updateShortcutApps() {
        val slots = (0 until DesktopPreferences.COMMON_APP_COUNT).map { index ->
            preferences.commonApp(index)?.let { packageName ->
                allApps.firstOrNull { it.packageName == packageName }
            }
        }
        shortcutAdapter.submit(slots)
        binding.clearCommonApps.isEnabled = slots.any { it != null }
    }

    private fun persistShortcutOrder() {
        val ordered = shortcutAdapter.currentItems()
            .filterNotNull()
            .map { it.packageName }
        repeat(DesktopPreferences.COMMON_APP_COUNT) { index ->
            preferences.setCommonApp(index, ordered.getOrNull(index))
        }
    }

    private fun setupOrderAssistant() {
        binding.orderAssistantSwitch.isChecked = preferences.orderAssistantEnabled
        binding.orderAssistantAutoManageSwitch.isChecked =
            preferences.orderAssistantAutoManage
        binding.orderAssistantVoiceSwitch.isChecked = preferences.orderAssistantVoiceInput
        binding.orderAssistantAutoConfirmPhoneSwitch.isChecked =
            preferences.orderAssistantAutoConfirmPhone
        binding.orderAssistantTtsSwitch.isChecked =
            OrderAccessibilityHelper.orderAssistantNewOrderWarnTips
        binding.orderAssistantMediaKeySwitch.isChecked =
            preferences.orderAssistantMediaKeyCompat

        binding.orderAssistantSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.orderAssistantEnabled = checked
            if (checked) {
                if (preferences.orderAssistantVoiceInput && !hasMicrophonePermission()) {
                    requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                }
                OrderAccessibilityHelper.ensureEnabled(this)
                toast(getString(R.string.order_assistant_enabled_toast))
            } else {
                OrderAssistantEngine.onAssistantDisabled()
                toast(getString(R.string.order_assistant_disabled_toast))
            }
            OrderAssistantEngine.refreshConfig()
            updateOrderAssistantUi()
            binding.root.postDelayed({ updateOrderAssistantUi() }, 500L)
        }

        binding.orderAssistantAutoManageSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.orderAssistantAutoManage = checked
        }

        binding.orderAssistantVoiceSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                if (!hasMicrophonePermission()) {
                    requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    preferences.orderAssistantVoiceInput = true
                    updateOrderAssistantUi()
                }
            } else {
                preferences.orderAssistantVoiceInput = false
                updateOrderAssistantUi()
            }
        }

        binding.orderAssistantAutoConfirmPhoneSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.orderAssistantAutoConfirmPhone = checked
        }

        binding.orderAssistantTtsSwitch.setOnCheckedChangeListener { _, checked ->
            OrderAccessibilityHelper.orderAssistantNewOrderWarnTips = checked
        }

        binding.orderAssistantMediaKeySwitch.setOnCheckedChangeListener { _, checked ->
            preferences.orderAssistantMediaKeyCompat = checked
        }

        binding.orderAssistantTopTipStyleButton.setOnClickListener {
            showOrderAssistantTopTipStyleDialog()
        }

        binding.orderAssistantEditWelcome.setOnClickListener { editOrderAssistantWelcome() }
        binding.orderAssistantChooseDisabled.setOnClickListener {
            showOrderAssistantDisabledPicker()
        }
        binding.orderAssistantAccessibilityButton.setOnClickListener {
            OrderAccessibilityHelper.ensureEnabled(this)
            if (!OrderAccessibilityHelper.isEnabled(this)) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            binding.root.postDelayed({ updateOrderAssistantUi() }, 400L)
        }
        binding.orderAssistantHelp.setOnClickListener { showOrderAssistantHelp() }
        updateOrderAssistantUi()
    }

    private fun updateOrderAssistantUi() {
        val enabled = preferences.orderAssistantEnabled
        val accessibilityEnabled = OrderAccessibilityHelper.isEnabled(this)
        binding.orderAssistantAutoManageSwitch.isEnabled = enabled
        binding.orderAssistantVoiceSwitch.isEnabled = enabled
        binding.orderAssistantAutoConfirmPhoneSwitch.isEnabled =
            enabled && preferences.orderAssistantVoiceInput
        binding.orderAssistantTtsSwitch.isEnabled = enabled
        binding.orderAssistantTtsSwitch.isChecked =
            OrderAccessibilityHelper.orderAssistantNewOrderWarnTips
        binding.orderAssistantMediaKeySwitch.isEnabled = enabled
        binding.orderAssistantTopTipStyleButton.isEnabled = enabled
        binding.orderAssistantTopTipStyleButton.text =
            orderAssistantTopTipStyleLabels()[preferences.orderAssistantTopTipStyle]
        binding.orderAssistantEditWelcome.isEnabled = enabled
        binding.orderAssistantChooseDisabled.isEnabled = enabled
        binding.orderAssistantWelcomeValue.text =
            preferences.orderAssistantWelcomeText.ifBlank {
                getString(R.string.order_assistant_welcome_disabled)
            }
        binding.orderAssistantAccessibilityStatus.text = getString(
            if (accessibilityEnabled) {
                R.string.order_assistant_accessibility_enabled
            } else {
                R.string.order_assistant_accessibility_disabled
            }
        )
        binding.orderAssistantAccessibilityButton.isEnabled = !accessibilityEnabled

        val disabled = preferences.orderAssistantDisabledPackages().toList()
        binding.orderAssistantDisabledValue.text = if (disabled.isEmpty()) {
            getString(R.string.order_assistant_disabled_apps_none)
        } else {
            val labels = disabled.map { packageName ->
                allApps.firstOrNull { it.packageName == packageName }?.label ?: packageName
            }
            getString(R.string.order_assistant_disabled_apps_count, disabled.size) +
                    "：" + labels.joinToString("、")
        }
    }

    private fun orderAssistantTopTipStyleLabels(): Array<String> = arrayOf(
        getString(R.string.order_assistant_top_tip_style_detailed),
        getString(R.string.order_assistant_top_tip_style_simple),
        getString(R.string.order_assistant_top_tip_style_off)
    )

    private fun showOrderAssistantTopTipStyleDialog() {
        val labels = orderAssistantTopTipStyleLabels()
        var styleGroup: RadioGroup? = null
        AppDialogManager.showCustom(
            this,
            AppDialogConfig(
                title = getString(R.string.order_assistant_top_tip_style),
                cancelText = getString(android.R.string.cancel),
                confirmText = getString(android.R.string.ok),
                widthDp = 420
            ),
            content = { _, _ ->
                RadioGroup(this).apply {
                    orientation = RadioGroup.VERTICAL
                    labels.forEachIndexed { index, label ->
                        addView(MaterialRadioButton(this@SettingsActivity).apply {
                            id = View.generateViewId()
                            text = label
                            textSize = 16f
                            isChecked = index == preferences.orderAssistantTopTipStyle
                            setPadding(dp(4), dp(12), dp(4), dp(12))
                            setTextColor(
                                ContextCompat.getColor(
                                    this@SettingsActivity,
                                    R.color.text_primary
                                )
                            )
                        })
                    }
                    styleGroup = this
                }
            },
            onConfirm = {
                val group = styleGroup
                if (group != null) {
                    val checkedId = group.checkedRadioButtonId
                    val index = (0 until group.childCount)
                        .firstOrNull { group.getChildAt(it).id == checkedId } ?: -1
                    if (index >= 0) {
                        preferences.orderAssistantTopTipStyle = index
                        OrderAssistantEngine.refreshTopTipStyle()
                        updateOrderAssistantUi()
                    }
                }
            }
        )
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun editOrderAssistantWelcome() {
        var inputView: EditText? = null
        AppDialogManager.showCustom(
            this,
            AppDialogConfig(
                title = getString(R.string.order_assistant_welcome_dialog_title),
                cancelText = getString(android.R.string.cancel),
                confirmText = getString(android.R.string.ok),
                widthDp = 480
            ),
            content = { _, _ ->
                EditText(this).apply {
                    setText(preferences.orderAssistantWelcomeText)
                    setSelection(text.length)
                    inputType =
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    minLines = 2
                    maxLines = 4
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    inputView = this
                }
            },
            onConfirm = {
                preferences.orderAssistantWelcomeText =
                    inputView?.text?.toString()?.trim().orEmpty()
                updateOrderAssistantUi()
            }
        )
    }

    private fun showOrderAssistantDisabledPicker() {
        val driverApps = allApps.filter { OrderTypes.isDriverApp(it.packageName) }
        if (driverApps.isEmpty()) {
            toast(getString(R.string.apps_loading))
            lifecycleScope.launch {
                val refreshed = appRepository.refreshApps()
                if (refreshed.isNotEmpty()) {
                    allApps = refreshed
                    updateOrderAssistantUi()
                    showOrderAssistantDisabledPicker()
                }
            }
            return
        }
        MultiAppPickerDialog(
            this,
            driverApps,
            preferences.orderAssistantDisabledPackages().toList(),
            Int.MAX_VALUE
        ) { selected ->
            preferences.setOrderAssistantDisabledPackages(selected.toSet())
            OrderAssistantEngine.refreshStatusBars()
            updateOrderAssistantUi()
        }.show()
    }

    private fun showOrderAssistantHelp() {
        AppDialogManager.showConfirm(
            this,
            AppDialogConfig(
                title = getString(R.string.order_assistant_teach_title),
                message = getString(R.string.order_assistant_teach_message),
                confirmText = getString(R.string.about_ok)
            )
        )
    }

    private fun setupTestServerSetting() {
        if (!BuildConfig.DEBUG) {
            binding.testServerRow.visibility = View.GONE
            return
        }
        binding.testServerRow.visibility = View.VISIBLE
        updateTestServerValue()
        binding.testServerRow.setOnClickListener { showTestServerDialog() }
    }

    private fun updateTestServerValue() {
        binding.testServerValue.text = preferences.testServerAddress.ifBlank {
            getString(R.string.settings_test_server_empty)
        }
    }

    private fun showTestServerDialog() {
        var inputView: EditText? = null
        AppDialogManager.showCustom(
            this,
            AppDialogConfig(
                title = getString(R.string.settings_test_server),
                message = getString(R.string.settings_test_server_summary),
                cancelText = getString(android.R.string.cancel),
                confirmText = getString(android.R.string.ok),
                widthDp = 480
            ),
            content = { _, _ ->
                EditText(this).apply {
                    setText(preferences.testServerAddress)
                    setSelection(text.length)
                    hint = getString(R.string.settings_test_server_hint)
                    inputType = InputType.TYPE_CLASS_TEXT or
                            InputType.TYPE_TEXT_VARIATION_URI
                    setSingleLine()
                    setPadding(dp(8), dp(12), dp(8), dp(12))
                    inputView = this
                }
            },
            onConfirm = {
                preferences.testServerAddress =
                    inputView?.text?.toString()?.trim().orEmpty()
                updateTestServerValue()
                ToastUtils.show(this, R.string.settings_test_server_saved)
            }
        )
    }

    private fun setupAbout() {
        val packageInfo = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }.getOrNull()
        val version = packageInfo?.versionName ?: "1.0"
        binding.versionText.text = getString(R.string.settings_version_edition, version)
        updateLastUpdateText()
        setupTestServerSetting()

        binding.checkUpdateButton.setOnClickListener { checkForUpdate() }
        binding.feedbackButton.setOnClickListener {
            AnalyticsTracker.track("about_feedback_click")
            startActivity(Intent(this, FeedbackActivity::class.java))
        }
        binding.howToButton.setOnClickListener {
            AnalyticsTracker.track("about_how_to_click")
            showHowTo()
        }
        binding.aboutWebsite.isClickable = true
        binding.aboutWebsite.setOnClickListener {
            AnalyticsTracker.track("about_website_click")
            WebViewActivity.start(
                this,
                getString(R.string.app_name),
                getString(R.string.about_website_url)
            )
        }
        binding.agreementUser.setOnClickListener {
            openAgreement(
                R.string.settings_agreement_user,
                R.string.settings_agreement_user_url,
                "user"
            )
        }
        binding.agreementPrivacy.setOnClickListener {
            openAgreement(
                R.string.settings_agreement_privacy,
                R.string.settings_agreement_privacy_url,
                "privacy"
            )
        }
        binding.agreementMember.setOnClickListener {
            openAgreement(
                R.string.settings_agreement_member,
                R.string.settings_agreement_member_url,
                "member"
            )
        }
        AnalyticsTracker.track("about_show")
    }

    private fun checkForUpdate() {
        AnalyticsTracker.track("about_check_update_click")
        AppLog.i("SettingsActivity 开始手动检查更新")
        toast(getString(R.string.about_checking_update))
        binding.checkUpdateButton.isEnabled = false
        lifecycleScope.launch {
            val current = UpdateRepository.currentVersionCode(this@SettingsActivity)
            val info = runCatching { UpdateRepository.check(this@SettingsActivity) }.getOrNull()
            preferences.lastUpdateCheckAt = System.currentTimeMillis()
            updateLastUpdateText()
            if (info == null) {
                AppLog.w("SettingsActivity 检查更新失败")
                toast(getString(R.string.about_update_failed))
                AnalyticsTracker.track(
                    "about_update_result",
                    mapOf("result" to "failed")
                )
                binding.checkUpdateButton.isEnabled = true
                return@launch
            }
            val remote = info.versionCode ?: 0L
            if (remote > current) {
                AppLog.i("SettingsActivity 发现新版本：$current -> $remote")
                toast(getString(R.string.about_update_found))
                val updated = runCatching {
                    AppUpdateManager.checkAndInstallNow(this@SettingsActivity)
                }.getOrDefault(false)
                AppLog.i("SettingsActivity 更新安装结果：${if (updated) "成功" else "失败"}")
                AnalyticsTracker.track(
                    "about_update_result",
                    mapOf("result" to if (updated) "installed" else "failed")
                )
                if (!updated) toast(getString(R.string.about_update_failed))
            } else {
                AppLog.i("SettingsActivity 当前已是最新版本：$current")
                toast(getString(R.string.about_update_latest))
                AnalyticsTracker.track(
                    "about_update_result",
                    mapOf("result" to "latest")
                )
            }
            binding.checkUpdateButton.isEnabled = true
        }
    }

    private fun updateLastUpdateText() {
        val last = preferences.lastUpdateCheckAt
        binding.lastUpdateText.text = if (last <= 0L) {
            getString(R.string.about_last_update_never)
        } else {
            getString(
                R.string.about_last_update,
                SimpleDateFormat("MM月dd日 HH:mm", Locale.getDefault()).format(Date(last))
            )
        }
    }

    private fun showHowTo() {
        AppDialogManager.showConfirm(
            this,
            AppDialogConfig(
                title = getString(R.string.about_help_title),
                message = getString(R.string.about_help_message),
                confirmText = getString(R.string.about_ok)
            )
        )
    }

    private fun openAgreement(titleRes: Int, urlRes: Int, type: String) {
        AnalyticsTracker.track("about_agreement_click", mapOf("type" to type))
        WebViewActivity.start(this, getString(titleRes), getString(urlRes))
    }

    private fun displayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(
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

    private fun toast(message: String) {
        ToastUtils.show(this, message)
    }

    private companion object {
        const val ACCOUNT_MANAGE_DIALOG_TOKEN = "settings_account_manage"
    }
}
