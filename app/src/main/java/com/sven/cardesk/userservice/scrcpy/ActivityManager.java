package com.sven.cardesk.userservice.scrcpy;

import android.annotation.SuppressLint;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;

import com.sven.cardesk.userservice.UserMyLogUtils;

import java.lang.reflect.Method;

@SuppressLint("PrivateApi,DiscouragedPrivateApi")
public final class ActivityManager {

    private static ActivityManager activityManager;
    private final IInterface manager;
    private Method getContentProviderExternalMethod;
    private Method removeContentProviderExternalMethod;
    private Method startActivityAsUserMethod;
    private Method forceStopPackageMethod;
    private Method removeTaskMethod;
    private Method getTaskMethod;


    public static ActivityManager getInstance() {
        if (activityManager == null) {
            activityManager = ActivityManager.create();
        }
        return activityManager;
    }

    private static ActivityManager create() {
        try {
            // On old Android versions, the ActivityManager is not exposed via AIDL,
            // so use ActivityManagerNative.getDefault()
            Class<?> cls = Class.forName("android.app.ActivityManagerNative");
            Method getDefaultMethod = cls.getDeclaredMethod("getDefault");
            IInterface am = (IInterface) getDefaultMethod.invoke(null);
            return new ActivityManager(am);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private ActivityManager(IInterface manager) {
        this.manager = manager;
    }

    private Method getRemoveContentProviderExternalMethod() throws NoSuchMethodException {
        if (removeContentProviderExternalMethod == null) {
            removeContentProviderExternalMethod = manager.getClass().getMethod("removeContentProviderExternal", String.class, IBinder.class);
        }
        return removeContentProviderExternalMethod;
    }

    private Method getStartActivityAsUserMethod() throws NoSuchMethodException, ClassNotFoundException {
        if (startActivityAsUserMethod == null) {
            Class<?> iApplicationThreadClass = Class.forName("android.app.IApplicationThread");
            Class<?> profilerInfo = Class.forName("android.app.ProfilerInfo");
            startActivityAsUserMethod = manager.getClass()
                    .getMethod("startActivityAsUser", iApplicationThreadClass, String.class, Intent.class, String.class, IBinder.class, String.class,
                            int.class, int.class, profilerInfo, Bundle.class, int.class);
        }
        return startActivityAsUserMethod;
    }

    public int startActivity(Intent intent) {
        return startActivity(intent, null);
    }

    @SuppressWarnings("ConstantConditions")
    public int startActivity(Intent intent, Bundle options) {
        return startActivity(intent, options, FakeContext.PACKAGE_NAME, -2);
    }

    public int startActivity(Intent intent, Bundle options, String callingPackage, int userId) {
        try {
            Method method = getStartActivityAsUserMethod();
            return (int) method.invoke(
                    /* this */ manager,
                    /* caller */ null,
                    /* callingPackage */ callingPackage,
                    /* intent */ intent,
                    /* resolvedType */ null,
                    /* resultTo */ null,
                    /* resultWho */ null,
                    /* requestCode */ 0,
                    /* startFlags */ 0,
                    /* profilerInfo */ null,
                    /* bOptions */ options,
                    /* userId */ userId);
        } catch (Throwable e) {
            UserMyLogUtils.logI("Could not invoke method", e);
            // START_SUCCESS 是 0；异常必须用负数表示失败，不能和成功混淆。
            return -1;
        }
    }

    private Method getForceStopPackageMethod() throws NoSuchMethodException {
        if (forceStopPackageMethod == null) {
            forceStopPackageMethod = manager.getClass().getMethod("forceStopPackage", String.class, int.class);
        }
        return forceStopPackageMethod;
    }

    public void forceStopPackage(String packageName) {
        try {
            Method method = getForceStopPackageMethod();
            method.invoke(manager, packageName, /* userId */ /* UserHandle.USER_CURRENT */ -2);
        } catch (Throwable e) {
            UserMyLogUtils.logI("Could not invoke method", e);
        }
    }


    private Method getRemoveTaskMethod() throws NoSuchMethodException {
        if (removeTaskMethod == null) {
            removeTaskMethod = manager.getClass().getMethod("removeTask", int.class);
        }
        return removeTaskMethod;
    }

    public boolean removeTask(int taskId) {
        try {
            UserMyLogUtils.logI("ActivityManager removeTask taskId=" + taskId);
            Method method = getRemoveTaskMethod();
            Boolean aBoolean = (Boolean) method.invoke(manager, taskId);
            UserMyLogUtils.logI("ActivityManager removeTask aBoolean=" + aBoolean);
            return aBoolean;
        } catch (Throwable e) {
            UserMyLogUtils.logI("ActivityManager removeTask error=", e);
        }
        return false;
    }


    private Method getTasksMethod() throws NoSuchMethodException {
        if (getTaskMethod == null) {
            getTaskMethod = manager.getClass().getMethod("getTasks", int.class);
        }
        return getTaskMethod;
    }


    /**
     * 在指定 display 上启动应用。
     *
     * @return ActivityManager START_* 结果（>= 0 表示成功）；-1 表示无法构造
     *         Intent 或调用异常。调用方必须据此判断是否真的启动成功，
     *         不能把“方法没抛异常”当成成功。
     */
    public static int startApp(Context context, String packageName, int displayId, boolean forceStop) {
        PackageManager pm = context.getPackageManager();

        Intent launchIntent = getLaunchIntent(pm, packageName);
        if (launchIntent == null) {
            UserMyLogUtils.logI("Cannot create launch intent for app " + packageName);
            return -1;
        }

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        Bundle options = null;
        ActivityOptions launchOptions = ActivityOptions.makeBasic();
        launchOptions.setLaunchDisplayId(displayId);
        options = launchOptions.toBundle();

        ActivityManager am = ActivityManager.getInstance();
        if (forceStop) {
            am.forceStopPackage(packageName);
        }
        String callerPackage = context != null ? context.getPackageName() : FakeContext.PACKAGE_NAME;
        int userId = android.os.Process.myUid() / 100000;
        int result = am.startActivity(launchIntent, options, callerPackage, userId);
        if (result < 0) {
            result = am.startActivity(launchIntent, options);
        }
        return result;
    }

    public static Intent getLaunchIntent(PackageManager pm, String packageName) {
        Intent launchIntent = pm.getLaunchIntentForPackage(packageName);
        if (launchIntent != null) {
            return launchIntent;
        }

        return pm.getLeanbackLaunchIntentForPackage(packageName);
    }
}
