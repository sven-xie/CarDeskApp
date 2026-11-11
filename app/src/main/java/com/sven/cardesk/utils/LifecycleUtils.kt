package com.sven.cardesk.utils

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 全局 Activity 生命周期跟踪。
 *
 * 参考 EasyFloat 的 LifecycleUtils：用于在任意位置（Application、Service、工具类、
 * 浮窗等）获取当前最上面的 Activity，避免到处传 Context/Activity。
 *
 * 使用前需要在 Application 中调用 [init]，本项目已在 MyApplication 中初始化。
 */
object LifecycleUtils : Application.ActivityLifecycleCallbacks {

    /** 按创建顺序保存仍存活的 Activity。 */
    private val activities = CopyOnWriteArrayList<Activity>()

    /** 当前处于 RESUMED 状态的 Activity，按最近恢复顺序排列（兼容多窗口同时 resumed）。 */
    private val resumedActivities = CopyOnWriteArrayList<Activity>()

    @Volatile
    private var initialized = false

    /** 注册 Activity 生命周期监听；重复调用不会重复注册。 */
    fun init(application: Application) {
        if (initialized) return
        initialized = true
        application.registerActivityLifecycleCallbacks(this)
    }

    /**
     * 获取当前最上面的 Activity。
     *
     * 优先返回最近 RESUMED 的 Activity；如果正处于页面切换（旧页面 paused、新页面尚未
     * resumed），则回退到最后一个仍存活的 Activity。找不到时返回 null。
     */
    fun getTopActivity(): Activity? {
        resumedActivities.lastOrNull { it.isUsable() }?.let { return it }
        return activities.lastOrNull { it.isUsable() }
    }

    /** 获取当前最上面的 FragmentActivity；没有时返回 null。 */
    fun getTopFragmentActivity(): FragmentActivity? =
        getTopActivity() as? FragmentActivity

    /** 兼容常用命名：当前正在交互的 Activity。 */
    fun getCurrentActivity(): Activity? = getTopActivity()

    /** 仅获取处于 RESUMED 状态的 Activity；后台时返回 null。 */
    fun getResumedActivity(): Activity? =
        resumedActivities.lastOrNull { it.isUsable() }

    /** 应用是否处于前台（有 Activity 处于 RESUMED）。 */
    fun isForeground(): Boolean = getResumedActivity() != null

    /** 当前仍存活的 Activity 列表（栈底到栈顶）。 */
    fun getActivityStack(): List<Activity> = activities.filter { it.isUsable() }

    // ---------------------------------------------------------------- 生命周期回调

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        addIfAbsent(activity)
    }

    override fun onActivityStarted(activity: Activity) {
        addIfAbsent(activity)
        moveToTop(activity)
    }

    override fun onActivityResumed(activity: Activity) {
        addIfAbsent(activity)
        moveToTop(activity)
        resumedActivities.remove(activity)
        resumedActivities.add(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        resumedActivities.remove(activity)
    }

    override fun onActivityStopped(activity: Activity) {
        resumedActivities.remove(activity)
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        activities.remove(activity)
        resumedActivities.remove(activity)
    }

    // ---------------------------------------------------------------- 内部实现

    private fun addIfAbsent(activity: Activity) {
        if (!activities.contains(activity)) {
            activities.add(activity)
        }
    }

    private fun moveToTop(activity: Activity) {
        activities.remove(activity)
        activities.add(activity)
    }

    fun finishAll() {
        for (activity in activities) {
            activity.finish();
        }
    }

    private fun Activity.isUsable(): Boolean = !isFinishing && !isDestroyed
}
