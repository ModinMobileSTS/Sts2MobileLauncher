// Adapted from dotnet/runtime 9.0.7 and 11.0.1 (MIT).
// Both PALs look up this class by name, but their constructor and JNI ABIs differ.
package net.dot.android.crypto;

import android.net.http.X509TrustManagerExtensions;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.X509TrustManager;

public final class DotnetProxyTrustManager implements X509TrustManager {
    private final long handle;
    private final X509TrustManager platform;
    private final X509TrustManagerExtensions extensions;
    private final String host;

    public DotnetProxyTrustManager(long handle) {
        this.handle = handle;
        platform = null;
        extensions = null;
        host = null;
    }

    public DotnetProxyTrustManager(long handle, X509TrustManager manager, String host) {
        this.handle = handle;
        platform = manager;
        extensions = new X509TrustManagerExtensions(manager);
        this.host = host;
    }

    private void check(X509Certificate[] chain, String authType, boolean server) throws CertificateException {
        if (platform == null) {
            // .NET 9 performs the trust check in the managed callback.
            if (!verifyRemoteCertificate(handle)) throw new CertificateException();
            return;
        }
        // .NET 11 combines Android's verdict with managed chain validation.
        String failure = null;
        try {
            if (!server) platform.checkClientTrusted(chain, authType);
            else if (host == null) platform.checkServerTrusted(chain, authType);
            else extensions.checkServerTrusted(chain, authType, host);
        } catch (CertificateException error) {
            failure = error.toString();
        }
        if (!verifyRemoteCertificate(handle, failure)) throw new CertificateException();
    }

    @Override public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
        check(chain, type, false);
    }

    @Override public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
        check(chain, type, true);
    }

    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }

    static native boolean verifyRemoteCertificate(long handle);
    static native boolean verifyRemoteCertificate(long handle, String platformValidationError);
}
