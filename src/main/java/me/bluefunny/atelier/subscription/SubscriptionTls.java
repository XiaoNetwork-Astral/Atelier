package me.bluefunny.atelier.subscription;

import java.io.IOException;
import java.net.Socket;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.security.cert.PKIXReason;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.function.Supplier;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/** Keep Windows trust local to subscription HTTPS and verify the original handshake without replaying requests. */
final class SubscriptionTls extends X509ExtendedTrustManager {
    private final X509ExtendedTrustManager javaRoots;
    private final Supplier<X509ExtendedTrustManager> windowsRoots;

    private SubscriptionTls(X509ExtendedTrustManager javaRoots, Supplier<X509ExtendedTrustManager> windowsRoots) {
        this.javaRoots = javaRoots;
        this.windowsRoots = windowsRoots;
    }

    static HttpClient client() {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (System.getProperty("os.name", "").startsWith("Windows")
                && System.getProperty("javax.net.ssl.trustStore") == null
                && System.getProperty("javax.net.ssl.trustStoreType") == null
                && System.getProperty("javax.net.ssl.trustStoreProvider") == null
                && System.getProperty("javax.net.ssl.trustStorePassword") == null
                && Files.notExists(Path.of(System.getProperty("java.home"), "lib", "security", "jssecacerts"))) {
            try {
                if ("Default".equals(SSLContext.getDefault().getProtocol())) {
                    var tls = SSLContext.getInstance("TLS");
                    var trust = new SubscriptionTls(manager(null), () -> Windows.ROOTS);
                    tls.init(null, new TrustManager[]{trust}, null);
                    builder.sslContext(tls);
                }
            } catch (GeneralSecurityException unavailable) {
                // A non-standard JSSE provider may only support its own default context.
            }
        }
        return builder.build();
    }

    private static X509ExtendedTrustManager manager(KeyStore store) throws GeneralSecurityException {
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        for (var trust : factory.getTrustManagers()) {
            if (trust instanceof X509ExtendedTrustManager extended) {
                return extended;
            }
        }

        throw new GeneralSecurityException("Extended X.509 verification unavailable");
    }

    private static final class Windows {
        static final X509ExtendedTrustManager ROOTS = load();

        private static X509ExtendedTrustManager load() {
            try {
                var store = KeyStore.getInstance("Windows-ROOT");
                store.load(null, null);
                return manager(store);
            } catch (GeneralSecurityException | IOException | RuntimeException | LinkageError unavailable) {
                return null;
            }
        }
    }

    static boolean canVerifyWithWindows(SSLEngine engine, CertificateException failure) {
        if (engine == null || engine.getPeerPort() != 443
                || !("auth.openai.com".equals(engine.getPeerHost()) || "api.openai.com".equals(engine.getPeerHost()))
                || !"HTTPS".equalsIgnoreCase(engine.getSSLParameters().getEndpointIdentificationAlgorithm())) {
            return false;
        }

        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertPathValidatorException invalid) {
                return invalid.getReason() == PKIXReason.NO_TRUST_ANCHOR;
            }
            if (cause instanceof CertPathBuilderException) {
                return true;
            }
        }

        return false;
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        try {
            javaRoots.checkServerTrusted(chain, authType, engine);
        } catch (CertificateException failure) {
            if (chain == null || chain.length == 0 || chain[0] == null || !canVerifyWithWindows(engine, failure)) {
                throw failure;
            }

            var system = windowsRoots.get();
            if (system == null) {
                throw failure;
            }
            chain[0].checkValidity();
            system.checkServerTrusted(chain, authType, engine);
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        javaRoots.checkServerTrusted(chain, authType, socket);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        javaRoots.checkServerTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        javaRoots.checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        javaRoots.checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        javaRoots.checkClientTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return javaRoots.getAcceptedIssuers();
    }
}
