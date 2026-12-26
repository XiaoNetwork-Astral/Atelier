package me.bluefunny.atelier.subscription;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.PKIXReason;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SubscriptionTlsTest {
    private static final CertificateException UNTRUSTED = new CertificateException(new CertPathBuilderException());

    private static SSLEngine https(String host, int port) throws Exception {
        var engine = SSLContext.getDefault().createSSLEngine(host, port);
        var parameters = engine.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        engine.setSSLParameters(parameters);
        return engine;
    }

    @Test
    void restrictedToVerifiedPlanEndpoints() throws Exception {
        assertTrue(SubscriptionTls.canVerifyWithWindows(https("auth.openai.com", 443), UNTRUSTED));
        var missing = new CertPathValidatorException("anchor", null, null, -1, PKIXReason.NO_TRUST_ANCHOR);
        assertTrue(
                SubscriptionTls.canVerifyWithWindows(https("api.openai.com", 443), new CertificateException(missing)));
        assertFalse(SubscriptionTls.canVerifyWithWindows(https("auth.openai.com.invalid", 443), UNTRUSTED));
        assertFalse(SubscriptionTls.canVerifyWithWindows(https("auth.openai.com", 8443), UNTRUSTED));
        var unchecked = SSLContext.getDefault().createSSLEngine("api.openai.com", 443);
        assertFalse(SubscriptionTls.canVerifyWithWindows(unchecked, UNTRUSTED));
        assertFalse(SubscriptionTls.canVerifyWithWindows(null, UNTRUSTED));
    }

    @Test
    void preservesValidationErrors() throws Exception {
        var engine = https("auth.openai.com", 443);
        assertFalse(SubscriptionTls.canVerifyWithWindows(engine, new CertificateExpiredException()));
        assertFalse(SubscriptionTls.canVerifyWithWindows(engine, new CertificateException("hostname mismatch")));
        var revoked = new CertPathValidatorException("revoked", null, null, -1,
                CertPathValidatorException.BasicReason.REVOKED);
        assertFalse(SubscriptionTls.canVerifyWithWindows(engine, new CertificateException(revoked)));
    }

    @Test
    void customTrustStoreKeepsOriginalContext(@TempDir Path directory) throws Exception {
        var original = SSLContext.getDefault();
        String key = "javax.net.ssl.trustStore";
        String previous = System.setProperty(key, directory.resolve("custom").toString());
        try (var client = SubscriptionTls.client()) {
            assertSame(original, client.sslContext());
            assertSame(original, SSLContext.getDefault());
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }
}
