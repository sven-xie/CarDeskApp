package com.sven.cardesk.superserver;

import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import com.sven.cardesk.superserver.utils.MyLogUtils;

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
 * <p>启动后会创建 {@link MySuperServerService}，并通过应用导出的
 * ContentProvider 把 Binder 交给 APP。Binder 发送由
 * {@link RemoteBinderSender} 监听 APP 进程生命周期触发：APP 进程创建 /
 * 回到前台时发送一次，不再周期性轮询；APP 进程重启后也能重新收到 Binder。</p>
 */
public final class MySuperServer {

    private static final String TAG = SuperServerConstants.PROCESS_NAME;

    /**
     * 主线程 Handler；UserService.create 需要已 prepare Looper 的线程。
     */
    public static Handler mainHandler;

    private MySuperServer() {
    }

    public static void main(String[] args) {
        parseLogDir(args);
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            MyLogUtils.logE(TAG + " Exception on thread " + t, e);
        });
        MyLogUtils.logI(TAG + " main start uid=" + Process.myUid()
                + " pid=" + Process.myPid());
        try {
            // app_process 默认没有 Application 初始化，必须自行申请隐藏 API 豁免。
            MySuperServerHelper.allowAllHiddenApis();
            prepareLooper();
            mainHandler = new Handler(Looper.getMainLooper());

            MySuperServerHelper.init(args);

            Looper.loop();
        } catch (Throwable throwable) {
            MyLogUtils.logE(TAG + " MySuperServer main error", throwable);
            System.exit(1);
        }
    }

    private static void parseLogDir(String[] args) {
        if (args == null) {
            return;
        }
        for (String arg : args) {
            if (arg.startsWith("logDir=")) {
                MyLogUtils.setLogDir(arg.substring("logDir=".length()));
                return;
            }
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
}
