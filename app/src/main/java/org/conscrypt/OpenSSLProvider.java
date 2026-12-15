package org.conscrypt;

import java.security.Provider;

/**
 * libadb-android（3.0.0）在配对时优先查找 {@code org.conscrypt.OpenSSLProvider}，
 * 找到后走 custom Conscrypt 分支并调用 {@link Conscrypt#exportKeyingMaterial}。
 *
 * <p>Android 14+ 把密钥导出能力迁到了公开 API
 * {@code android.net.ssl.SSLSockets.exportKeyingMaterial}，平台内部旧的
 * {@code com.android.org.conscrypt.Conscrypt.exportKeyingMaterial} 方法已被移除，
 * 导致 libadb 原生分支在 Android 14/15 上报 NoSuchMethodException。
 * 这里提供极小的兼容外壳，把 TLS 上下文委托给系统默认 Conscrypt，并把
 * Keying Material 导出转发到公开 API（旧系统继续反射旧方法），无需打入完整
 * Conscrypt 原生库。</p>
 */
public final class OpenSSLProvider extends Provider {

    public OpenSSLProvider() {
        super("CarDeskConscryptShim", 1.0, "Delegates TLSv1.3 to platform Conscrypt");
        put("SSLContext.TLSv1.3", DelegatingSslContextSpi.class.getName());
    }
}
