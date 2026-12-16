package com.sven.cardesk.superserver;

import android.content.Context;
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
    private final String expectedPackage;
    private final Context hostContext;
    private final boolean standaloneApp;
    private final boolean useRootBridge;
    private final Map<String, IBinder> userServices = new ConcurrentHashMap<>();

    private volatile IBinder appBinder;

    public MySuperServerService(int expectedUid, String expectedPackage) {
        this(expectedUid, expectedPackage, null, false);
    }

    /**
     * @param hostContext    独立 SuperServer APP 进程的 Context；app_process 模式传 null
     * @param standaloneApp  true 表示运行在独立安装的 SuperServer APP 进程中
     */
    public MySuperServerService(
            int expectedUid,
            String expectedPackage,
            Context hostContext,
            boolean standaloneApp
    ) {
        this.expectedPackage = expectedPackage;
        this.hostContext = hostContext;
        this.standaloneApp = standaloneApp;
        this.useRootBridge = standaloneApp && hostContext != null
                && SuperServerPrivilege.needsRootBridge(hostContext);
    }

    private void enforceAllowedCaller() {
        if (!standaloneApp || hostContext == null) {
            return;
        }
        int uid = Binder.getCallingUid();
        if (!SuperServerAccessControl.isAllowedCaller(hostContext, uid)) {
            MyLogUtils.logW("MySuperServerService denied caller uid=" + uid);
            throw new SecurityException("SuperServer denied caller uid=" + uid);
        }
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
        if (standaloneApp) {
            // 独立 SuperServer APP 由系统托管，业务 APP 调用 destroy 不能杀掉
            // 共享的特权服务进程（其它绑定方 / 系统仍在使用）。
            MyLogUtils.logI("destroy called in standalone SuperServer APP, ignored");
            return;
        }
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
        if (expectedPackage != null && !expectedPackage.equals(packageName)) {
            throw new SecurityException("createUserService package mismatch: " + packageName);
        }
        if (className == null || className.isEmpty()) {
            throw new IllegalArgumentException("className is empty");
        }
        if (standaloneApp) {
            int callerUid = Binder.getCallingUid();
            if (!SuperServerAccessControl.isAllowedUserServiceRequest(
                    hostContext, callerUid, packageName, apkPath)) {
                throw new SecurityException(
                        "createUserService denied package=" + packageName
                                + " apk=" + apkPath + " callerUid=" + callerUid);
            }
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

        IBinder binder = createUserServiceOnMainThread(
                packageName, apkPath, className, uid, hostContext);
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
            int uid,
            Context hostContext
    ) throws RemoteException {
        // 独立 SuperServer APP 进程已经拥有正常的 Application / Looper，
        // UserService.create 直接使用本 APP 的 Context 实例化即可，不需要
        // ActivityThread.systemMain()。
        if (hostContext != null) {
            return UserService.create(packageName, apkPath, className, uid, hostContext);
        }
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
        enforceAllowedCaller();
        if (useRootBridge) {
            // 模拟系统 APP 模式（非平台签名，缺少 INJECT_EVENTS 等纯 signature
            // 权限）：把事务透明转发给由 SuperServer APP 通过 su 启动的 root
            // helper 进程（MySuperServerRoot），保证窗口 / 触摸 / 启动应用可用。
            IBinder root = SuperServerRootBridge.getRootBinder();
            if (root == null) {
                SuperServerRootLauncher.ensureStarted(hostContext);
                root = SuperServerRootBridge.awaitRootBinder(12_000L);
            }
            if (root != null) {
                Parcel copy = Parcel.obtain();
                try {
                    copy.appendFrom(data, 0, data.dataSize());
                    copy.setDataPosition(0);
                    return root.transact(code, copy, reply, flags);
                } catch (Throwable throwable) {
                    MyLogUtils.logW("delegate to root helper failed code=" + code
                            + " error=" + throwable);
                } finally {
                    copy.recycle();
                }
            } else {
                MyLogUtils.logW("root helper binder unavailable, fallback local code=" + code);
            }
        }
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
