package com.sven.cardesk.superserver;

import android.os.IBinder;

/**
 * 运行在 app_process 中的 MySuperServer 对外接口。
 *
 * 除自身方法外，{@link com.sven.cardesk.superserver.SuperServerConstants#TRANSACT_PROXY}
 * 事务会把调用原样转发给目标系统服务，供 ShizukuBinderWrapper 使用。
 */
interface IMySuperServer {
    boolean attach(in IBinder appBinder);
    void keepAlive(int ping);
    String execShell(in String command);
    void destroy();

    /**
     * 在 MySuperServer 进程中使用 UserService.create 加载 APP APK 里的
     * UserService 实现，并返回它的 Binder。
     */
    IBinder createUserService(in String packageName, in String apkPath,
                              in String className, in int uid, in int versionCode);

    /** 销毁并移除缓存的 UserService。 */
    void destroyUserService(in String className);

    /**
     * 注册窗口正在承载的第三方 APP，供服务端监听其进程是否被系统回收。
     */
    void registerWindowApp(in String packageName, in int displayId);

    /** 窗口关闭 / 切换应用时注销。 */
    void unregisterWindowApp(in int displayId);
}
