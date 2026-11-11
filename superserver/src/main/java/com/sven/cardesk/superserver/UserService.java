package com.sven.cardesk.superserver;

import android.content.Context;
import android.os.IBinder;
import android.os.UserHandle;
import com.sven.cardesk.superserver.utils.MyLogUtils;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

import dalvik.system.PathClassLoader;

/**
 * 参考 Shizuku 的 {@code rikka.shizuku.server.UserService}。
 *
 * <p>在 MySuperServer 的 app_process 进程中，从 APP APK 创建包上下文并加载
 * APP 里定义的 UserService 实现类，实例化后把它的 Binder 返回给 APP。</p>
 *
 * <p>UserService 代码运行在 MySuperServer 进程中，因此天然具有 shell/root 身份；
 * APP 通过 Binder 调用 UserService 即可执行特权系统 API。</p>
 */
public final class UserService {

    private static final String TAG = SuperServerConstants.PROCESS_NAME;
    private static final String SHELL_PACKAGE = "com.android.shell";

    private static volatile Object sActivityThread;
    private static volatile Context sSystemContext;

    private UserService() {
    }

    /**
     * @param packageName APP 包名
     * @param apkPath     APP APK 路径；包上下文创建失败时用 PathClassLoader 兜底
     * @param className   APP 中 UserService 实现类名
     * @param uid         调用方 UID，用于创建对应 user 的包上下文
     */
    public static IBinder create(String packageName, String apkPath, String className, int uid) {
        MyLogUtils.logI("UserService.create package=" + packageName
                + " class=" + className + " uid=" + uid);

        Context shellContext = null;
        Context systemContext = null;
        UserHandle userHandle = UserHandle.getUserHandleForUid(uid);
        try {
            Object activityThread = getActivityThread();
            systemContext = getSystemContext(activityThread);
            // DisplayManager 等系统服务会校验 packageName 是否属于调用 uid；
            // UserService 进程是 shell(2000)，因此必须使用 com.android.shell 包上下文。
            try {
                shellContext = createPackageContextAsUser(
                        systemContext, SHELL_PACKAGE, userHandle);
            } catch (Throwable throwable) {
                MyLogUtils.logW("create shell package context failed", throwable);
            }
        } catch (Throwable throwable) {
            MyLogUtils.logW("UserService.create system context failed", throwable);
        }

        // 1) 优先用 APP 当前 APK 路径新建 PathClassLoader。
        //    MySuperServer 是常驻进程：APP 升级后，包上下文里可能仍缓存着
        //    旧 APK 的 ClassLoader，继续 Class.forName 会加载旧版 UserService
        //    （例如旧 AIDL 返回 void、旧注入逻辑），表现为 APP 侧调用结果异常。
        //    每次 create 新建 ClassLoader 可以保证拿到当前 APK 里的实现。
        try {
            ClassLoader parent = UserService.class.getClassLoader();
            PathClassLoader classLoader = new PathClassLoader(apkPath, parent);
            Class<?> serviceClass = Class.forName(className, true, classLoader);
            IBinder binder = instantiate(serviceClass, shellContext);
            MyLogUtils.logI("UserService.create success via fresh PathClassLoader: " + binder);
            return binder;
        } catch (Throwable throwable) {
            MyLogUtils.logW("UserService.create via fresh PathClassLoader failed", throwable);
        }

        // 2) 兜底：使用 APP 包上下文的 ClassLoader。
        Context packageContext = null;
        try {
            packageContext = createPackageContextAsUser(systemContext, packageName, userHandle);
            Class<?> serviceClass = Class.forName(
                    className, true, packageContext.getClassLoader());
            Context serviceContext = shellContext != null ? shellContext : packageContext;
            IBinder binder = instantiate(serviceClass, serviceContext);
            MyLogUtils.logI("UserService.create success via package context: " + binder);
            return binder;
        } catch (Throwable throwable) {
            MyLogUtils.logE("UserService.create failed: " + className, throwable);
            return null;
        }
    }

    private static IBinder instantiate(Class<?> serviceClass, Context context) throws Exception {
        if (context != null) {
            try {
                Constructor<?> constructor = serviceClass.getConstructor(Context.class);
                return (IBinder) constructor.newInstance(context);
            } catch (NoSuchMethodException ignored) {
                // Fall through to no-arg constructor.
            }
        }
        return (IBinder) serviceClass.getDeclaredConstructor().newInstance();
    }

    private static Object getActivityThread() throws Exception {
        Object activityThread = sActivityThread;
        if (activityThread != null) {
            return activityThread;
        }
        Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
        Method systemMain = activityThreadClass.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        activityThread = systemMain.invoke(null);
        sActivityThread = activityThread;
        return activityThread;
    }

    private static Context getSystemContext(Object activityThread) throws Exception {
        Context context = sSystemContext;
        if (context != null) {
            return context;
        }
        Method getSystemContext = activityThread.getClass().getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        context = (Context) getSystemContext.invoke(activityThread);
        sSystemContext = context;
        return context;
    }

    private static Context createPackageContextAsUser(
            Context systemContext,
            String packageName,
            UserHandle userHandle
    ) throws Exception {
        int flags = Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY;
        Method method = null;
        try {
            method = Context.class.getDeclaredMethod(
                    "createPackageContextAsUser",
                    String.class,
                    int.class,
                    UserHandle.class);
        } catch (NoSuchMethodException ignored) {
            // Some versions only expose it on ContextImpl.
        }
        if (method == null) {
            method = systemContext.getClass().getDeclaredMethod(
                    "createPackageContextAsUser",
                    String.class,
                    int.class,
                    UserHandle.class);
        }
        method.setAccessible(true);
        return (Context) method.invoke(systemContext, packageName, flags, userHandle);
    }
}
