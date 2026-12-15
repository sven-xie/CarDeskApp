package com.sven.cardesk.superserver;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

import com.sven.cardesk.superserver.utils.MyLogUtils;

/**
 * 独立 SuperServer APP 暴露给业务 APP 的绑定入口。
 *
 * <p>业务 APP 通过显式 ComponentName 绑定：
 * {@code com.sven.cardesk.superserver/.SuperServerService}。服务只允许白名单
 * 包名的调用方绑定；返回的 Binder 为 {@link MySuperServerService}，其中
 * createUserService 会把业务 APP APK 里的 UserService 加载到本进程执行。</p>
 */
public class SuperServerService extends Service {

    private static final String TAG = "SuperServerService";

    private volatile MySuperServerService mBinder;

    @Override
    public void onCreate() {
        super.onCreate();
        Context app = getApplicationContext();
        UserService.setHostContext(app);
        mBinder = new MySuperServerService(
                0,
                SuperServerConstants.DEFAULT_CLIENT_PACKAGE,
                app,
                true
        );
        MyLogUtils.logI(TAG + " onCreate pkg=" + app.getPackageName()
                + " uid=" + android.os.Process.myUid());
    }

    @Override
    public IBinder onBind(Intent intent) {
        int callerUid = Binder.getCallingUid();
        MyLogUtils.logI(TAG + " onBind callingUid=" + callerUid);
        // onBind 由 system_server 调度执行，这里 Binder.getCallingUid() 可能是
        // system(1000) 而不是业务 APP；真正的调用方白名单校验放在
        // MySuperServerService.onTransact（每次事务的真实 callingUid）。
        // 非白名单应用即使拿到 Binder，任何事务都会被 SecurityException 拒绝。
        Context app = getApplicationContext();
        MySuperServerService binder = mBinder;
        if (binder == null) {
            binder = new MySuperServerService(
                    0,
                    SuperServerConstants.DEFAULT_CLIENT_PACKAGE,
                    app,
                    true
            );
            mBinder = binder;
        }
        return binder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        MyLogUtils.logI(TAG + " onUnbind");
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        MyLogUtils.logI(TAG + " onDestroy");
        super.onDestroy();
    }
}
