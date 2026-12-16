package com.sven.cardesk.superserver;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.RemoteException;

import com.sven.cardesk.superserver.utils.MyLogUtils;

import java.util.List;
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

    private static volatile MySuperServerService sService;
    private static volatile String sPackageName = "";
    private static volatile String sProviderPackage = "";
    private static volatile String sToken = "";
    private static volatile int sUserId;
    private static volatile int sAppUid = -1;

    private static volatile Handler sHandler;
    private static volatile int sLastRegisteredPid = -1;
    private static final AtomicInteger sRequestId = new AtomicInteger();

    private static final ProcessObserver sObserver = new ProcessObserver();

    private RemoteBinderSender() {
    }

    public static void register(
            MySuperServerService service,
            String packageName,
            String token,
            int userId,
            int appUid
    ) {
        register(service, packageName, packageName, token, userId, appUid);
    }

    public static void register(
            MySuperServerService service,
            String packageName,
            String providerPackage,
            String token,
            int userId,
            int appUid
    ) {
        sService = service;
        sPackageName = packageName == null ? "" : packageName;
        sProviderPackage = providerPackage == null ? sPackageName : providerPackage;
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
            boolean success = MySuperServerHelper.tryRegisterBinder(
                    sService, sPackageName, sProviderPackage, sToken, sUserId);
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
//        int appUid = sAppUid;
//        if (appUid > 0 && uid == appUid) {
//            return true;
//        }
        if (sPackageName.isEmpty()) {
            return false;
        }
        try {
            List<String> packages = PackageManagerApis.getPackagesForUidNoThrow(uid);
            if (packages == null || !packages.contains(sPackageName)) {
                return false;
            }
            // APP 卸载重装后 UID 可能变化。模块内置服务端会长期运行，
            // 不能一直使用旧的 APP_UID，否则新进程永远收不到 Binder。
//            if (appUid != uid) {
//                sAppUid = uid;
//                MyLogUtils.logI(TAG + " APP uid 已更新：" + appUid + " -> " + uid);
//            }
            return true;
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
            if (!isTargetUid(uid)) {
                return;
            }
            MyLogUtils.logI(TAG + " RemoteBinderSender onForegroundServicesChanged pid="
                    + pid + " uid=" + uid);
            requestSend(pid);
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            if (!isTargetUid(uid)) {
                return;
            }
            MyLogUtils.logI(TAG + " RemoteBinderSender onProcessDied pid=" + pid
                    + " uid=" + uid);
            if (sLastRegisteredPid == pid) {
                sLastRegisteredPid = -1;
            }
            // 让仍在等待的旧重试链失效。
            sRequestId.incrementAndGet();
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
