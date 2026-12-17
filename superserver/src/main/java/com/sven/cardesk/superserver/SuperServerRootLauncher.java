package com.sven.cardesk.superserver;

import android.content.Context;

import com.sven.cardesk.superserver.utils.MyLogUtils;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * 模拟系统 APP 模式下，由 SuperServer APP 通过 Magisk su 启动 root helper
 * （app_process 运行 MySuperServer），让纯 signature 权限受限的能力回退到
 * root 身份执行。此时 Magisk 超级用户列表会出现 SuperServer 的授权记录。
 *
 * <p>量产平台签名环境不会走这里（SuperServerPrivilege.needsRootBridge=false）。</p>
 */
public final class SuperServerRootLauncher {

    private static final String TAG = "SuperServerRootLauncher";
    private static final Object LOCK = new Object();
    private static volatile boolean sLaunching = false;
    private static volatile Process sProcess;

    private SuperServerRootLauncher() {
    }

    public static boolean ensureStarted(Context context) {
        if (context == null || !SuperServerPrivilege.needsRootBridge(context)) {
            return false;
        }
        if (SuperServerRootBridge.getRootBinder() != null) {
            return true;
        }
        synchronized (LOCK) {
            if (SuperServerRootBridge.getRootBinder() != null) {
                return true;
            }
            if (sLaunching || (sProcess != null && sProcess.isAlive())) {
                return false;
            }
            sLaunching = true;
            try {
                Context app = context.getApplicationContext();
                if (app == null) {
                    app = context;
                }
                String apkPath = app.getPackageCodePath();
                String logDir = "";
                try {
                    java.io.File dir = new java.io.File(
                            com.sven.cardesk.superserver.utils.MyLogUtils.SHARED_LOG_DIR);
                    dir.mkdirs();
                    logDir = dir.getAbsolutePath();
                } catch (Throwable ignore) {
                    // ignore
                }
                StringBuilder cmd = new StringBuilder();
                cmd.append("CLASSPATH='").append(apkPath).append("' ");
                cmd.append("/system/bin/app_process /system/bin --nice-name=MySuperServerRoot ");
                cmd.append(SuperServerConstants.SERVER_CLASS).append(' ');
                cmd.append(SuperServerConstants.DEFAULT_CLIENT_PACKAGE).append(' ');
                cmd.append(SuperServerConstants.BINDER_TOKEN).append(' ');
                cmd.append("0 0 ");
                cmd.append("providerPkg=").append(SuperServerConstants.SUPERSERVER_PACKAGE).append(' ');
                if (!logDir.isEmpty()) {
                    cmd.append("logDir=").append(logDir);
                }
                Process process = null;
                Throwable lastError = null;
                for (String su : new String[]{"su", "/system/bin/su", "/product/bin/su",
                        "/debug_ramdisk/su"}) {
                    try {
                        process = new ProcessBuilder(su, "-c", cmd.toString())
                                .redirectErrorStream(true)
                                .start();
                        break;
                    } catch (Throwable throwable) {
                        lastError = throwable;
                    }
                }
                if (process == null) {
                    MyLogUtils.logW(TAG + " start root helper failed: " + lastError);
                    return false;
                }
                sProcess = process;
                final Process started = process;
                MyLogUtils.logI(TAG + " root helper su process started, waiting authorization; cmd="
                        + cmd);
                Thread outputThread = new Thread(() -> {
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(started.getInputStream()))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            MyLogUtils.logI(TAG + " helper: " + line);
                        }
                    } catch (Throwable ignore) {
                        // ignore
                    }
                }, "SuperServerRootHelperOutput");
                outputThread.setDaemon(true);
                outputThread.start();
                Thread exitWatcher = new Thread(() -> {
                    try {
                        int code = started.waitFor();
                        MyLogUtils.logW(TAG + " root helper process exited code=" + code);
                    } catch (Throwable ignore) {
                        // ignore
                    } finally {
                        synchronized (LOCK) {
                            if (sProcess == started) {
                                sProcess = null;
                                sLaunching = false;
                            }
                        }
                    }
                }, "SuperServerRootHelperExit");
                exitWatcher.setDaemon(true);
                exitWatcher.start();
                return true;
            } catch (Throwable throwable) {
                MyLogUtils.logW(TAG + " ensureStarted error: " + throwable);
                sLaunching = false;
                return false;
            }
        }
    }
}
