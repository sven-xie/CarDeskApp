package com.sven.cardesk.superserver;

/**
 * MySuperServer 服务端协议常量。
 *
 * <p>APP 侧 {@code com.sven.cardesk.superserver.SuperServerConstants} 必须保持
 * 这些值一致。</p>
 */
public final class SuperServerConstants {

    /** 独立 SuperServer APP 的包名（由设备厂商系统签名并预置到 priv-app）。 */
    public static final String SUPERSERVER_PACKAGE = "com.sven.cardesk.superserver";
    public static final String SUPERSERVER_SERVICE_CLASS =
            "com.sven.cardesk.superserver.SuperServerService";
    /** 默认被授权的业务 APP 包名。 */
    public static final String DEFAULT_CLIENT_PACKAGE = "com.sven.cardesk";

    public static final String SERVER_CLASS = "com.sven.cardesk.superserver.MySuperServer";
    public static final String PROCESS_NAME = "MySuperServer";

    /** ShizukuBinderWrapper 使用的代理事务码。 */
    public static final int TRANSACT_PROXY = 1000;

    /** 应用进程导出的 ContentProvider authority 后缀。 */
    public static final String PROVIDER_SUFFIX = ".binder";
    public static final String METHOD_REGISTER_BINDER = "register_binder";
    public static final String KEY_BINDER = "binder";
    public static final String KEY_TOKEN = "token";
    public static final String KEY_SUCCESS = "success";

    /**
     * 服务端向应用注册 Binder 时携带的固定口令。
     * 真正的权限边界是 Provider 侧的调用方 UID 校验（root/system/shell），
     * 口令只用于避免其它进程误注册。
     */
    public static final String BINDER_TOKEN = "com.sven.cardesk.superserver.binder.v1";

    /** IMyUserService.destroy 的保留事务码。 */
    public static final int USER_SERVICE_DESTROY_TRANSACTION = 16777114;

    /** APP 定义的 IMyUserService AIDL descriptor。 */
    public static final String USER_SERVICE_DESCRIPTOR =
            "com.sven.cardesk.userservice.IMyUserService";

    private SuperServerConstants() {
    }
}
