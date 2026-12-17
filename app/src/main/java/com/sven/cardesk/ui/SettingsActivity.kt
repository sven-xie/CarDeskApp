package com.sven.cardesk.ui

import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.sven.cardesk.adb.AdbSettingsAvailability
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.LoginStateChangedEvent
import com.sven.cardesk.databinding.ActivitySettingsBinding
import com.sven.cardesk.databinding.SettingsSectionAboutBinding
import com.sven.cardesk.databinding.SettingsSectionAdbBinding
import com.sven.cardesk.databinding.SettingsSectionAppearanceBinding
import com.sven.cardesk.databinding.SettingsSectionDockBinding
import com.sven.cardesk.databinding.SettingsSectionTopBarBinding
import com.sven.cardesk.update.AppUpdatePrompt
import com.sven.cardesk.ui.settings.AboutSettingsHelper
import com.sven.cardesk.ui.settings.AccountSettingsHelper
import com.sven.cardesk.ui.settings.AdbSettingsHelper
import com.sven.cardesk.ui.settings.AppearanceSettingsHelper
import com.sven.cardesk.ui.settings.DockSettingsHelper
import com.sven.cardesk.ui.settings.SettingsAppListHelper
import com.sven.cardesk.ui.settings.SettingsNavigationHelper
import com.sven.cardesk.ui.settings.ShortcutAppsSettingsHelper
import com.sven.cardesk.ui.settings.TopBarSettingsHelper
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode

/**
 * 设置页。
 *
 * 只负责隐私校验、窗口配置、各设置分组 Helper 的装配与生命周期转发。
 * 具体设置项逻辑见 `ui.settings` 包下的各个 Helper，
 * 每个分组的布局也拆分为独立的 `settings_section_*.xml`。
 *
 * 首帧只装配账号分组，其余分组通过 [ViewStub] 在首帧绘制完成后补齐，
 * 避免一次性 inflate / measure 整页导致设置页打开明显卡顿。
 */
class SettingsActivity : AppCompatActivity() {

    private var privacyReady = false

    internal lateinit var binding: ActivitySettingsBinding
        private set
    internal lateinit var preferences: DesktopPreferences
        private set

    private lateinit var appListHelper: SettingsAppListHelper
    private lateinit var navigationHelper: SettingsNavigationHelper
    private lateinit var accountHelper: AccountSettingsHelper
    private lateinit var appearanceHelper: AppearanceSettingsHelper

    private lateinit var appearanceSectionBinding: SettingsSectionAppearanceBinding
    private lateinit var topBarSectionBinding: SettingsSectionTopBarBinding
    private lateinit var dockSectionBinding: SettingsSectionDockBinding
    private lateinit var aboutSectionBinding: SettingsSectionAboutBinding
    private lateinit var adbSectionBinding: SettingsSectionAdbBinding
    private var adbSettingsHelper: AdbSettingsHelper? = null

    private var allSectionsInflated = false
    private var accountReady = false
    private var adbSettingsEnabled = true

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
        applyOrientationLayout()
        AnalyticsTracker.track("settings_open")

        binding.settingsSidebar.settingsToolbar.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        appListHelper = SettingsAppListHelper(this)
        adbSettingsEnabled = AdbSettingsAvailability.shouldShow(this)
        if (!adbSettingsEnabled) {
            binding.settingsSidebar.navAdb.visibility = View.GONE
            binding.stubSectionAdb.visibility = View.GONE
        }
        navigationHelper = SettingsNavigationHelper(
            this,
            binding.settingsSidebar,
            binding.settingsScroll,
            binding.settingsContent,
            sectionsProvider = { sectionViews() },
            ensureAllSections = { ensureAllSections() },
            includeAdb = adbSettingsEnabled
        )
        navigationHelper.bind(
            if (adbSettingsEnabled) {
                listOf(0, 1, 2, 3, 4, 5)
            } else {
                listOf(0, 1, 2, 3, 4)
            }
        )
        accountHelper = AccountSettingsHelper(this, binding.sectionAccount)

        // 外观需要在 onStart 之前注册 ActivityResult，
        // 因此先构造 Helper，布局绑定等到 ViewStub 装配完成后再取。
        appearanceHelper = AppearanceSettingsHelper(
            activity = this,
            preferences = preferences,
            bindingProvider = {
                if (::appearanceSectionBinding.isInitialized) appearanceSectionBinding else null
            }
        )

        appListHelper.load()
        scheduleDeferredSectionInflation()
    }

    /**
     * 等首帧绘制完成后再装配剩余分组：用户先看到设置页出现，
     * 其余分组在打开动画期间分帧补齐，避免拖慢启动首帧或长时间阻塞主线程。
     */
    private fun scheduleDeferredSectionInflation() {
        val root = binding.root
        root.viewTreeObserver.addOnPreDrawListener(
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    val observer = root.viewTreeObserver
                    if (observer.isAlive) {
                        observer.removeOnPreDrawListener(this)
                    }
                    root.post { runDeferredInflation(0) }
                    return true
                }
            }
        )
    }

    private fun runDeferredInflation(step: Int) {
        if (allSectionsInflated || isFinishing || isDestroyed) return
        when (step) {
            0 -> {
                // 账号区首帧先用 XML 默认态展示，避免 Glide / 会员信息初始化拖慢首帧。
                accountHelper.setup()
                accountReady = true
                accountHelper.onResume()
            }

            1 -> inflateDockSection()
            2 -> inflateTopBarSection()
            3 -> inflateAppearanceSection()
            4 -> inflateAdbSection()
            5 -> {
                inflateAboutSection()
                allSectionsInflated = true
                return
            }
        }
        binding.settingsContent.post { runDeferredInflation(step + 1) }
    }

    private fun inflateAppearanceSection() {
        if (::appearanceSectionBinding.isInitialized) return
        appearanceSectionBinding = SettingsSectionAppearanceBinding.bind(
            binding.stubSectionAppearance.inflate()
        )
        appearanceHelper.setup()
    }

    private fun inflateTopBarSection() {
        if (::topBarSectionBinding.isInitialized) return
        topBarSectionBinding = SettingsSectionTopBarBinding.bind(
            binding.stubSectionTopBar.inflate()
        )
        TopBarSettingsHelper(this, topBarSectionBinding).setup()
    }

    private fun inflateDockSection() {
        if (::dockSectionBinding.isInitialized) return
        dockSectionBinding = SettingsSectionDockBinding.bind(
            binding.stubSectionDock.inflate()
        )
        DockSettingsHelper(this, dockSectionBinding).setup()
        ShortcutAppsSettingsHelper(this, dockSectionBinding, appListHelper).setup()
    }

    private fun inflateAdbSection() {
        if (!adbSettingsEnabled || adbSettingsHelper != null) return
        adbSectionBinding = SettingsSectionAdbBinding.bind(
            binding.stubSectionAdb.inflate()
        )
        val helper = AdbSettingsHelper(this, adbSectionBinding)
        adbSettingsHelper = helper
        helper.setup()
        helper.onResume()
    }

    private fun inflateAboutSection() {
        if (::aboutSectionBinding.isInitialized) return
        aboutSectionBinding = SettingsSectionAboutBinding.bind(
            binding.stubSectionAbout.inflate()
        )
        AboutSettingsHelper(this, aboutSectionBinding).setup()
    }

    private fun sectionViews(): List<View?> = buildList {
        add(binding.sectionAccount.root)
        add(if (::dockSectionBinding.isInitialized) dockSectionBinding.root else null)
        add(if (::topBarSectionBinding.isInitialized) topBarSectionBinding.root else null)
        add(if (::appearanceSectionBinding.isInitialized) appearanceSectionBinding.root else null)
        if (adbSettingsEnabled) {
            add(if (::adbSectionBinding.isInitialized) adbSectionBinding.root else null)
        }
        add(if (::aboutSectionBinding.isInitialized) aboutSectionBinding.root else null)
    }

    /** 导航点击时立即补齐所有分组，保证滚动定位准确。 */
    private fun ensureAllSections() {
        if (allSectionsInflated || isFinishing || isDestroyed) return
        if (!accountReady) {
            accountHelper.setup()
            accountReady = true
            accountHelper.onResume()
        }
        inflateDockSection()
        inflateTopBarSection()
        inflateAppearanceSection()
        inflateAdbSection()
        inflateAboutSection()
        allSectionsInflated = true
    }

    /**
     * 横竖屏切换时收窄左侧导航、减小内容区左右留白，避免竖屏下正文过窄。
     * SettingsActivity 声明了 orientation / screenSize configChanges，不会重建，
     * 因此这里主动按当前方向重新设置尺寸。
     */
    private fun applyOrientationLayout() {
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val sidebarWidth = dp(if (portrait) 148 else 180)
        binding.settingsSidebar.root.layoutParams =
            binding.settingsSidebar.root.layoutParams.apply {
                width = sidebarWidth
            }
        val horizontalPadding = dp(if (portrait) 20 else 32)
        binding.settingsContent.setPadding(
            horizontalPadding,
            dp(14),
            horizontalPadding,
            dp(36)
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!privacyReady) return
        applyOrientationLayout()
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
        if (::appearanceSectionBinding.isInitialized) appearanceHelper.onResume()
        if (accountReady) accountHelper.onResume()
        adbSettingsHelper?.onResume()
        AppUpdatePrompt.onActivityResumed(this)
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onLoginStateChanged(event: LoginStateChangedEvent) {
        if (!privacyReady) return
        accountHelper.onLoginStateChanged(event.loggedIn)
    }

    override fun onPause() {
        super.onPause()
        if (!privacyReady) return
        if (::appearanceSectionBinding.isInitialized) appearanceHelper.onPause()
        adbSettingsHelper?.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        AppUpdatePrompt.onActivityDestroyed(this)
        if (!privacyReady) return
        if (::appearanceSectionBinding.isInitialized) appearanceHelper.onPause()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
