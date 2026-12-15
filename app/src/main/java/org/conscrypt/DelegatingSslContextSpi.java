package org.conscrypt;

import java.security.KeyManagementException;
import java.security.SecureRandom;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

/**
 * 把所有 TLS 操作委托给系统默认的 TLSv1.3 SSLContext（Android 上即平台 Conscrypt），
 * 这样创建出的 SSLSocket 可直接被 {@code android.net.ssl.SSLSockets} 公开 API 识别。
 */
public final class DelegatingSslContextSpi extends SSLContextSpi {

    private SSLContext delegate;

    @Override
    protected void engineInit(KeyManager[] keyManagers, TrustManager[] trustManagers,
                              SecureRandom secureRandom) throws KeyManagementException {
        try {
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            context.init(keyManagers, trustManagers, secureRandom);
            delegate = context;
        } catch (KeyManagementException error) {
            throw error;
        } catch (Throwable error) {
            throw new KeyManagementException(error);
        }
    }

    private SSLContext requireDelegate() {
        SSLContext context = delegate;
        if (context == null) {
            throw new IllegalStateException("SSLContext is not initialized");
        }
        return context;
    }

    @Override
    protected SSLSocketFactory engineGetSocketFactory() {
        return requireDelegate().getSocketFactory();
    }

    @Override
    protected SSLServerSocketFactory engineGetServerSocketFactory() {
        return requireDelegate().getServerSocketFactory();
    }

    @Override
    protected SSLEngine engineCreateSSLEngine() {
        return requireDelegate().createSSLEngine();
    }

    @Override
    protected SSLEngine engineCreateSSLEngine(String host, int port) {
        return requireDelegate().createSSLEngine(host, port);
    }

    @Override
    protected SSLSessionContext engineGetServerSessionContext() {
        return requireDelegate().getServerSessionContext();
    }

    @Override
    protected SSLSessionContext engineGetClientSessionContext() {
        return requireDelegate().getClientSessionContext();
    }

    @Override
    protected SSLParameters engineGetDefaultSSLParameters() {
        return requireDelegate().getDefaultSSLParameters();
    }

    @Override
    protected SSLParameters engineGetSupportedSSLParameters() {
        return requireDelegate().getSupportedSSLParameters();
    }
}
