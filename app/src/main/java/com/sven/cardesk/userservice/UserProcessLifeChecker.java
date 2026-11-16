package com.sven.cardesk.userservice;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.RemoteException;

import com.sven.cardesk.appservice.IMyAppService;
import com.sven.cardesk.superserver.SuperServerConstants;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.adapter.ProcessObserverAdapter;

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

    private static IMyAppService sService;
    /**
     * 一次任务栈查询的最大任务数。
     */
    private static final int TASK_QUERY_MAX = 100;
    private static volatile Handler sHandler;
    private static final ProcessObserver sObserver = new ProcessObserver();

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

        HandlerThread thread = new HandlerThread("UserProcessLifeChecker");
        thread.start();
        sHandler = new Handler(thread.getLooper());

        try {
            // 这里不能直接用 rikka.hidden.compat.ActivityManagerApis：
            // UserService 是从 APP APK 加载到 MySuperServer 进程的，
            // 该 classloader 下 compat 的 Services 可能拿不到 IActivityManager。
            // 走 ActivityManager.getService() 与 startActivity 使用同一套入口。
//            registerProcessObserver(sObserver);
            ActivityManagerApis.registerProcessObserver(sObserver);
            UserMyLogUtils.logI(TAG + " UserProcessLifeChecker 已注册进程监听");
        } catch (Throwable throwable) {
            UserMyLogUtils.logE(TAG + " UserProcessLifeChecker 注册进程监听失败", throwable);
        }
    }


//    private static Object sActivityManager;
//
//    private static Object getActivityManager() throws Exception {
//        if (sActivityManager != null) {
//            return sActivityManager;
//        }
//        Object activityManager = Class.forName("android.app.ActivityManager")
//                .getMethod("getService")
//                .invoke(null);
//        if (activityManager != null) {
//            sActivityManager = activityManager;
//            return activityManager;
//        }
//        Object binder = Class.forName("android.os.ServiceManager")
//                .getMethod("getService", String.class)
//                .invoke(null, "activity");
//        if (binder == null) {
//            return null;
//        }
//        activityManager = Class.forName("android.app.IActivityManager$Stub")
//                .getMethod("asInterface", IBinder.class)
//                .invoke(null, binder);
//        sActivityManager = activityManager;
//        return activityManager;
//    }
//
//    private static void registerProcessObserver(ProcessObserver observer) throws Exception {
//        Object activityManager = getActivityManager();
//        if (activityManager == null) {
//            throw new IllegalStateException("ActivityManager.getService() returned null");
//        }
//        Method method = Class.forName("android.app.IActivityManager")
//                .getMethod("registerProcessObserver",
//                        Class.forName("android.app.IProcessObserver"));
//        method.invoke(activityManager, observer);
//    }
//
//    @SuppressWarnings("unchecked")
//    private static List<ActivityManager.RunningTaskInfo> getRunningTasks(int max)
//            throws Exception {
//        Object activityManager = getActivityManager();
//        if (activityManager == null) {
//            return null;
//        }
//        Method method = Class.forName("android.app.IActivityManager")
//                .getMethod("getTasks", int.class);
//        return (List<ActivityManager.RunningTaskInfo>) method.invoke(activityManager, max);
//    }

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
                uid = context.getPackageManager().getPackageUid(packageName, userId);
            } catch (Throwable throwable) {
                UserMyLogUtils.logW(TAG + " registerWindowApp getPackageUid error: " + throwable);
            }
        }
        WindowApp info = new WindowApp(packageName, displayId, uid);
        sWindowApps.put(displayId, info);
        sSleepNotified.remove(displayId);
        UserMyLogUtils.logI(TAG + " registerWindowApp package=" + packageName
                + " displayId=" + displayId + " uid=" + uid);
        // 注册时应用可能已经因为资源紧张被回收，延迟确认一次。
        checkWindowAppAlive(info, 5_000L);
    }

    public static void unregisterWindowApp(int displayId) {
        if (displayId <= 0) {
            return;
        }
        WindowApp removed = sWindowApps.remove(displayId);
        sSleepNotified.remove(displayId);
        if (removed != null) {
            UserMyLogUtils.logI(TAG + " unregisterWindowApp package=" + removed.packageName
                    + " displayId=" + displayId);
        }
    }

    private static final CheckRunnable checkRunnable = new CheckRunnable();

    private static void checkWindowAppAlive(final WindowApp info, long delayMs) {
        Handler handler = sHandler;
        if (handler == null) {
            return;
        }
        sHandler.removeCallbacks(checkRunnable);
        checkRunnable.setInfo(info);
        handler.postDelayed(checkRunnable, delayMs);
    }

    private static class CheckRunnable implements Runnable {
        private WindowApp info;

        public void setInfo(WindowApp info) {
            this.info = info;
        }

        @Override
        public void run() {
            WindowApp current = sWindowApps.get(info.displayId);
            if (current == null || !current.packageName.equals(info.packageName)) {
                // 窗口已经切换应用 / 关闭。
                return;
            }
            if (isPackageRunning(current)) {
                UserMyLogUtils.logI(TAG + " checkWindowAppAlive package=" + current.packageName
                        + " 仍存活 displayId=" + current.displayId);
                return;
            }
            UserMyLogUtils.logI(TAG + " checkWindowAppAlive package=" + current.packageName
                    + " 已死亡/休眠 displayId=" + current.displayId);
            notifyWindowAppSleeping(current);
        }
    }

    /**
     * 判断窗口 APP 是否仍在运行。
     *
     * <p>优先使用任务栈：窗口 display 上存在该包正在运行的任务，说明窗口
     * 仍然有 Activity 在显示；没有运行中的任务时，再结合进程 / Activity
     * 进程是否存活，避免窗口切换和任务重建瞬间误报。</p>
     */
    private static boolean isPackageRunning(WindowApp info) {
        return isWindowTaskRunning(info);
    }

    /**
     * 窗口 display 上是否存在该包正在运行的任务。
     *
     * @return true 有运行中任务；false 没有；null 任务栈查询失败。
     */
    private static boolean isWindowTaskRunning(WindowApp info) {
        try {
            List<ActivityManager.RunningTaskInfo> tasks = ActivityManagerApis.getTasks(TASK_QUERY_MAX);
            if (tasks == null) {
                return true;
            }
            for (ActivityManager.RunningTaskInfo task : tasks) {
                if (task == null || !task.isRunning) {
                    continue;
                }
                int displayId = getTaskDisplayId(task);
                if (displayId != Integer.MIN_VALUE && info.displayId > 0
                        && displayId != info.displayId) {
                    continue;
                }
                String packageName = getTaskPackageName(task);
                if (info.packageName.equals(packageName)) {
                    UserMyLogUtils.logI(TAG + " isWindowTaskRunning matched package="
                            + info.packageName + " displayId=" + info.displayId
                            + " taskId=" + task.taskId + " taskDisplayId=" + displayId);
                    return true;
                }
            }
            UserMyLogUtils.logI(TAG + " isWindowTaskRunning no running task package="
                    + info.packageName + " displayId=" + info.displayId);
            return false;
        } catch (Throwable throwable) {
            UserMyLogUtils.logW(TAG + " isWindowTaskRunning error: " + throwable);
            return true;
        }
    }

    private static int getTaskDisplayId(ActivityManager.RunningTaskInfo task) {
        try {
            Field field = task.getClass().getField("displayId");
            return field.getInt(task);
        } catch (Throwable ignore) {
            try {
                Field field = task.getClass().getDeclaredField("displayId");
                field.setAccessible(true);
                return field.getInt(task);
            } catch (Throwable throwable) {
                return Integer.MIN_VALUE;
            }
        }
    }

    private static String getTaskPackageName(ActivityManager.RunningTaskInfo task) {
        if (task.topActivity != null) {
            return task.topActivity.getPackageName();
        }
        if (task.baseActivity != null) {
            return task.baseActivity.getPackageName();
        }
        return null;
    }

    private static void recordUidPid(int uid, int pid) {
        if (uid <= 0 || pid <= 0) {
            return;
        }
        sUidPids.computeIfAbsent(uid, key -> Collections.synchronizedSet(new HashSet<>()))
                .add(pid);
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
            }
        }
    }

    private static void notifyWindowAppSleeping(WindowApp info) {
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
            if (foregroundActivities) {
                recordUidPid(uid, pid);
                clearSleepNotifiedForUid(uid);
            }
        }

        @Override
        public void onForegroundServicesChanged(int pid, int uid, int serviceTypes)
                throws RemoteException {
            recordUidPid(uid, pid);
            UserMyLogUtils.logI(TAG + " UserProcessLifeChecker onForegroundServicesChanged pid="
                    + pid + " uid=" + uid);
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            removeUidPid(uid, pid);
            // 进程死亡后延迟确认，
            // 避免把瞬时重启误判为休眠；确认后通过 IMyAppService 通知 APP。
            for (WindowApp info : sWindowApps.values()) {
                if (info.uid == uid || info.uid <= 0) {
                    UserMyLogUtils.logI(TAG + " UserProcessLifeChecker onProcessDied pid=" + pid
                            + " uid=" + uid);
                    checkWindowAppAlive(info, 5_000L);
                }
            }
        }
    }


    static final class WindowApp {
        final String packageName;
        final int displayId;
        final int uid;

        WindowApp(String packageName, int displayId, int uid) {
            this.packageName = packageName == null ? "" : packageName;
            this.displayId = displayId;
            this.uid = uid;
        }
    }
}
