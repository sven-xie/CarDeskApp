package com.sven.cardesk.ui

import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.LoginStateChangedEvent
import com.sven.cardesk.databinding.ActivitySettingsBinding
import com.sven.cardesk.update.AppUpdatePrompt
import com.sven.cardesk.ui.settings.AboutSettingsHelper
import com.sven.cardesk.ui.settings.AccountSettingsHelper
import com.sven.cardesk.ui.settings.AppearanceSettingsHelper
import com.sven.cardesk.ui.settings.DesktopSettingsHelper
import com.sven.cardesk.ui.settings.DockSettingsHelper
import com.sven.cardesk.ui.settings.OrderAssistantSettingsHelper
import com.sven.cardesk.ui.settings.SettingsAppListHelper
import com.sven.cardesk.ui.settings.SettingsNavigationHelper
import com.sven.cardesk.ui.settings.ShortcutAppsSettingsHelper
import com.sven.cardesk.ui.settings.TopBarSettingsHelper
import com.sven.cardesk.ui.settings.VoiceAssistantSettingsHelper
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode

/**
 * 设置页。
 *
 * 只负责隐私校验、窗口配置、各设置分组 Helper 的装配与生命周期转发。
 * 具体设置项逻辑见 `ui.settings` 包下的各个 Helper，
 * 每个分组的布局也拆分为独立的 `settings_section_*.xml`。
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
    private lateinit var topBarHelper: TopBarSettingsHelper
    private lateinit var shortcutHelper: ShortcutAppsSettingsHelper
    private lateinit var desktopHelper: DesktopSettingsHelper
    private lateinit var voiceAssistantHelper: VoiceAssistantSettingsHelper
    private lateinit var orderAssistantHelper: OrderAssistantSettingsHelper
    private lateinit var dockHelper: DockSettingsHelper
    private lateinit var aboutHelper: AboutSettingsHelper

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

        binding.settingsSidebar.settingsToolbar.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        appListHelper = SettingsAppListHelper(this)
        navigationHelper = SettingsNavigationHelper(
            this,
            binding.settingsSidebar,
            binding.settingsScroll,
            binding.settingsContent
        )
        accountHelper = AccountSettingsHelper(this, binding.sectionAccount)
        appearanceHelper = AppearanceSettingsHelper(this, binding.sectionAppearance)
        topBarHelper = TopBarSettingsHelper(this, binding.sectionTopBar)
        shortcutHelper = ShortcutAppsSettingsHelper(this, binding.sectionShortcut, appListHelper)
        desktopHelper = DesktopSettingsHelper(this, binding.sectionDesktop)
        voiceAssistantHelper =
            VoiceAssistantSettingsHelper(this, binding.sectionVoiceAssistant)
        orderAssistantHelper =
            OrderAssistantSettingsHelper(this, binding.sectionOrderAssistant, appListHelper)
        dockHelper = DockSettingsHelper(this, binding.sectionDock)
        aboutHelper = AboutSettingsHelper(this, binding.sectionAbout)

        accountHelper.setup()
        appearanceHelper.setup()
        topBarHelper.setup()
        shortcutHelper.setup()
        desktopHelper.refresh()
        voiceAssistantHelper.setup()
        orderAssistantHelper.setup()
        dockHelper.setup()
        aboutHelper.setup()
        navigationHelper.bind(
            listOf(
                binding.sectionAccount.root,
                binding.sectionOrderAssistant.root,
                binding.sectionShortcut.root,
                binding.sectionDesktop.root,
                binding.sectionVoiceAssistant.root,
                binding.sectionAppearance.root,
                binding.sectionTopBar.root,
                binding.sectionDock.root,
                binding.sectionAbout.root
            )
        )
        appListHelper.load()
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
        appearanceHelper.onResume()
        accountHelper.onResume()
        desktopHelper.refresh()
        voiceAssistantHelper.onResume()
        orderAssistantHelper.onResume()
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
        appearanceHelper.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        AppUpdatePrompt.onActivityDestroyed(this)
        if (!privacyReady) return
        appearanceHelper.onPause()
    }
}
