package org.conscrypt;

import android.os.Build;

import java.lang.reflect.Method;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * libadb-android 配对时反射调用的 {@code org.conscrypt.Conscrypt#exportKeyingMaterial}。
 *
 * <p>Android 11~13 使用平台 {@code com.android.org.conscrypt.Conscrypt} 的旧静态方法；
 * Android 14+ 平台内部旧方法已移除，改用公开 API
 * {@code android.net.ssl.SSLSockets.exportKeyingMaterial(SSLSocket, String, byte[], int)}。
 * 为避免低版本系统类验证问题，两条路径都通过反射调用。</p>
 */
public final class Conscrypt {

    private Conscrypt() {
    }

    public static byte[] exportKeyingMaterial(SSLSocket socket, String label,
                                              byte[] context, int length)
            throws SSLException {
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                Class<?> sockets = Class.forName("android.net.ssl.SSLSockets");
                Method method = sockets.getMethod(
                        "exportKeyingMaterial",
                        SSLSocket.class,
                        String.class,
                        byte[].class,
                        int.class
                );
                Object result = method.invoke(null, socket, label, context, length);
                if (result instanceof byte[]) {
                    return (byte[]) result;
                }
            } catch (Throwable ignore) {
                // 继续尝试旧平台方法，兼容部分未提供公开 API 的 ROM。
            }
        }
        try {
            Class<?> clazz = Class.forName("com.android.org.conscrypt.Conscrypt");
            Method method = clazz.getMethod(
                    "exportKeyingMaterial",
                    SSLSocket.class,
                    String.class,
                    byte[].class,
                    int.class
            );
            Object result = method.invoke(null, socket, label, context, length);
            if (result instanceof byte[]) {
                return (byte[]) result;
            }
            throw new SSLException("exportKeyingMaterial returned empty result");
        } catch (SSLException error) {
            throw error;
        } catch (Throwable error) {
            throw new SSLException(error);
        }
    }
}
