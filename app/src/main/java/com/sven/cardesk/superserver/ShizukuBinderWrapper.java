package com.sven.cardesk.superserver;

import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.FileDescriptor;

/**
 * 把一个普通系统服务 Binder 包装成“经 MySuperServer 转发”的 Binder。
 *
 * <p>调用链：</p>
 * <pre>
 * Stub.Proxy.transact()
 *   -> ShizukuBinderWrapper.transact()
 *   -> MySuperServer binder.transact(TRANSACT_PROXY)
 *   -> MySuperServerService.onTransact()
 *   -> targetBinder.transact()   // 以 MySuperServer 的 uid（root/shell）执行
 * </pre>
 *
 * <p>典型用法：</p>
 * <pre>
 * IBinder binder = SystemServiceHelper.getSystemService("package");
 * Object pm = SystemServiceHelper.getSystemServiceInterface(
 *         "package", "android.content.pm.IPackageManager$Stub");
 * // 或手动：IPackageManager.Stub.asInterface(new ShizukuBinderWrapper(binder))
 * </pre>
 */
public final class ShizukuBinderWrapper implements IBinder {

    private final IBinder original;

    public ShizukuBinderWrapper(@NonNull IBinder original) {
        this.original = original;
    }

    @Override
    public boolean transact(int code, @NonNull Parcel data, @Nullable Parcel reply, int flags)
            throws RemoteException {
        IBinder remote = MySuperServerClient.INSTANCE.getRemoteBinder();
        if (remote == null) {
            throw new RemoteException("MySuperServer is not connected");
        }

        Parcel newData = Parcel.obtain();
        try {
            newData.writeInterfaceToken(IMySuperServer.Stub.DESCRIPTOR);
            newData.writeStrongBinder(original);
            newData.writeInt(code);
            newData.writeInt(flags);
            newData.appendFrom(data, 0, data.dataSize());
            remote.transact(SuperServerConstants.TRANSACT_PROXY, newData, reply, flags);
        } finally {
            newData.recycle();
        }
        return true;
    }

    @Nullable
    @Override
    public String getInterfaceDescriptor() throws RemoteException {
        return original.getInterfaceDescriptor();
    }

    @Override
    public boolean pingBinder() {
        return original.pingBinder();
    }

    @Override
    public boolean isBinderAlive() {
        return original.isBinderAlive();
    }

    @Nullable
    @Override
    public IInterface queryLocalInterface(@NonNull String descriptor) {
        // 必须返回 null，让 AIDL 生成的 Stub.asInterface() 创建 Proxy，
        // 否则会误把本地接口当成同进程对象直接调用。
        return null;
    }

    @Override
    public void dump(@NonNull FileDescriptor fd, @Nullable String[] args) throws RemoteException {
        original.dump(fd, args);
    }

    @Override
    public void dumpAsync(@NonNull FileDescriptor fd, @Nullable String[] args)
            throws RemoteException {
        original.dumpAsync(fd, args);
    }

    @Override
    public void linkToDeath(@NonNull DeathRecipient recipient, int flags)
            throws RemoteException {
        original.linkToDeath(recipient, flags);
    }

    @Override
    public boolean unlinkToDeath(@NonNull DeathRecipient recipient, int flags) {
        return original.unlinkToDeath(recipient, flags);
    }
}
