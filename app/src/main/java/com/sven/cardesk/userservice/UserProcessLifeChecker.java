package com.sven.cardesk.userservice;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.RemoteException;

import com.sven.cardesk.appservice.IMyAppService;
import com.sven.cardesk.superserver.SuperServerConstants;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.adapter.ProcessObserverAdapter;
import rikka.hidden.compat.adapter.TaskStackListenerAdapter;

/**
 * 参考 CarPhoneExtention adbServer 的 RemoteBinderSender。
 *
 * <p>不再由服务端周期性轮询 APP。服务端启动后注册进程监听：</p>
 * <ul>
 *   <li>APP 主进程创建时，立即把当前 MySuperServer Binder 发给它；</li>
 *   <li>APP 进入前台 / 启动前台服务时再补发一次，处理 Provider 晚于进程创建
 *       就绪的时序；</li>
 *   <li>APP 进程死亡后清空记录，等下一次进程创建时重新发送。</li>
 * </ul>
 *
 * <p>这样既避免了 5 秒一次的长期轮询，也能覆盖 APP 进程被杀后重建的场景。</p>
 */
public final class UserProcessLifeChecker {

    private static final String TAG = SuperServerConstants.PROCESS_NAME;

    /**
     * Provider 可能还没随 APP 进程发布完成，第一次发送失败后做有限次重试。
     * 这不是常驻轮询：重试次数耗尽后只依赖进程 / 前台事件。
     */
    private static final long[] RETRY_DELAYS_MS = {0L, 300L, 800L, 1_500L, 2_500L, 4_000L};

    private static final String MSG_TYPE_WINDOW_TOP_ACTIVITY = "window_top_activity";

    /**
     * onForegroundActivitiesChanged 后延迟查询一次任务栈，给系统把新 Activity
     * 置顶 / 任务排序留出时间，同时合并短时间内的多次进程回调。
     */
    private static final long TOP_ACTIVITY_CHECK_DELAY_MS = 250L;

    private static volatile IMyAppService sService;
    /**
     * 一次任务栈查询的最大任务数。
     */
    private static final int TASK_QUERY_MAX = 100;
    private static volatile Handler sHandler;
    /** 进程监听属于常驻 MySuperServer 进程，只注册一次；APP 重启只更新 sService。 */
    private static volatile boolean sInitialized = false;
    private static final ProcessObserver sObserver = new ProcessObserver();
    private static final MyTaskObserver taskObserver = new MyTaskObserver();

    private static final HashMap<Integer, List<Integer>> uidPidListMap = new HashMap<>();

    /**
     * 当前窗口正在承载的第三方 APP：displayId -> 应用信息。
     */
    private static final ConcurrentHashMap<Integer, WindowApp> sWindowApps =
            new ConcurrentHashMap<>();

    /**
     * 已经通知过休眠的窗口，避免重复弹窗。
     */
    private static final Set<Integer> sSleepNotified = ConcurrentHashMap.newKeySet();

    /**
     * 进程监听得到的 pid 集合：uid -> pids。
     */
    private static final ConcurrentHashMap<Integer, Set<Integer>> sUidPids =
            new ConcurrentHashMap<>();

    private UserProcessLifeChecker() {
    }

    public static void init(
            IMyAppService appService
    ) {
        sService = appService;
        if (sInitialized) {
            // APP 进程重启后 MySuperServer 会重新 createUserService 并再次
            // attachAppBinder；这里只更新 service，不重复注册观察者 / 新建线程。
            UserMyLogUtils.logI(TAG + " UserProcessLifeChecker 复用已有进程监听");
            return;
        }
        sInitialized = true;

        HandlerThread thread = new HandlerThread("UserProcessLifeChecker");
        thread.start();
        sHandler = new Handler(thread.getLooper());

        try {
            // 这里不能直接用 rikka.hidden.compat.ActivityManagerApis：
            // UserService 是从 APP APK 加载到 MySuperServer 进程的，
            // 该 classloader 下 compat 的 Services 可能拿不到 IActivityManager。
            // 走 ActivityManager.getService() 与 startActivity 使用同一套入口。
            ActivityManagerApis.registerProcessObserver(sObserver);
            UserMyLogUtils.logI(TAG + " UserProcessLifeChecker 已注册进程监听");
        } catch (Throwable throwable) {
            UserMyLogUtils.logE(TAG + " UserProcessLifeChecker 注册进程监听失败", throwable);
        }

        try {
            // 这里不能直接用 rikka.hidden.compat.ActivityManagerApis：
            // UserService 是从 APP APK 加载到 MySuperServer 进程的，
            // 该 classloader 下 compat 的 Services 可能拿不到 IActivityManager。
            // 走 ActivityManager.getService() 与 startActivity 使用同一套入口。
            ActivityManagerApis.registerTaskStackListener(taskObserver);
            UserMyLogUtils.logI(TAG + " registerTaskStackListener 已注册任务栈监听");
        } catch (Throwable throwable) {
            UserMyLogUtils.logE(TAG + " registerTaskStackListener 注册任务栈监听失败", throwable);
        }
    }

    /**
     * APP 进程死亡后注销观察者并清空窗口 / 进程状态。
     *
     * <p>UserService 由 APP APK 的 PathClassLoader 加载；APP 重启后可能是一个
     * 新的 classloader / 新的静态实例。如果这里不注销，常驻 MySuperServer 会
     * 累积多份进程观察者与任务栈监听。清理后新实例可以重新注册。</p>
     */
    public static void onAppProcessDied() {
        Handler handler = sHandler;
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        if (sInitialized) {
            sInitialized = false;
            try {
                ActivityManagerApis.unregisterProcessObserver(sObserver);
            } catch (Throwable throwable) {
                UserMyLogUtils.logW(TAG + " 注销进程监听失败: " + throwable);
            }
            try {
                ActivityManagerApis.unregisterTaskStackListener(taskObserver);
            } catch (Throwable throwable) {
                UserMyLogUtils.logW(TAG + " 注销任务栈监听失败: " + throwable);
            }
            if (handler != null) {
                handler.getLooper().quitSafely();
            }
            sHandler = null;
        }
        sWindowApps.clear();
        sSleepNotified.clear();
        sUidPids.clear();
        synchronized (uidPidListMap) {
            uidPidListMap.clear();
        }
        UserMyLogUtils.logI(TAG + " UserProcessLifeChecker 已清理 APP 进程状态");
    }


    /**
     * 注册窗口承载的第三方 APP。注册后开始监听该 uid 的进程死亡事件，
     * 进程被系统回收后通过 IMyAppService.sendMsg 通知 APP。
     */
    public static void registerWindowApp(Context context, String packageName, int userId, int displayId) {
        if (packageName == null || packageName.isEmpty() || displayId <= 0) {
            return;
        }
        int uid = -1;
        if (context != null) {
            try {
                // PackageManager#getPackageUid(String, int) 的第二个参数是 flags，
                // 不是 userId。非 0 用户必须走 getPackageUidAsUser，否则会把
                // “用户 id”当作 flag 解析出错误 uid，进程死亡时误报窗口休眠。
                PackageManager pm = context.getPackageManager();
                if (userId <= 0) {
                    uid = pm.getPackageUid(packageName, 0);
                } else {
                    Method method = PackageManager.class.getMethod(
                            "getPackageUidAsUser", String.class, int.class);
                    Object value = method.invoke(pm, packageName, userId);
                    if (value instanceof Integer) {
                        uid = (Integer) value;
                    }
                }
            } catch (Throwable throwable) {
                UserMyLogUtils.logW(TAG + " registerWindowApp getPackageUid error: " + throwable);
            }
        }
        WindowApp old = sWindowApps.remove(displayId);
        if (old != null && sHandler != null) {
            sHandler.removeCallbacks(old.checkLiveRunnable);
        }
        WindowApp info = new WindowApp(packageName, displayId, uid);
        info.setCheckLiveRunnable(new Runnable() {
            @Override
            public void run() {
                notifyWindowAppSleeping(info);
            }
        });
        sWindowApps.put(displayId, info);
        sSleepNotified.remove(displayId);
        UserMyLogUtils.logI(TAG + " registerWindowApp package=" + packageName
                + " displayId=" + displayId + " uid=" + uid);
        // 注册时应用可能已经因为资源紧张被回收，延迟确认一次。
    }

    public static void unregisterWindowApp(int displayId) {
        if (displayId <= 0) {
            return;
        }
        WindowApp removed = sWindowApps.remove(displayId);
        sSleepNotified.remove(displayId);
        if (removed != null) {
            // 取消尚未触发的“窗口休眠”延迟通知：窗口主动重启 / 切换应用时会先
            // 强制停止目标 APP 进程，进程死亡回调已经排队，但不能再误报休眠。
            Handler handler = sHandler;
            if (handler != null) {
                handler.removeCallbacks(removed.checkLiveRunnable);
            }
            UserMyLogUtils.logI(TAG + " unregisterWindowApp package=" + removed.packageName
                    + " displayId=" + displayId);
        }
    }

//    /**
//     * 判断窗口 APP 是否仍在运行。
//     *
//     * <p>优先使用任务栈：窗口 display 上存在该包正在运行的任务，说明窗口
//     * 仍然有 Activity 在显示；没有运行中的任务时，再结合进程 / Activity
//     * 进程是否存活，避免窗口切换和任务重建瞬间误报。</p>
//     */
//    private static boolean isPackageRunning(WindowApp info) {
//        return isWindowTaskRunning(info);
//    }
//
//    /**
//     * 窗口 display 上是否存在该包正在运行的任务。
//     *
//     * @return true 有运行中任务；false 没有；null 任务栈查询失败。
//     */
//    private static boolean isWindowTaskRunning(WindowApp info) {
//        try {
//            List<ActivityManager.RunningTaskInfo> tasks = ActivityManagerApis.getTasks(TASK_QUERY_MAX);
//            if (tasks == null) {
//                return true;
//            }
//            for (ActivityManager.RunningTaskInfo task : tasks) {
//                if (task == null || !task.isRunning) {
//                    continue;
//                }
//                int displayId = getTaskDisplayId(task);
//                if (displayId != Integer.MIN_VALUE && info.displayId > 0
//                        && displayId != info.displayId) {
//                    continue;
//                }
//                String packageName = getTaskPackageName(task);
//                if (info.packageName.equals(packageName)) {
//                    UserMyLogUtils.logI(TAG + " isWindowTaskRunning matched package="
//                            + info.packageName + " displayId=" + info.displayId
//                            + " taskId=" + task.taskId + " taskDisplayId=" + displayId);
//                    return true;
//                }
//            }
//            UserMyLogUtils.logI(TAG + " isWindowTaskRunning no running task package="
//                    + info.packageName + " displayId=" + info.displayId);
//            return false;
//        } catch (Throwable throwable) {
//            UserMyLogUtils.logW(TAG + " isWindowTaskRunning error: " + throwable);
//            return true;
//        }
//    }


    private static Field displayIdField;
    private static Field displayIdField2;

    private static int getTaskDisplayId(ActivityManager.RunningTaskInfo task) {
        try {
            if (displayIdField == null) {
                displayIdField = task.getClass().getField("displayId");
            }
            return displayIdField.getInt(task);
        } catch (Throwable ignore) {
            try {
                if (displayIdField2 == null) {
                    displayIdField2 = task.getClass().getDeclaredField("displayId");
                }
                displayIdField2.setAccessible(true);
                return displayIdField2.getInt(task);
            } catch (Throwable throwable) {
                return -1;
            }
        }
    }

    private static String getTaskPackageName(ActivityManager.RunningTaskInfo task) {
        if (task.topActivity != null) {
            return task.topActivity.getPackageName();
        } else if (task.baseActivity != null) {
            return task.baseActivity.getPackageName();
        }
        return null;
    }

//    /**
//     * 记录窗口当前的最上层 Activity，作为后续变化判断的基线。
//     */
//    private static void seedLastTopActivity(int displayId) {
//        try {
//            List<ActivityManager.RunningTaskInfo> tasks =
//                    ActivityManagerApis.getTasks(TASK_QUERY_MAX);
//            String component = findTopComponent(tasks, displayId);
//            if (component != null) {
//                sLastTopActivities.put(displayId, component);
//            }
//        } catch (Throwable throwable) {
//            UserMyLogUtils.logW(TAG + " seedLastTopActivity error: " + throwable);
//        }
//    }

//    private static void scheduleTopActivityCheck() {
//        Handler handler = sHandler;
//        if (handler == null) {
//            return;
//        }
//        // 短时间内的多次进程回调只查询一次；不重复 removeCallbacks，避免
//        // 持续回调把检查一直往后推。
//        if (handler.hasCallbacks(sTopActivityCheck)) {
//            return;
//        }
//        handler.postDelayed(sTopActivityCheck, TOP_ACTIVITY_CHECK_DELAY_MS);
//    }

//    /**
//     * 进程前台状态变化后，检查所有窗口虚拟屏的最上层 Activity。
//     *
//     * <p>onForegroundActivitiesChanged 只告诉我们“某个进程进入了 / 退出了前台”，
//     * 不包含 displayId 和 Activity。这里统一查询一次任务栈，按 displayId 比较
//     * topActivity，只有真正切换页面时才把结果通过 IMyAppService.sendMsg 推给 APP。</p>
//     */
//    private static void checkWindowAppsTopActivity() {
//        if (sWindowApps.isEmpty()) {
//            return;
//        }
//        List<ActivityManager.RunningTaskInfo> tasks;
//        try {
//            tasks = ActivityManagerApis.getTasks(TASK_QUERY_MAX);
//        } catch (Throwable throwable) {
//            UserMyLogUtils.logW(TAG + " checkWindowAppsTopActivity getTasks error: " + throwable);
//            return;
//        }
//        if (tasks == null) {
//            return;
//        }
//        for (Map.Entry<Integer, WindowApp> entry : sWindowApps.entrySet()) {
//            int displayId = entry.getKey();
//            WindowApp info = entry.getValue();
//            String component = findTopComponent(tasks, displayId);
//            if (component == null) {
//                continue;
//            }
//            String previous = sLastTopActivities.put(displayId, component);
//            if (previous == null || previous.equals(component)) {
//                continue;
//            }
//            notifyWindowTopActivity(info, component);
//        }
//    }

//    /**
//     * 任务栈按最近使用排序，取指定 display 的第一条运行任务即可得到最上层 Activity。
//     */
//    private static String findTopComponent(
//            List<ActivityManager.RunningTaskInfo> tasks,
//            int displayId
//    ) {
//        if (tasks == null) {
//            return null;
//        }
//        for (ActivityManager.RunningTaskInfo task : tasks) {
//            if (task == null || !task.isRunning) {
//                continue;
//            }
//            if (getTaskDisplayId(task) != displayId) {
//                continue;
//            }
//            String component = getTaskActivityComponent(task);
//            if (component != null) {
//                return component;
//            }
//        }
//        return null;
//    }

    private static String getTaskActivityComponent(ActivityManager.RunningTaskInfo task) {
        String packageName;
        String className;
        if (task.topActivity != null) {
            packageName = task.topActivity.getPackageName();
            className = task.topActivity.getClassName();
        } else if (task.baseActivity != null) {
            packageName = task.baseActivity.getPackageName();
            className = task.baseActivity.getClassName();
        } else {
            return null;
        }
        if (packageName.isEmpty()) {
            return null;
        }
        if (className.isEmpty()) {
            return packageName;
        }
        return packageName + "/" + className;
    }

    private static void notifyWindowTopActivity(WindowApp info, String topActivity) {
        IMyAppService service = sService;
        if (service == null || service.asBinder() == null
                || !service.asBinder().isBinderAlive()) {
            UserMyLogUtils.logW(TAG + " notifyWindowTopActivity app binder unavailable");
            return;
        }
        try {
            JSONObject json = new JSONObject();
            json.put("type", MSG_TYPE_WINDOW_TOP_ACTIVITY);
            json.put("packageName", info.packageName);
            json.put("displayId", info.displayId);
            json.put("topActivity", topActivity);
            service.sendMsg(json.toString());
            UserMyLogUtils.logI(TAG + " notifyWindowTopActivity package=" + info.packageName
                    + " displayId=" + info.displayId + " top=" + topActivity);
        } catch (Throwable throwable) {
            UserMyLogUtils.logW(TAG + " notifyWindowTopActivity error: " + throwable);
        }
    }

    private static void recordUidPid(int uid, int pid) {
        if (uid <= 0 || pid <= 0) {
            return;
        }
        sUidPids.computeIfAbsent(uid, key -> Collections.synchronizedSet(new HashSet<>()))
                .add(pid);

        Handler handler = sHandler;
        WindowApp windowApp = null;
        for (WindowApp info : sWindowApps.values()) {
            if (info.uid == uid || info.uid <= 0) {
                windowApp = info;
                break;
            }
        }
        if (windowApp != null) {
            handler.removeCallbacks(windowApp.checkLiveRunnable);
        }
    }

    private static void removeUidPid(int uid, int pid) {
        if (uid <= 0 || pid <= 0) {
            return;
        }
        Set<Integer> pids = sUidPids.get(uid);
        if (pids == null) {
            return;
        }
        synchronized (pids) {
            pids.remove(pid);
            if (pids.isEmpty()) {
                sUidPids.remove(uid);

                Handler handler = sHandler;
                WindowApp windowApp = null;
                for (WindowApp info : sWindowApps.values()) {
                    if (info.uid == uid || info.uid <= 0) {
                        windowApp = info;
                        break;
                    }
                }
                if (windowApp != null) {
                    handler.postDelayed(windowApp.checkLiveRunnable, 1500);
                }
            }
        }
    }

    private static void notifyWindowAppSleeping(WindowApp info) {
        // 窗口已经注销 / 被新的 WindowApp 替换（主动重启、切换应用、分辨率刷新）
        // 时，旧的延迟休眠通知必须丢弃，避免新窗口弹出“长时间未使用，已强制休眠”。
        WindowApp current = sWindowApps.get(info.displayId);
        if (current != info) {
            UserMyLogUtils.logI(TAG + " notifyWindowAppSleeping skip stale package="
                    + info.packageName + " displayId=" + info.displayId);
            return;
        }
        // 进程已经重新拉起时也不要误报休眠。
        if (info.uid > 0) {
            Set<Integer> pids = sUidPids.get(info.uid);
            if (pids != null && !pids.isEmpty()) {
                UserMyLogUtils.logI(TAG + " notifyWindowAppSleeping skip alive package="
                        + info.packageName + " displayId=" + info.displayId);
                return;
            }
        }
        if (!sSleepNotified.add(info.displayId)) {
            return;
        }

        if (sService == null || sService.asBinder() == null
                || !sService.asBinder().isBinderAlive()) {
            UserMyLogUtils.logW(TAG + " notifyWindowAppSleeping app binder unavailable");
            sSleepNotified.remove(info.displayId);
            return;
        }
        try {
            JSONObject json = new JSONObject();
            json.put("type", "window_app_sleep");
            json.put("packageName", info.packageName);
            json.put("displayId", info.displayId);
            sService.sendMsg(json.toString());
            UserMyLogUtils.logI(TAG + " notifyWindowAppSleeping package=" + info.packageName
                    + " displayId=" + info.displayId);
        } catch (Throwable throwable) {
            sSleepNotified.remove(info.displayId);
            UserMyLogUtils.logW(TAG + " notifyWindowAppSleeping error: " + throwable);
        }
    }

    private static void checkAndNotifyWindowTopActivity(ActivityManager.RunningTaskInfo taskInfo) {
        String component = getTaskActivityComponent(taskInfo);
        if (component == null) {
            return;
        }
        int displayId = getTaskDisplayId(taskInfo);
        if (displayId < -1) {
            return;
        }
        for (WindowApp info : sWindowApps.values()) {
            if (component.startsWith(info.packageName) && info.displayId == displayId) {
                notifyWindowTopActivity(info, component);
                break;
            }
        }
    }

    private static void clearSleepNotifiedForUid(int uid) {
        for (Map.Entry<Integer, WindowApp> entry : sWindowApps.entrySet()) {
            WindowApp info = entry.getValue();
            if (info.uid == uid) {
                sSleepNotified.remove(entry.getKey());
            }
        }
    }

    private static final class ProcessObserver extends ProcessObserverAdapter {

        @Override
        public void onProcessStarted(
                int pid,
                int processUid,
                int packageUid,
                String packageName,
                String processName
        ) throws RemoteException {
            recordUidPid(processUid, pid);
            clearSleepNotifiedForUid(processUid);
            UserMyLogUtils.logI(TAG + " UserProcessLifeChecker onProcessStarted pid=" + pid
                    + " uid=" + processUid + " process=" + processName);
        }

        @Override
        public void onForegroundActivitiesChanged(int pid, int uid, boolean foregroundActivities)
                throws RemoteException {
            recordUidPid(uid, pid);
            clearSleepNotifiedForUid(uid);
        }

        @Override
        public void onForegroundServicesChanged(int pid, int uid, int serviceTypes)
                throws RemoteException {
            recordUidPid(uid, pid);
            clearSleepNotifiedForUid(uid);
            UserMyLogUtils.logI(TAG + " UserProcessLifeChecker onForegroundServicesChanged pid="
                    + pid + " uid=" + uid);
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            UserMyLogUtils.logI(TAG + " UserProcessLifeChecker onProcessDied pid="
                    + pid + " uid=" + uid);
            removeUidPid(uid, pid);
            // 进程死亡后延迟确认，
            // 避免把瞬时重启误判为休眠；确认后通过 IMyAppService 通知 APP。
        }
    }


    private static class MyTaskObserver extends TaskStackListenerAdapter {
        @Override
        public void onTaskStackChanged() {
            UserMyLogUtils.i("RemoteBinderSender MyTaskObserver onTaskStackChanged");
        }

        @Override
        public void onTaskDisplayChanged(int taskId, int newDisplayId) {
//            UserMyLogUtils.logI("RemoteBinderSender MyTaskObserver onTaskDisplayChanged taskId=" + taskId + ";newDisplayId=" + newDisplayId);
        }

        @Override
        public void onTaskMovedToFront(ActivityManager.RunningTaskInfo taskInfo) {
//            UserMyLogUtils.i("RemoteBinderSender MyTaskObserver onTaskMovedToFront taskInfo=" + taskInfo);
//            checkAndNotifyWindowTopActivity(taskInfo);
        }

        @Override
        public void onTaskCreated(int taskId, ComponentName componentName) {
            String packageName = componentName.getPackageName();
            UserMyLogUtils.logI("RemoteBinderSender MyTaskObserver onTaskCreated taskId=" + taskId + ";packageName=" + packageName);
        }

        @Override
        public void onActivityRotation(int displayId) {
        }

        @Override
        public void onTaskRequestedOrientationChanged(int taskId, int requestedOrientation) {
        }

        @Override
        public void onActivityRequestedOrientationChanged(int taskId, int requestedOrientation) {
        }
    }


    static final class WindowApp {
        final String packageName;
        final int displayId;
        final int uid;
        Runnable checkLiveRunnable;

        WindowApp(String packageName, int displayId, int uid) {
            this.packageName = packageName == null ? "" : packageName;
            this.displayId = displayId;
            this.uid = uid;
        }

        public void setCheckLiveRunnable(Runnable checkLiveRunnable) {
            this.checkLiveRunnable = checkLiveRunnable;
        }
    }
}
