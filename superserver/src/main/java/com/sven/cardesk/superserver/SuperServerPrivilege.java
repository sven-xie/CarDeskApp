package com.sven.cardesk.superserver;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

/**
 * 独立 SuperServer APP 的特权身份检测。
 *
 * <p>量产环境由厂商平台签名，SuperServer APP 直接持有 INJECT_EVENTS 等
 * signature 权限，本地 UserService 即可完成全部特权操作。</p>
 *
 * <p>root 设备模拟环境（Magisk 预置到 /system/priv-app，但只有业务 APP 签名，
 * 没有 ROM 平台私钥）只能获得 signature|privileged 权限，拿不到纯 signature
 * 的 INJECT_EVENTS / INTERNAL_SYSTEM_WINDOW / MANAGE_ACTIVITY_TASKS 等权限。
 * 这时通过 su 启动 root helper（app_process）承载 UserService，保证车小伴
 * 窗口 / 触摸 / 启动 App 等功能可用。</p>
 */
public final class SuperServerPrivilege {

    public static final String PERMISSION_INJECT_EVENTS = "android.permission.INJECT_EVENTS";

    private SuperServerPrivilege() {
    }

    public static boolean isPlatformSigned(Context context) {
        if (context == null) {
            return false;
        }
        try {
            return context.getPackageManager().checkSignatures(
                    context.getPackageName(), "android") == PackageManager.SIGNATURE_MATCH;
        } catch (Throwable ignore) {
            return false;
        }
    }

    public static boolean isSystemApp(Context context) {
        if (context == null || context.getApplicationInfo() == null) {
            return false;
        }
        int flags = context.getApplicationInfo().flags;
        return (flags & (ApplicationInfo.FLAG_SYSTEM
                | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
    }

    public static boolean hasInjectEvents(Context context) {
        if (context == null) {
            return false;
        }
        try {
            return context.checkSelfPermission(PERMISSION_INJECT_EVENTS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignore) {
            return false;
        }
    }

    /** 模拟系统 APP（非平台签名系统应用）且缺少核心 signature 权限时需要 root helper。 */
    public static boolean needsRootBridge(Context context) {
        return context != null
                && isSystemApp(context)
                && !isPlatformSigned(context)
                && !hasInjectEvents(context);
    }
}
