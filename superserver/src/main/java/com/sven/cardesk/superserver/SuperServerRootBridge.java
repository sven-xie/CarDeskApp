package com.sven.cardesk.superserver;

import android.os.IBinder;

import com.sven.cardesk.superserver.utils.MyLogUtils;

/**
 * 保存由 root helper（app_process）通过 SuperServer APP 的 ContentProvider
 * 回传的 IMySuperServer Binder。仅用于非平台签名模拟系统 APP 的测试环境。
 */
public final class SuperServerRootBridge {

    private static final String TAG = "SuperServerRootBridge";
    private static final Object LOCK = new Object();
    private static volatile IBinder sRootBinder;

    private SuperServerRootBridge() {
    }

    public static void setRootBinder(IBinder binder) {
        synchronized (LOCK) {
            sRootBinder = binder;
            LOCK.notifyAll();
        }
        MyLogUtils.logI(TAG + " root binder registered: " + binder);
    }

    public static IBinder getRootBinder() {
        IBinder binder = sRootBinder;
        if (binder != null && binder.pingBinder()) {
            return binder;
        }
        return null;
    }

    public static IBinder awaitRootBinder(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        synchronized (LOCK) {
            while (true) {
                IBinder binder = sRootBinder;
                if (binder != null && binder.pingBinder()) {
                    return binder;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0L) {
                    return null;
                }
                try {
                    LOCK.wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }
}
