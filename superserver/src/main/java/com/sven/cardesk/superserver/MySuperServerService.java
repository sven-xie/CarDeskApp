package com.sven.cardesk.superserver;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * MySuperServer 的 Binder 实现，运行在 app_process 进程中（通常为 root/shell）。
 *
 * <p>普通 AIDL 方法用于进程存活检测与 shell 执行；事务码
 * {@link SuperServerConstants#TRANSACT_PROXY} 用于把应用进程的 Binder 调用
 * 原样转发给目标系统服务，从而实现 Shizuku 风格的 Binder 代理。</p>
 */
public final class MySuperServerService extends IMySuperServer.Stub {

    private static final String TAG = SuperServerConstants.PROCESS_NAME;

    private volatile IBinder appBinder;

    @Override
    public boolean attach(IBinder appBinder) {
        this.appBinder = appBinder;
        Log.i(TAG, "attach appBinder=" + appBinder);
        return true;
    }

    @Override
    public void keepAlive(int ping) {
        // 仅用于确认服务端仍然存活，无需额外处理。
    }

    @Override
    public String execShell(String command) {
        Log.i(TAG, "execShell uid=" + android.os.Process.myUid() + " command=" + command);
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
            Log.i(TAG, "execShell resultCode=" + code + " output=" + result);
            if (code != 0) {
                return "failed:" + (result.isEmpty() ? ("exit " + code) : result);
            }
            return result.isEmpty() ? "success" : result;
        } catch (Throwable throwable) {
            Log.e(TAG, "execShell error", throwable);
            return "failed:" + throwable;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    @Override
    public void destroy() {
        Log.i(TAG, "destroy called, exiting MySuperServer");
        MySuperServer.requestQuit();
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
            Log.w(TAG, "proxy transact ignored: target binder is null");
            return true;
        }

        Parcel targetData = Parcel.obtain();
        try {
            targetData.appendFrom(data, data.dataPosition(), data.dataAvail());
            long identity = Binder.clearCallingIdentity();
            try {
                targetBinder.transact(targetCode, targetData, reply, targetFlags);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
            return true;
        } catch (Throwable throwable) {
            Log.e(TAG, "proxy transact error, targetCode=" + targetCode, throwable);
            throw new RemoteException("MySuperServer proxy transact failed: " + throwable);
        } finally {
            targetData.recycle();
        }
    }

    /** 返回应用进程注册的 binder，便于服务端主动回调（暂时只用于存活检测）。 */
    public IBinder getAppBinder() {
        return appBinder;
    }
}
