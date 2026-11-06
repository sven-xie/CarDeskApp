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
}
