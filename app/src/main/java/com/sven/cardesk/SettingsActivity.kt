package com.sven.cardesk

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sven.cardesk.account.LoginActivity
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.display.SecondaryDisplayManager
import com.sven.cardesk.core.theme.ThemeController
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.AppRepository
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.ShortcutAppsAdapter
import com.sven.cardesk.databinding.ActivitySettingsBinding
import com.sven.cardesk.media.MediaNotificationAccess
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.widget.MultiAppPickerDialog
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var preferences: DesktopPreferences
    private val appRepository by lazy { AppRepository(this) }
    private var allApps: List<AppInfo> = emptyList()
    private var pendingNavIndex: Int? = null
    private var pendingScrollY = -1
    private lateinit var shortcutAdapter: ShortcutAppsAdapter

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { applyBackground(it) }
        }

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { applyBackground(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

        binding.settingsToolbar.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        setupTheme()
        setupBackground()
        setupAccount()
        setupNavigation()
        setupSecondary()
        setupWindowLayout()
        setupBottomBar()
        setupShortcutApps()
        setupAbout()
        updateBackgroundUi()
    }

    override fun onResume() {
        super.onResume()
        setupThemeSelection()
        updateAccount()
        updateSecondaryStatus()
        updateMediaNotificationAccess()
        updateBackgroundUi()
    }

    override fun onPause() {
        super.onPause()
        (binding.backgroundPreviewImage.drawable as? AnimatedImageDrawable)?.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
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
                toast(getString(R.string.settings_background_unavailable))
                return
            }
        }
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
                binding.backgroundPreviewImage.setImageDrawable(null)
                binding.backgroundPreviewImage.visibility = View.GONE
                binding.backgroundPreviewLabel.visibility = View.VISIBLE
                binding.backgroundPreviewLabel.text =
                    getString(R.string.settings_background_default)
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
                    Log.w(TAG, "Unable to decode background preview", error)
                    binding.backgroundPreviewImage.visibility = View.GONE
                    binding.backgroundPreviewLabel.visibility = View.VISIBLE
                    binding.backgroundPreviewLabel.text = getString(
                        R.string.settings_background_unavailable
                    )
                }
            }
        }
    }

    private fun setupSecondary() {
        val ratio = preferences.secondaryWidthRatio
        binding.secondaryWidthSeek.min = 20
        binding.secondaryWidthSeek.max = 80
        binding.secondaryWidthSeek.progress = (ratio * 100f).roundToInt()
        updateSecondaryWidthLabel(binding.secondaryWidthSeek.progress)
        binding.secondaryWidthSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    updateSecondaryWidthLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    preferences.secondaryWidthRatio = seekBar.progress / 100f
                }
            }
        )
        updateSecondaryStatus()
    }

    private fun updateSecondaryWidthLabel(progress: Int) {
        binding.secondaryWidthValue.text =
            getString(R.string.settings_secondary_width_value, progress)
    }

    private fun setupWindowLayout() {
        binding.windowCountSeek.min = DesktopPreferences.MIN_WINDOW_COUNT
        binding.windowCountSeek.max = maxOf(
            DesktopPreferences.MAX_WINDOW_COUNT,
            preferences.windowCount
        )
        binding.windowCountSeek.progress = preferences.windowCount
        updateWindowCountLabel(binding.windowCountSeek.progress)
        binding.windowCountSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    updateWindowCountLabel(progress)
                    if (fromUser) preferences.windowCount = progress
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            }
        )
        binding.windowShrinkSeek.min = 1
        binding.windowShrinkSeek.max = 4
        binding.windowShrinkSeek.progress = preferences.windowShrinkCount
        updateWindowShrinkLabel(binding.windowShrinkSeek.progress)
        binding.windowShrinkSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    updateWindowShrinkLabel(progress)
                    if (fromUser) preferences.windowShrinkCount = progress
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            }
        )
    }

    private fun updateWindowCountLabel(count: Int) {
        binding.windowCountValue.text = getString(R.string.settings_window_count_value, count)
    }

    private fun updateWindowShrinkLabel(count: Int) {
        binding.windowShrinkValue.text = getString(R.string.settings_window_shrink_value, count)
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
    }

    private fun updateBottomBarHeightLabel(height: Int) {
        binding.bottomBarHeightValue.text =
            getString(R.string.settings_bottom_bar_height_value, height)
    }

    private fun updateSecondaryStatus() {
        val info = SecondaryDisplayManager.getDisplayInfo(this)
        val virtualWindows = getString(R.string.settings_virtual_windows, 3)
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
            if (LoginStore.isLoggedIn(this)) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.settings_logout)
                    .setMessage(R.string.settings_account_hint)
                    .setPositiveButton(R.string.settings_logout) { _, _ ->
                        LoginStore.clear(this)
                        updateAccount()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            } else {
                startActivity(Intent(this, LoginActivity::class.java))
            }
        }
    }

    private fun updateAccount() {
        val loggedIn = LoginStore.isLoggedIn(this)
        val nickname = LoginStore.nickname(this)
        if (loggedIn) {
            binding.accountName.text = nickname ?: getString(R.string.settings_logged_in_as, "")
            binding.accountSubtitle.text = getString(R.string.settings_account_hint)
            binding.accountAction.text = getString(R.string.settings_logout)
            binding.accountAction.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.accent_gray)
            )
            binding.accountAction.setIconResource(R.drawable.ic_settings)
        } else {
            binding.accountName.text = getString(R.string.settings_account_unlogged)
            binding.accountSubtitle.text = getString(R.string.settings_account_hint)
            binding.accountAction.text = getString(R.string.settings_login_wechat)
            binding.accountAction.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.wechat_green)
            )
            binding.accountAction.setIconResource(R.drawable.ic_wechat)
        }
    }

    private fun setupNavigation() {
        val navs = listOf(
            binding.navAccount,
            binding.navAppearance,
            binding.navShortcut,
            binding.navDesktop,
            binding.navDock,
            binding.navAbout
        )
        val sections = listOf(
            binding.sectionAccount,
            binding.sectionAppearance,
            binding.sectionShortcut,
            binding.sectionDesktop,
            binding.sectionDock,
            binding.sectionAbout
        )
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
                val reached = kotlin.math.abs(scrollY - pendingScrollY) <= dp(2) ||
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
        binding.shortcutAppsList.layoutManager = GridLayoutManager(this, 3)
        binding.shortcutAppsList.adapter = shortcutAdapter
        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun onMove(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                target: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Boolean {
                shortcutAdapter.moveItem(
                    viewHolder.bindingAdapterPosition,
                    target.bindingAdapterPosition
                )
                return true
            }

            override fun onSwiped(
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                direction: Int
            ) = Unit

            override fun clearView(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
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
            allApps = appRepository.loadLaunchableApps()
            updateShortcutApps()
        }
    }

    private fun showShortcutPicker() {
        if (allApps.isEmpty()) {
            toast(getString(R.string.apps_loading))
            return
        }
        MultiAppPickerDialog(
            this,
            allApps,
            preferences.commonApps()
        ) { selectedPackages ->
            repeat(3) { index ->
                preferences.setCommonApp(index, selectedPackages.getOrNull(index))
            }
            updateShortcutApps()
        }.show()
    }

    private fun updateShortcutApps() {
        val slots = (0 until 3).map { index ->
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
        repeat(3) { index ->
            preferences.setCommonApp(index, ordered.getOrNull(index))
        }
    }

    private fun setupAbout() {
        val packageInfo = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }.getOrNull()
        val version = packageInfo?.versionName ?: "1.0"
        binding.versionText.text = getString(R.string.settings_version, version)
        binding.packageText.text = getString(R.string.settings_package, packageName)
        binding.mediaNotificationButton.setOnClickListener {
            MediaNotificationAccess.openSettings(this)
        }
        updateMediaNotificationAccess()
    }

    private fun updateMediaNotificationAccess() {
        val enabled = MediaNotificationAccess.isEnabled(this)
        binding.mediaNotificationStatus.text = getString(
            if (enabled) {
                R.string.settings_media_access_enabled
            } else {
                R.string.settings_media_access_disabled
            }
        )
        binding.mediaNotificationStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (enabled) R.color.accent_cyan else R.color.text_secondary
            )
        )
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
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TAG = "SettingsActivity"
    }
}
