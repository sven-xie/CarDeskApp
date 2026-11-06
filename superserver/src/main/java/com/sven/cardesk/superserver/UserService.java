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

        Context packageContext = null;
        try {
            Object activityThread = getActivityThread();
            Context systemContext = getSystemContext(activityThread);
            UserHandle userHandle = UserHandle.getUserHandleForUid(uid);
            packageContext = createPackageContextAsUser(systemContext, packageName, userHandle);

            // 用 APP 的 classloader 加载 UserService，但把 shell 包上下文传给构造函数。
            // DisplayManager 等系统服务会校验 packageName 是否属于调用 uid；
            // UserService 进程是 shell(2000)，因此必须使用 com.android.shell 包上下文。
            Context serviceContext = packageContext;
            try {
                serviceContext = createPackageContextAsUser(
                        systemContext, SHELL_PACKAGE, userHandle);
            } catch (Throwable throwable) {
                MyLogUtils.logW("create shell package context failed", throwable);
            }

            Class<?> serviceClass = Class.forName(
                    className, true, packageContext.getClassLoader());
            IBinder binder = instantiate(serviceClass, serviceContext);
            MyLogUtils.logI("UserService.create success via package context: " + binder);
            return binder;
        } catch (Throwable throwable) {
            MyLogUtils.logW("UserService.create package context path failed", throwable);
        }

        // 兜底：直接用 APP APK 构造 PathClassLoader。
        try {
            ClassLoader parent = UserService.class.getClassLoader();
            PathClassLoader classLoader = new PathClassLoader(apkPath, parent);
            Class<?> serviceClass = Class.forName(className, true, classLoader);
            IBinder binder = instantiate(serviceClass, packageContext);
            MyLogUtils.logI("UserService.create success via PathClassLoader: " + binder);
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
