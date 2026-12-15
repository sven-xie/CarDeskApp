package com.sven.cardesk.superserver;

/**
 * APP 侧与 MySuperServer 服务端共享的协议常量。
 *
 * <p>服务端模块 {@code :superserver} 中有同名常量类，值必须保持一致。</p>
 */
public final class SuperServerConstants {

    /** 独立 SuperServer APP 的包名（由设备厂商系统签名并预置到 priv-app）。 */
    public static final String SUPERSERVER_PACKAGE = "com.sven.cardesk.superserver";

    /** 独立 SuperServer APP 暴露的绑定 Service 类名。 */
    public static final String SUPERSERVER_SERVICE_CLASS =
            "com.sven.cardesk.superserver.SuperServerService";

    /** app_process 入口类。 */
    public static final String SERVER_CLASS = "com.sven.cardesk.superserver.MySuperServer";

    /** app_process 展示的进程名，便于 ps / pidof 判断是否已启动。 */
    public static final String PROCESS_NAME = "MySuperServer";

    /** Binder 代理事务码，与 AIDL 自动生成的 1~N 不冲突。 */
    public static final int TRANSACT_PROXY = 1000;

    /** 服务端 Jar 在设备上的路径前缀。 */
    public static final String REMOTE_JAR_PREFIX = "/data/local/tmp/my_super_server_";

    /** 旧 ADB 启动路径使用的服务端标准输出日志路径。 */
    public static final String REMOTE_LOG_PATH = "/data/local/tmp/my_super_server.log";

    /** 客户端注册到应用进程的 ContentProvider authority 后缀。 */
    public static final String PROVIDER_SUFFIX = ".binder";

    public static final String METHOD_REGISTER_BINDER = "register_binder";
    public static final String METHOD_GET_STATUS = "get_status";

    public static final String KEY_BINDER = "binder";
    public static final String KEY_TOKEN = "token";
    public static final String KEY_SUCCESS = "success";
    public static final String KEY_CONNECTED = "connected";

    /** 与服务端一致的固定口令；真正的权限边界是 Provider 的调用方 UID 校验。 */
    public static final String BINDER_TOKEN = "com.sven.cardesk.superserver.binder.v1";

    private SuperServerConstants() {
    }
}
