package com.sven.cardesk.superserver;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Process;

import java.io.File;

/**
 * 独立 SuperServer APP 的访问控制。
 *
 * <p>业务 APP 与 SuperServer APP 使用不同签名（SuperServer 用厂商系统签名），
 * 因此不能使用 signature 级权限做访问控制。这里在每次绑定 / Binder 事务时
 * 按调用方 UID 解析其包名，只允许白名单内的业务 APP 调用；同时校验
 * createUserService 传入的 APK 路径必须属于对应包。</p>
 */
public final class SuperServerAccessControl {

    /** 允许调用 SuperServer 的业务 APP 包名白名单。 */
    private static final String[] ALLOWED_PACKAGES = {
            SuperServerConstants.DEFAULT_CLIENT_PACKAGE
    };

    private SuperServerAccessControl() {
    }

    public static boolean isAllowedPackage(String packageName) {
        if (packageName == null) {
            return false;
        }
        for (String allowed : ALLOWED_PACKAGES) {
            if (allowed.equals(packageName)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isAllowedCaller(Context context, int uid) {
        if (context == null) {
            return false;
        }
        if (uid == Process.myUid()) {
            return true;
        }
        try {
            PackageManager pm = context.getPackageManager();
            String[] packages = pm.getPackagesForUid(uid);
            if (packages == null) {
                return false;
            }
            for (String pkg : packages) {
                if (isAllowedPackage(pkg)) {
                    return true;
                }
            }
        } catch (Throwable ignore) {
            // ignore
        }
        return false;
    }

    /** 校验 caller 拥有 packageName，且 apkPath 确实是该包当前的 base APK。 */
    public static boolean isAllowedUserServiceRequest(
            Context context,
            int callerUid,
            String packageName,
            String apkPath
    ) {
        if (context == null || !isAllowedPackage(packageName)) {
            return false;
        }
        if (callerUid != Process.myUid() && !isAllowedCaller(context, callerUid)) {
            return false;
        }
        try {
            PackageManager pm = context.getPackageManager();
            String[] packages = pm.getPackagesForUid(callerUid);
            if (callerUid != Process.myUid() && packages != null) {
                boolean ownsPackage = false;
                for (String pkg : packages) {
                    if (packageName.equals(pkg)) {
                        ownsPackage = true;
                        break;
                    }
                }
                if (!ownsPackage) {
                    return false;
                }
            }
            PackageInfo info = pm.getPackageInfo(packageName, 0);
            String expectedPath = info.applicationInfo != null
                    ? info.applicationInfo.sourceDir : null;
            if (expectedPath == null || apkPath == null) {
                return false;
            }
            return canonical(expectedPath).equals(canonical(apkPath));
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static String canonical(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (Throwable ignore) {
            return path;
        }
    }
}
