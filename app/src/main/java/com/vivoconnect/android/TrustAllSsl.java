package com.vivoconnect.android;

import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Trust-all TLS for the vivo LAN self-signed certificate on :10380 / :10381.
 *
 * SECURITY WARNING: This disables certificate and hostname verification for all
 * TLS sockets created with this factory. It is required only because the vivo
 * pcsuite LAN service uses a self-signed certificate with a non-matching CN.
 * An attacker on the same Wi-Fi could impersonate the device; this client never
 * transmits account credentials or cloud tokens, and should only be used on
 * trusted private LANs. Cleartext HTTP/WS fallback is equally unauthenticated.
 */
public final class TrustAllSsl {
    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    };
    private static final HostnameVerifier ALL_HOSTS = (hostname, session) -> true;
    private static volatile SSLSocketFactory factory;

    private TrustAllSsl() {}

    public static synchronized SSLSocketFactory socketFactory() {
        if (factory == null) {
            try {
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, new TrustManager[]{TRUST_ALL}, new SecureRandom());
                factory = ctx.getSocketFactory();
            } catch (Exception e) {
                throw new IllegalStateException("Failed to initialize trust-all TLS", e);
            }
        }
        return factory;
    }

    public static HostnameVerifier hostnameVerifier() {
        return ALL_HOSTS;
    }
}
