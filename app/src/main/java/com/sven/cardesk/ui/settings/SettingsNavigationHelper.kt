package com.sven.cardesk.ui.settings

import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.databinding.SettingsSidebarBinding
import com.sven.cardesk.ui.SettingsActivity
import kotlin.math.abs

/**
 * 左侧设置导航。
 *
 * 负责：导航点击定位到对应分组、内容滚动时同步高亮、
 * 以及导航项超出侧栏可视区域时自动滚动到可见位置。
 */
class SettingsNavigationHelper(
    activity: SettingsActivity,
    private val sidebar: SettingsSidebarBinding,
    private val scrollView: ScrollView,
    private val content: View
) : SettingsSectionHelper(activity) {

    private val navs = listOf(
        sidebar.navAccount,
        sidebar.navOrderAssistant,
        sidebar.navShortcut,
        sidebar.navDesktop,
        sidebar.navVoiceAssistant,
        sidebar.navAppearance,
        sidebar.navTopBar,
        sidebar.navDock,
        sidebar.navAbout
    )

    private var sections: List<View> = emptyList()
    private var pendingNavIndex: Int? = null
    private var pendingScrollY = -1

    /** [sections] 顺序必须与 [navs] 保持一致。 */
    fun bind(sections: List<View>) {
        this.sections = sections
        navs.forEachIndexed { index, nav ->
            nav.setOnClickListener { onNavClick(index, nav) }
        }
        select(0)
        scrollView.setOnScrollChangeListener { _, _, scrollY, _, _ -> onScroll(scrollY) }
    }

    private fun onNavClick(index: Int, nav: TextView) {
        select(index)
        ensureNavVisible(nav)
        val maxScroll = maxScroll()
        val target = if (index == sections.lastIndex) {
            maxScroll
        } else {
            sections[index].top.coerceAtMost(maxScroll)
        }
        pendingNavIndex = index
        pendingScrollY = target
        scrollView.smoothScrollTo(0, target)
        scrollView.postDelayed({
            if (pendingNavIndex == index) {
                pendingNavIndex = null
                select(index)
                ensureNavVisible(navs[index])
            }
        }, NAV_SCROLL_SETTLE_MS)
    }

    private fun onScroll(scrollY: Int) {
        val maxScroll = maxScroll()
        val pending = pendingNavIndex
        if (pending != null) {
            val reached = abs(scrollY - pendingScrollY) <= dp(2) ||
                    (pendingScrollY >= maxScroll - dp(2) && scrollY >= maxScroll - dp(2))
            if (reached) {
                pendingNavIndex = null
                select(pending)
                ensureNavVisible(navs[pending])
            }
            return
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
        select(selected)
        ensureNavVisible(navs[selected])
    }

    private fun maxScroll(): Int = (content.height - scrollView.height).coerceAtLeast(0)

    private fun select(selected: Int) {
        navs.forEachIndexed { index, nav ->
            val active = index == selected
            nav.setBackgroundResource(
                if (active) R.drawable.bg_settings_nav_selected else R.drawable.bg_settings_nav
            )
            nav.setTextColor(
                ContextCompat.getColor(
                    activity,
                    if (active) R.color.accent_cyan else R.color.text_secondary
                )
            )
        }
    }

    private fun ensureNavVisible(nav: TextView) {
        val scroll = sidebar.settingsNavScroll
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

    private companion object {
        const val NAV_SCROLL_SETTLE_MS = 1800L
    }
}
