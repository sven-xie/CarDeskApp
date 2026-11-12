package com.sven.cardesk.superserver;

import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import com.sven.cardesk.superserver.utils.MyLogUtils;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * MySuperServer 的 Binder 实现，运行在 app_process 进程中（通常为 root/shell）。
 *
 * <p>普通 AIDL 方法用于进程存活检测与 shell 执行；事务码
 * {@link SuperServerConstants#TRANSACT_PROXY} 用于把应用进程的 Binder 调用
 * 原样转发给目标系统服务，从而实现 Shizuku 风格的 Binder 代理。</p>
 *
 * <p>另外通过 {@link UserService#create} 从 APP APK 加载 UserService 实现，
 * 把它的 Binder 直接返回给 APP。</p>
 */
public final class MySuperServerService extends IMySuperServer.Stub {

    private static final String TAG = SuperServerConstants.PROCESS_NAME;

    private final int expectedUid;
    private final String expectedPackage;
    private final Map<String, IBinder> userServices = new ConcurrentHashMap<>();

    private volatile IBinder appBinder;

    public MySuperServerService(int expectedUid, String expectedPackage) {
        this.expectedUid = expectedUid;
        this.expectedPackage = expectedPackage;
    }

    @Override
    public boolean attach(IBinder appBinder) {
        this.appBinder = appBinder;
        MyLogUtils.logI("attach appBinder=" + appBinder);
        return true;
    }

    @Override
    public void keepAlive(int ping) {
        // 仅用于确认服务端仍然存活，无需额外处理。
    }

    @Override
    public String execShell(String command) {
        MyLogUtils.logI("execShell uid=" + android.os.Process.myUid() + " command=" + command);
        if (command == null || command.isEmpty()) {
            return "failed: empty command";
        }
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (output.length() > 0) {
                        output.append('\n');
                    }
                    output.append(line);
                }
            }
            int code = process.waitFor();
            String result = output.toString();
            MyLogUtils.logI("execShell resultCode=" + code + " output=" + result);
            if (code != 0) {
                return "failed:" + (result.isEmpty() ? ("exit " + code) : result);
            }
            return result.isEmpty() ? "success" : result;
        } catch (Throwable throwable) {
            MyLogUtils.logE("execShell error", throwable);
            return "failed:" + throwable;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    @Override
    public void destroy() {
        MyLogUtils.logI("destroy called, exiting MySuperServer");
        MySuperServer.requestQuit();
    }

    @Override
    public IBinder createUserService(
            String packageName,
            String apkPath,
            String className,
            int uid,
            int versionCode
    ) throws RemoteException {
//        int callingUid = Binder.getCallingUid();
//        if (callingUid != expectedUid) {
//            throw new SecurityException("createUserService denied for uid=" + callingUid
//                    + ", expected=" + expectedUid);
//        }
//        if (uid != expectedUid) {
//            throw new SecurityException("createUserService uid mismatch: " + uid
//                    + ", expected=" + expectedUid);
//        }
        if (expectedPackage != null && !expectedPackage.equals(packageName)) {
            throw new SecurityException("createUserService package mismatch: " + packageName);
        }
        if (className == null || className.isEmpty()) {
            throw new IllegalArgumentException("className is empty");
        }

        String key = packageName + ":" + className + ":" + versionCode;
        IBinder existing = userServices.get(key);
        if (existing != null && existing.pingBinder()) {
            MyLogUtils.logI("createUserService reuse " + key);
            return existing;
        }

        // 同一个 UserService 类如果版本升级，销毁旧版本缓存，避免继续使用旧实现。
        String classKey = packageName + ":" + className + ":";
        for (Map.Entry<String, IBinder> entry : userServices.entrySet()) {
            if (entry.getKey().startsWith(classKey) && !entry.getKey().equals(key)) {
                MyLogUtils.logI("createUserService remove stale " + entry.getKey());
                destroyUserServiceBinder(entry.getValue());
                userServices.remove(entry.getKey());
            }
        }

        IBinder binder = createUserServiceOnMainThread(packageName, apkPath, className, uid);
        if (binder == null) {
            throw new RemoteException("UserService.create returned null for " + className);
        }
        userServices.put(key, binder);
        MyLogUtils.logI("createUserService created " + key + " binder=" + binder);
        return binder;
    }

    /**
     * UserService.create 内部会调用 ActivityThread.systemMain()，它要求
     * 当前线程已经 prepare Looper。Binder 调用线程没有 Looper，因此切到
     * MySuperServer 的主线程执行，并同步等待结果。
     */
    private IBinder createUserServiceOnMainThread(
            String packageName,
            String apkPath,
            String className,
            int uid
    ) throws RemoteException {
        Handler mainHandler = MySuperServer.mainHandler;
        if (mainHandler == null) {
            return UserService.create(packageName, apkPath, className, uid);
        }

        final IBinder[] result = new IBinder[1];
        final Throwable[] error = new Throwable[1];
        CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                result[0] = UserService.create(packageName, apkPath, className, uid);
            } catch (Throwable throwable) {
                error[0] = throwable;
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new RemoteException("createUserService timeout");
            }
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new RemoteException("createUserService interrupted");
        }
        if (error[0] != null) {
            throw new RemoteException("createUserService failed: " + error[0]);
        }
        return result[0];
    }

    @Override
    public void destroyUserService(String className) throws RemoteException {
        int callingUid = Binder.getCallingUid();
//        if (callingUid != expectedUid) {
//            throw new SecurityException("destroyUserService denied for uid=" + callingUid);
//        }
        if (className == null) {
            return;
        }
        String keyPart = ":" + className + ":";
        for (Map.Entry<String, IBinder> entry : userServices.entrySet()) {
            if (entry.getKey().contains(keyPart)) {
                destroyUserServiceBinder(entry.getValue());
                userServices.remove(entry.getKey());
                MyLogUtils.logI("destroyUserService removed " + entry.getKey());
            }
        }
    }

    @Override
    public void registerWindowApp(String packageName, int displayId) throws RemoteException {
        int callingUid = Binder.getCallingUid();
        if (expectedUid > 0 && callingUid != expectedUid) {
            MyLogUtils.logW("registerWindowApp denied callingUid=" + callingUid
                    + " expected=" + expectedUid);
            return;
        }
        RemoteBinderSender.registerWindowApp(packageName, displayId);
    }

    @Override
    public void unregisterWindowApp(int displayId) throws RemoteException {
        int callingUid = Binder.getCallingUid();
        if (expectedUid > 0 && callingUid != expectedUid) {
            MyLogUtils.logW("unregisterWindowApp denied callingUid=" + callingUid
                    + " expected=" + expectedUid);
            return;
        }
        RemoteBinderSender.unregisterWindowApp(displayId);
    }

    private void destroyUserServiceBinder(IBinder binder) {
        if (binder == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        try {
            String descriptor = binder.getInterfaceDescriptor();
            if (descriptor == null || descriptor.isEmpty()) {
                descriptor = SuperServerConstants.USER_SERVICE_DESCRIPTOR;
            }
            data.writeInterfaceToken(descriptor);
            binder.transact(
                    SuperServerConstants.USER_SERVICE_DESTROY_TRANSACTION,
                    data,
                    null,
                    Binder.FLAG_ONEWAY);
        } catch (Throwable throwable) {
            MyLogUtils.logW("destroyUserServiceBinder error: " + throwable);
        } finally {
            data.recycle();
        }
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        if (code != SuperServerConstants.TRANSACT_PROXY) {
            return super.onTransact(code, data, reply, flags);
        }

        data.enforceInterface(IMySuperServer.Stub.DESCRIPTOR);
        IBinder targetBinder = data.readStrongBinder();
        int targetCode = data.readInt();
        int targetFlags = data.readInt();

        if (targetBinder == null) {
            MyLogUtils.logW("MySuperServerService proxy transact ignored: target binder is null");
            return true;
        }

        if (Objects.equals(targetBinder.getInterfaceDescriptor(), "com.sven.cardesk.IMyUserService")) {
            return super.onTransact(code, data, reply, flags);
        }

        MyLogUtils.i(String.format("MySuperServerService transact: uid=%d, descriptor=%s, code=%d", Binder.getCallingUid(), targetBinder.getInterfaceDescriptor(), targetCode));
        Parcel newData = Parcel.obtain();
        try {
            newData.appendFrom(data, data.dataPosition(), data.dataAvail());
        } catch (Throwable tr) {
            MyLogUtils.i("MySuperServerService appendFrom error=" + tr);
            return true;
        }
        try {
            long id = Binder.clearCallingIdentity();
            targetBinder.transact(targetCode, newData, reply, targetFlags);
            Binder.restoreCallingIdentity(id);
            MyLogUtils.i("MySuperServerService transact success");
        } finally {
            newData.recycle();
        }
        return true;
    }

    /**
     * 返回应用进程注册的 binder，便于服务端主动回调（暂时只用于存活检测）。
     */
    public IBinder getAppBinder() {
        return appBinder;
    }
}
