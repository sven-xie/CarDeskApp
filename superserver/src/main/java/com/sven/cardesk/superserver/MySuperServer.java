package com.sven.cardesk.superserver;

import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * MySuperServer 的 app_process 入口，运行在独立进程中（uid 通常为 shell/root）。
 *
 * <p>由 APP 通过 127.0.0.1:5555 的 ADB 执行：</p>
 * <pre>
 * CLASSPATH=/data/local/tmp/my_super_server_x.jar /system/bin/app_process /system/bin \
 *     --nice-name=MySuperServer com.sven.cardesk.superserver.MySuperServer \
 *     com.sven.cardesk &lt;token&gt; &lt;userId&gt;
 * </pre>
 *
 * <p>启动后会创建 {@link MySuperServerService}，并周期性通过应用导出的
 * ContentProvider 把 Binder 交给 APP。周期性注册的目的：APP 进程重启后，
 * 已存在的服务进程无需重启也能重新把 Binder 交给新的 APP 进程。</p>
 */
public final class MySuperServer {

    private static final String TAG = SuperServerConstants.PROCESS_NAME;
    private static final long REGISTER_INTERVAL_MS = 5_000L;

    private static volatile MySuperServerService sService;

    /** 主线程 Handler；UserService.create 需要已 prepare Looper 的线程。 */
    public static Handler mainHandler;

    private MySuperServer() {
    }

    public static void main(String[] args) {
        Thread.setDefaultUncaughtExceptionHandler(
                (thread, throwable) -> Log.e(TAG, "Uncaught on " + thread, throwable));
        Log.i(TAG, "MySuperServer main start uid=" + Process.myUid()
                + " pid=" + Process.myPid());
        try {
            // app_process 默认没有 Application 初始化，必须自行申请隐藏 API 豁免。
            allowAllHiddenApis();
            prepareLooper();
            mainHandler = new Handler(Looper.getMainLooper());

            String packageName = args.length > 0 ? args[0] : "com.sven.cardesk";
            String token = args.length > 1 ? args[1] : SuperServerConstants.BINDER_TOKEN;
            int userId = args.length > 2 ? parseInt(args[2], 0) : 0;
            int appUid = args.length > 3 ? parseInt(args[3], -1) : -1;

            MySuperServerService service = new MySuperServerService(appUid, packageName);
            sService = service;

            Thread registerThread = new Thread(
                    () -> registerBinderForever(service, packageName, token, userId),
                    "MySuperServerRegister");
            registerThread.setDaemon(true);
            registerThread.start();

            Looper.loop();
        } catch (Throwable throwable) {
            Log.e(TAG, "MySuperServer main error", throwable);
            System.exit(1);
        }
    }

    public static void requestQuit() {
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null) {
                mainLooper.quitSafely();
            }
        } catch (Throwable ignore) {
            // ignore
        }
        System.exit(0);
    }

    private static void prepareLooper() {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        } else if (Looper.myLooper() == null) {
            Looper.prepare();
        }
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (Throwable ignore) {
            return fallback;
        }
    }

    /**
     * 周期性把 Binder 注册到 APP。注册成功后也继续周期注册，
     * 这样 APP 进程被杀掉重建后，新的 APP 进程能重新拿到同一个 Binder。
     */
    private static void registerBinderForever(
            MySuperServerService service,
            String packageName,
            String token,
            int userId
    ) {
        boolean registered = false;
        while (true) {
            boolean success = tryRegisterBinder(service, packageName, token, userId);
            if (success != registered || !success) {
                Log.i(TAG, "register binder to app success=" + success);
                registered = success;
            }
            SystemClock.sleep(REGISTER_INTERVAL_MS);
        }
    }

    private static boolean tryRegisterBinder(
            MySuperServerService service,
            String packageName,
            String token,
            int userId
    ) {
        String authority = packageName + SuperServerConstants.PROVIDER_SUFFIX;
        IBinder providerToken = null;
        Object provider = null;
        try {
            Object activityManager = getActivityManager();
            if (activityManager == null) {
                return false;
            }

            Method getProvider = activityManager.getClass().getMethod(
                    "getContentProviderExternal",
                    String.class,
                    int.class,
                    IBinder.class,
                    String.class);
            Object holder = getProvider.invoke(
                    activityManager, authority, userId, providerToken, authority);
            if (holder == null) {
                return false;
            }
            provider = readProvider(holder);
            if (provider == null) {
                return false;
            }

            Bundle extras = new Bundle();
            extras.putBinder(SuperServerConstants.KEY_BINDER, service);
            extras.putString(SuperServerConstants.KEY_TOKEN, token);

            Bundle reply = callProvider(
                    provider,
                    packageName,
                    authority,
                    SuperServerConstants.METHOD_REGISTER_BINDER,
                    null,
                    extras);
            return reply != null
                    && reply.getBoolean(SuperServerConstants.KEY_SUCCESS, false);
        } catch (Throwable throwable) {
            // APP 未启动 / Provider 尚未就绪时属于正常情况，下一个周期继续重试。
            Log.d(TAG, "tryRegisterBinder error: " + throwable);
            return false;
        } finally {
            if (provider != null) {
                try {
                    Object activityManager = getActivityManager();
                    if (activityManager != null) {
                        Method removeProvider = activityManager.getClass().getMethod(
                                "removeContentProviderExternal",
                                String.class,
                                IBinder.class);
                        removeProvider.invoke(activityManager, authority, providerToken);
                    }
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
    }

    private static Object getActivityManager() {
        try {
            Class<?> activityManagerClass = Class.forName("android.app.ActivityManager");
            Method getService = activityManagerClass.getDeclaredMethod("getService");
            getService.setAccessible(true);
            Object service = getService.invoke(null);
            if (service != null) {
                return service;
            }
        } catch (Throwable ignore) {
            // fallback below
        }
        try {
            Class<?> nativeClass = Class.forName("android.app.ActivityManagerNative");
            Method getDefault = nativeClass.getDeclaredMethod("getDefault");
            getDefault.setAccessible(true);
            return getDefault.invoke(null);
        } catch (Throwable throwable) {
            Log.e(TAG, "getActivityManager error", throwable);
            return null;
        }
    }

    private static Object readProvider(Object holder) {
        try {
            Field field = holder.getClass().getField("provider");
            return field.get(holder);
        } catch (Throwable ignore) {
            // Some ROMs use a non-public field; fall back to declared fields.
        }
        try {
            Field field = holder.getClass().getDeclaredField("provider");
            field.setAccessible(true);
            return field.get(holder);
        } catch (Throwable throwable) {
            Log.w(TAG, "readProvider error: " + throwable);
            return null;
        }
    }

    /**
     * 按 Android 版本选择正确的 IContentProvider#call 签名。
     * 旧签名在部分版本上作为 default 方法存在但会抛异常，不能盲目尝试。
     */
    private static Bundle callProvider(
            Object provider,
            String callingPackage,
            String authority,
            String method,
            String arg,
            Bundle extras
    ) throws Exception {
        int sdkInt = Build.VERSION.SDK_INT;
        for (Method candidate : provider.getClass().getMethods()) {
            if (!"call".equals(candidate.getName())) {
                continue;
            }
            Class<?>[] parameterTypes = candidate.getParameterTypes();
            try {
                boolean attributed = parameterTypes.length == 5
                        && "android.content.AttributionSource"
                        .equals(parameterTypes[0].getName());
                boolean legacyAttribution = parameterTypes.length == 6
                        && parameterTypes[0] == String.class
                        && parameterTypes[1] == String.class;
                boolean legacyAuthority = parameterTypes.length == 5
                        && parameterTypes[0] == String.class
                        && parameterTypes[1] == String.class;
                boolean legacySimple = parameterTypes.length == 4
                        && parameterTypes[0] == String.class;

                if (sdkInt >= 31 && attributed) {
                    Object attributionSource = buildAttributionSource(callingPackage);
                    if (attributionSource != null) {
                        return (Bundle) candidate.invoke(
                                provider, attributionSource, authority, method, arg, extras);
                    }
                } else if (sdkInt == 30 && legacyAttribution) {
                    // Android 11: call(callingPkg, attributionTag, authority, method, arg, extras)
                    return (Bundle) candidate.invoke(
                            provider, callingPackage, null, authority, method, arg, extras);
                } else if (sdkInt == 29 && legacyAuthority) {
                    // Android 10: call(callingPkg, authority, method, arg, extras)
                    return (Bundle) candidate.invoke(
                            provider, callingPackage, authority, method, arg, extras);
                } else if (sdkInt < 29 && legacySimple) {
                    // Android 9: call(callingPkg, method, arg, extras)
                    return (Bundle) candidate.invoke(
                            provider, callingPackage, method, arg, extras);
                }
            } catch (Throwable throwable) {
                Log.w(TAG, "callProvider candidate=" + candidate + " error: " + throwable);
            }
        }
        throw new IllegalStateException("no compatible IContentProvider#call method, sdk=" + sdkInt);
    }

    private static Object buildAttributionSource(String callingPackage) {
        try {
            Class<?> builderClass = Class.forName("android.content.AttributionSource$Builder");
            Object builder = builderClass.getConstructor(int.class)
                    .newInstance(Process.myUid());
            builderClass.getMethod("setPackageName", String.class)
                    .invoke(builder, callingPackage);
            return builderClass.getMethod("build").invoke(builder);
        } catch (Throwable throwable) {
            Log.w(TAG, "buildAttributionSource error: " + throwable);
            return null;
        }
    }

    private static void allowAllHiddenApis() {
        try {
            Class<?> vmRuntimeClass = Class.forName("dalvik.system.VMRuntime");
            Object runtime = vmRuntimeClass.getMethod("getRuntime").invoke(null);
            vmRuntimeClass.getMethod("setHiddenApiExemptions", String[].class)
                    .invoke(runtime, (Object) new String[]{"L"});
            Log.i(TAG, "hidden API exemptions applied");
        } catch (Throwable throwable) {
            Log.w(TAG, "allowAllHiddenApis error: " + throwable);
        }
    }
}
