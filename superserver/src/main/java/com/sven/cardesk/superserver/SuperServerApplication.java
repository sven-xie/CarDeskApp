package com.sven.cardesk.superserver;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Process;

import com.sven.cardesk.superserver.utils.MyLogUtils;

import java.io.File;

/**
 * 独立 SuperServer APP 进程入口。
 *
 * <p>与 app_process（root/Magisk 模式）不同，这里是真正安装的 Android APP
 * 进程，以 SuperServer APP 自身的 UID 与签名权限运行。UserService 由业务
 * APP 的 APK 加载后也运行在本进程内，因此它使用的 Context 必须是本 APP 的
 * Context（包名为 com.sven.cardesk.superserver），这样系统校验权限时看到的
 * 是 SuperServer APP 的特权身份。</p>
 */
public class SuperServerApplication extends Application {

    private static final String TAG = "SuperServerApplication";

    @Override
    public void onCreate() {
        super.onCreate();
        Context app = getApplicationContext();
        UserService.setHostContext(app);
        // app_process 模式下由 MySuperServer.main 申请；独立 APP 进程同样需要
        // 访问隐藏系统 API（虚拟屏、注入、媒体键等）。
        MySuperServerHelper.allowAllHiddenApis();
        try {
            File logDir = new File(app.getExternalFilesDir(null), "log");
            MyLogUtils.setLogDir(logDir.getAbsolutePath());
        } catch (Throwable ignore) {
            // ignore
        }
        boolean platformSigned = false;
        try {
            platformSigned = app.getPackageManager().checkSignatures(
                    app.getPackageName(), "android") == PackageManager.SIGNATURE_MATCH;
        } catch (Throwable ignore) {
            // ignore
        }
        MyLogUtils.logI(TAG + " onCreate pkg=" + app.getPackageName()
                + " uid=" + Process.myUid() + " platformSigned=" + platformSigned
                + " needsRootBridge=" + SuperServerPrivilege.needsRootBridge(app));
        if (SuperServerPrivilege.needsRootBridge(app)) {
            Thread starter = new Thread(() -> {
                SuperServerRootLauncher.ensureStarted(app);
                SuperServerRootBridge.awaitRootBinder(15_000L);
            }, "SuperServerRootLaunch");
            starter.setDaemon(true);
            starter.start();
        }
    }
}
