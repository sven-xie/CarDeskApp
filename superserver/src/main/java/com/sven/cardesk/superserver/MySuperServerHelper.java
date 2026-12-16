package com.sven.cardesk.superserver;

import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;

import com.sven.cardesk.superserver.utils.MyLogUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

public class MySuperServerHelper {
    private static final String TAG = SuperServerConstants.PROCESS_NAME;

    public static void init(String[] args) {
        String packageName = args.length > 0 ? args[0] : "com.sven.cardesk";
        String token = args.length > 1 ? args[1] : SuperServerConstants.BINDER_TOKEN;
        int userId = args.length > 2 ? parseInt(args[2], 0) : 0;
        int appUid = args.length > 3 ? parseInt(args[3], -1) : -1;
        String providerPackage = packageName;
        if (args != null) {
            for (String arg : args) {
                if (arg != null && arg.startsWith("providerPkg=")) {
                    String value = arg.substring("providerPkg=".length());
                    if (!value.isEmpty()) {
                        providerPackage = value;
                    }
                }
            }
        }

        MySuperServerService service = new MySuperServerService(appUid, packageName);

        tryRegisterBinder(service, packageName, providerPackage, token, userId);
        // 参考 CarPhoneExtention adbServer：注册进程监听，APP 进程创建 /
        // 回到前台时再发送 Binder，不再周期性轮询。
        RemoteBinderSender.register(
                service, packageName, providerPackage, token, userId, appUid);
    }


    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (Throwable ignore) {
            return fallback;
        }
    }

    /**
     * 向 APP 导出的 ContentProvider 发送一次 Binder。
     *
     * <p>由 {@link RemoteBinderSender} 在 APP 进程创建 / 回到前台时调用；
     * 这里不再做无限周期轮询。</p>
     */
    static boolean tryRegisterBinder(
            MySuperServerService service,
            String packageName,
            String token,
            int userId
    ) {
        return tryRegisterBinder(service, packageName, packageName, token, userId);
    }

    static boolean tryRegisterBinder(
            MySuperServerService service,
            String packageName,
            String providerPackage,
            String token,
            int userId
    ) {
        String authority = providerPackage + SuperServerConstants.PROVIDER_SUFFIX;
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
                    activityManager, authority, userId, null, authority);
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
            MyLogUtils.logD("tryRegisterBinder error: " + throwable);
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
            MyLogUtils.logE("getActivityManager error", throwable);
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
            MyLogUtils.logW("readProvider error: " + throwable);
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
                MyLogUtils.logW("callProvider candidate=" + candidate + " error: " + throwable);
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
            MyLogUtils.logW("buildAttributionSource error: " + throwable);
            return null;
        }
    }

    public static void allowAllHiddenApis() {
        try {
            Class<?> vmRuntimeClass = Class.forName("dalvik.system.VMRuntime");
            Object runtime = vmRuntimeClass.getMethod("getRuntime").invoke(null);
            vmRuntimeClass.getMethod("setHiddenApiExemptions", String[].class)
                    .invoke(runtime, (Object) new String[]{"L"});
            MyLogUtils.logI("hidden API exemptions applied");
        } catch (Throwable throwable) {
            MyLogUtils.logW("allowAllHiddenApis error: " + throwable);
        }
    }
}
