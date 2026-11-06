package com.sven.cardesk.superserver;

import android.os.IBinder;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * 系统服务 Binder 获取工具。
 *
 * <p>应用进程通过隐藏 API {@code android.os.ServiceManager#getService(String)}
 * 拿到系统服务 Binder，再交给 {@link ShizukuBinderWrapper} 转发，最终由
 * MySuperServer 以 shell/root 身份执行具体事务。</p>
 *
 * <p>隐藏 API 豁免由 {@code com.sven.cardesk.core.system.HiddenApiAccess#allow()}
 * 在 AppInitializer 中统一申请。</p>
 */
public final class SystemServiceHelper {

    private static final String TAG = SuperServerConstants.PROCESS_NAME;

    private SystemServiceHelper() {
    }

    /** 通过隐藏 API 获取系统服务原始 Binder。 */
    public static IBinder getSystemService(String name) {
        try {
            Class<?> serviceManagerClass = Class.forName("android.os.ServiceManager");
            Method getService = serviceManagerClass.getDeclaredMethod("getService", String.class);
            getService.setAccessible(true);
            return (IBinder) getService.invoke(null, name);
        } catch (Throwable throwable) {
            Log.w(TAG, "getSystemService name=" + name + " error: " + throwable);
            return null;
        }
    }

    /**
     * 获取经过 MySuperServer 转发的系统服务接口。
     *
     * @param serviceName 系统服务名，例如 activity / package / display / input / window
     * @param stubClass   AIDL Stub 类名，例如 android.app.IActivityManager$Stub
     */
    public static Object getSystemServiceInterface(String serviceName, String stubClass) {
        IBinder binder = getSystemService(serviceName);
        if (binder == null) {
            return null;
        }
        Object interfaceObject = asInterface(stubClass, new ShizukuBinderWrapper(binder));
        if (interfaceObject == null) {
            Log.w(TAG, "getSystemServiceInterface failed, service=" + serviceName
                    + " stub=" + stubClass);
        }
        return interfaceObject;
    }

    /** 通过反射调用 AIDL Stub#asInterface。 */
    public static Object asInterface(String stubClass, IBinder binder) {
        try {
            Class<?> stub = Class.forName(stubClass);
            Method asInterface = stub.getMethod("asInterface", IBinder.class);
            return asInterface.invoke(null, binder);
        } catch (Throwable throwable) {
            Log.w(TAG, "asInterface stub=" + stubClass + " error: " + throwable);
            return null;
        }
    }
}
