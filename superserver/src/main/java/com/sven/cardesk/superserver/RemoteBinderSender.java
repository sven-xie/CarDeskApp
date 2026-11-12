package com.sven.cardesk.superserver;

import android.app.ActivityManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.RemoteException;

import com.sven.cardesk.appservice.IMyAppService;
import com.sven.cardesk.superserver.utils.MyLogUtils;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.PackageManagerApis;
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
public final class RemoteBinderSender {

    private static final String TAG = SuperServerConstants.PROCESS_NAME;

    /**
     * Provider 可能还没随 APP 进程发布完成，第一次发送失败后做有限次重试。
     * 这不是常驻轮询：重试次数耗尽后只依赖进程 / 前台事件。
     */
    private static final long[] RETRY_DELAYS_MS = {0L, 300L, 800L, 1_500L, 2_500L, 4_000L};

    /**
     * 一次任务栈查询的最大任务数。
     */
    private static final int TASK_QUERY_MAX = 100;

    private static volatile MySuperServerService sService;
    private static volatile String sPackageName = "";
    private static volatile String sToken = "";
    private static volatile int sUserId;
    private static volatile int sAppUid = -1;

    private static volatile Handler sHandler;
    private static volatile int sLastRegisteredPid = -1;
    private static final AtomicInteger sRequestId = new AtomicInteger();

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

    /**
     * 最近一次前台 Activity 所在进程：uid -> pid。
     */
    private static final ConcurrentHashMap<Integer, Integer> sUidActivityPids =
            new ConcurrentHashMap<>();

    /**
     * 进程名：pid -> processName，用于区分主进程与 :service 子进程。
     */
    private static final ConcurrentHashMap<Integer, String> sPidProcessNames =
            new ConcurrentHashMap<>();

    private RemoteBinderSender() {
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

    /**
     * 注册窗口承载的第三方 APP。注册后开始监听该 uid 的进程死亡事件，
     * 进程被系统回收后通过 IMyAppService.sendMsg 通知 APP。
     */
    public static void registerWindowApp(String packageName, int displayId) {
        if (packageName == null || packageName.isEmpty() || displayId <= 0) {
            return;
        }
        int uid = -1;
        try {
            uid = PackageManagerApis.getPackageUid(packageName, 0L, sUserId);
        } catch (Throwable throwable) {
            MyLogUtils.logW(TAG + " registerWindowApp getPackageUid error: " + throwable);
        }
        WindowApp info = new WindowApp(packageName, displayId, uid);
        sWindowApps.put(displayId, info);
        sSleepNotified.remove(displayId);
        MyLogUtils.logI(TAG + " registerWindowApp package=" + packageName
                + " displayId=" + displayId + " uid=" + uid);
        // 注册时应用可能已经因为资源紧张被回收，延迟确认一次。
        checkWindowAppAlive(info, 1_200L);
    }

    public static void unregisterWindowApp(int displayId) {
        if (displayId <= 0) {
            return;
        }
        WindowApp removed = sWindowApps.remove(displayId);
        sSleepNotified.remove(displayId);
        if (removed != null) {
            MyLogUtils.logI(TAG + " unregisterWindowApp package=" + removed.packageName
                    + " displayId=" + displayId);
        }
    }

    private static void checkWindowAppAlive(final WindowApp info, long delayMs) {
        Handler handler = sHandler;
        if (handler == null) {
            return;
        }
        handler.postDelayed(() -> {
            WindowApp current = sWindowApps.get(info.displayId);
            if (current == null || !current.packageName.equals(info.packageName)) {
                // 窗口已经切换应用 / 关闭。
                return;
            }
            if (isPackageRunning(current)) {
                MyLogUtils.logI(TAG + " checkWindowAppAlive package=" + current.packageName
                        + " 仍存活 displayId=" + current.displayId);
                return;
            }
            MyLogUtils.logI(TAG + " checkWindowAppAlive package=" + current.packageName
                    + " 已死亡/休眠 displayId=" + current.displayId);
            notifyWindowAppSleeping(current);
        }, delayMs);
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
            List<ActivityManager.RunningTaskInfo> tasks =
                    ActivityManagerApis.getTasks(TASK_QUERY_MAX);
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
                    MyLogUtils.logI(TAG + " isWindowTaskRunning matched package="
                            + info.packageName + " displayId=" + info.displayId
                            + " taskId=" + task.taskId + " taskDisplayId=" + displayId);
                    return true;
                }
            }
            MyLogUtils.logI(TAG + " isWindowTaskRunning no running task package="
                    + info.packageName + " displayId=" + info.displayId);
            return false;
        } catch (Throwable throwable) {
            MyLogUtils.logW(TAG + " isWindowTaskRunning error: " + throwable);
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
        MySuperServerService service = sService;
        IBinder appBinder = service == null ? null : service.getAppBinder();
        if (appBinder == null || !appBinder.isBinderAlive()) {
            MyLogUtils.logW(TAG + " notifyWindowAppSleeping app binder unavailable");
            sSleepNotified.remove(info.displayId);
            return;
        }
        try {
            JSONObject json = new JSONObject();
            json.put("type", "window_app_sleep");
            json.put("packageName", info.packageName);
            json.put("displayId", info.displayId);
            IMyAppService.Stub.asInterface(appBinder).sendMsg(json.toString());
            MyLogUtils.logI(TAG + " notifyWindowAppSleeping package=" + info.packageName
                    + " displayId=" + info.displayId);
        } catch (Throwable throwable) {
            sSleepNotified.remove(info.displayId);
            MyLogUtils.logW(TAG + " notifyWindowAppSleeping error: " + throwable);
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

    public static void register(
            MySuperServerService service,
            String packageName,
            String token,
            int userId,
            int appUid
    ) {
        sService = service;
        sPackageName = packageName == null ? "" : packageName;
        sToken = token == null ? "" : token;
        sUserId = userId;
        sAppUid = appUid;

        HandlerThread thread = new HandlerThread("RemoteBinderSender");
        thread.start();
        sHandler = new Handler(thread.getLooper());

        try {
            ActivityManagerApis.registerProcessObserver(sObserver);
            MyLogUtils.logI(TAG + " RemoteBinderSender 已注册进程监听");
        } catch (Throwable throwable) {
            MyLogUtils.logE(TAG + " RemoteBinderSender 注册进程监听失败", throwable);
        }

        // 服务端启动时 APP 可能已经存在，不会再有 onProcessStarted 回调，
        // 因此先主动发送一次；Provider 未就绪时由有限重试覆盖。
        requestSend(-1);
    }

    private static void requestSend(int pid) {
        final int requestId = sRequestId.incrementAndGet();
        scheduleSend(pid, 0, requestId);
    }

    private static void scheduleSend(int pid, int attempt, int requestId) {
        Handler handler = sHandler;
        if (handler == null) {
            return;
        }
        long delay = RETRY_DELAYS_MS[Math.min(attempt, RETRY_DELAYS_MS.length - 1)];
        handler.postDelayed(() -> {
            if (requestId != sRequestId.get()) {
                // 已有更新的进程事件，旧的重试链放弃。
                return;
            }
            if (pid > 0 && pid == sLastRegisteredPid) {
                return;
            }
            boolean success = MySuperServerHelper.tryRegisterBinder(
                    sService, sPackageName, sToken, sUserId);
            if (success) {
                sLastRegisteredPid = pid;
                MyLogUtils.logI(TAG + " RemoteBinderSender 发送 Binder 成功 pid=" + pid);
                return;
            }
            if (attempt + 1 < RETRY_DELAYS_MS.length) {
                scheduleSend(pid, attempt + 1, requestId);
            } else {
                MyLogUtils.logW(TAG + " RemoteBinderSender 发送 Binder 失败 pid=" + pid
                        + "，等待下一次进程 / 前台事件");
            }
        }, delay);
    }

    private static boolean isTargetUid(int uid) {
        int appUid = sAppUid;
        if (appUid > 0) {
            return uid == appUid;
        }
        if (sPackageName.isEmpty()) {
            return false;
        }
        try {
            List<String> packages = PackageManagerApis.getPackagesForUidNoThrow(uid);
            return packages != null && packages.contains(sPackageName);
        } catch (Throwable ignore) {
            return false;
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
            sPidProcessNames.put(pid, processName == null ? "" : processName);
            clearSleepNotifiedForUid(processUid);
            if (!isTarget(pid, processUid, packageUid, packageName, processName)) {
                return;
            }
            MyLogUtils.logI(TAG + " RemoteBinderSender onProcessStarted pid=" + pid
                    + " uid=" + processUid + " process=" + processName);
            requestSend(pid);
        }

        @Override
        public void onForegroundActivitiesChanged(int pid, int uid, boolean foregroundActivities)
                throws RemoteException {
            if (foregroundActivities) {
                recordUidPid(uid, pid);
                sUidActivityPids.put(uid, pid);
                clearSleepNotifiedForUid(uid);
            }
            if (!foregroundActivities || !isTargetUid(uid)) {
                return;
            }
            MyLogUtils.logI(TAG + " RemoteBinderSender onForegroundActivitiesChanged pid="
                    + pid + " uid=" + uid);
            requestSend(pid);
        }

        @Override
        public void onForegroundServicesChanged(int pid, int uid, int serviceTypes)
                throws RemoteException {
            recordUidPid(uid, pid);
            if (!isTargetUid(uid)) {
                return;
            }
            MyLogUtils.logI(TAG + " RemoteBinderSender onForegroundServicesChanged pid="
                    + pid + " uid=" + uid);
            requestSend(pid);
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            removeUidPid(uid, pid);
            sUidActivityPids.remove(uid, pid);
            sPidProcessNames.remove(pid);
            MyLogUtils.logI(TAG + " RemoteBinderSender onProcessDied pid=" + pid
                    + " uid=" + uid);
            if (isTargetUid(uid)) {
                if (sLastRegisteredPid == pid) {
                    sLastRegisteredPid = -1;
                }
                // 让仍在等待的旧重试链失效。
                sRequestId.incrementAndGet();
                return;
            }

            // 参考 CarPhoneExtention 的 checkAppAlive：进程死亡后延迟确认，
            // 避免把瞬时重启误判为休眠；确认后通过 IMyAppService 通知 APP。
            for (WindowApp info : sWindowApps.values()) {
                if (info.uid == uid || info.uid <= 0) {
                    checkWindowAppAlive(info, 1_000L);
                }
            }
        }

        private boolean isTarget(
                int pid,
                int processUid,
                int packageUid,
                String packageName,
                String processName
        ) {
            if (isTargetUid(processUid) || isTargetUid(packageUid)) {
                return true;
            }
            if (sPackageName.isEmpty()) {
                return false;
            }
            if (sPackageName.equals(packageName)) {
                // 只给 APP 主进程发送；子进程不需要直接持有 Binder。
                return processName == null || processName.isEmpty()
                        || sPackageName.equals(processName);
            }
            return false;
        }
    }
}
