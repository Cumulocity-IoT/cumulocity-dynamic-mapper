/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.connector.core.client;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.core.C8YAgent;

/**
 * Uses generated fixtures from src/test/resources/ssl: ca.crt (self-signed root), leaf.crt
 * (CN=broker.example.com, SAN alt.example.com and *.wild.example.com, signed by ca.crt),
 * chain.crt (leaf followed by ca) and other.crt (unrelated self-signed certificate).
 */
class ConnectorSslSupportTest {

    private static final String TENANT = "t1";

    private C8YAgent c8yAgent;
    private ConnectorSslSupport support;

    @BeforeEach
    void setUp() {
        c8yAgent = mock(C8YAgent.class);
        support = new ConnectorSslSupport(TENANT, "conn", c8yAgent);
    }

    private static String pem(String name) throws Exception {
        try (InputStream in = ConnectorSslSupportTest.class.getResourceAsStream("/ssl/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static X509Certificate x509(String name) throws Exception {
        return Certificate.fromPem(pem(name)).getX509Certificates().get(0);
    }

    private static ConnectorConfiguration config(Object... kv) {
        Map<String, Object> props = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            props.put((String) kv[i], kv[i + 1]);
        }
        ConnectorConfiguration c = new ConnectorConfiguration();
        c.setProperties(props);
        return c;
    }

    private static X509TrustManager x509TrustManager(TrustManagerFactory tmf) {
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x) {
                return x;
            }
        }
        throw new AssertionError("no X509TrustManager");
    }

    // ---------- validateCertificateConfig ----------

    @Test
    void validateAcceptsConfigurationWithoutCustomCertificate() {
        assertTrue(support.validateCertificateConfig(config()));
        assertTrue(support.validateCertificateConfig(config("trustCustomCertificate", false)));
    }

    @Test
    void validateRejectsCustomCertificateWithoutAnySource() {
        assertFalse(support.validateCertificateConfig(config("trustCustomCertificate", true)));
        assertFalse(support.validateCertificateConfig(
                config("trustCustomCertificate", true, "certificateChainInPemFormat", "   ")));
    }

    @Test
    void validateRequiresBothNameAndFingerprintForStoreReference() {
        assertFalse(support.validateCertificateConfig(
                config("trustCustomCertificate", true, "nameCertificate", "n")));
        assertFalse(support.validateCertificateConfig(
                config("trustCustomCertificate", true, "trustedCertificateFingerprint", "f")));
        assertFalse(support.validateCertificateConfig(
                config("trustCustomCertificate", true, "nameCertificate", " ", "trustedCertificateFingerprint", "f")));
        assertTrue(support.validateCertificateConfig(config("trustCustomCertificate", true,
                "nameCertificate", "n", "trustedCertificateFingerprint", "f")));
    }

    @Test
    void validateAcceptsInlinePem() throws Exception {
        assertTrue(support.validateCertificateConfig(
                config("trustCustomCertificate", true, "certificateChainInPemFormat", pem("leaf.crt"))));
    }

    // ---------- loadCertificateFromConfiguration ----------

    @Test
    void inlinePemWinsOverStoreReferenceAndDoesNotTouchTheAgent() throws Exception {
        Certificate cert = support.loadCertificateFromConfiguration(config(
                "certificateChainInPemFormat", pem("leaf.crt"),
                "nameCertificate", "n", "trustedCertificateFingerprint", "f"));

        assertEquals(1, cert.getCertificateCount());
        assertEquals("broker.example.com", cert.getLeafCertificateInfo().getCommonName());
        assertEquals(0, Mockito.mockingDetails(c8yAgent).getInvocations().size());
    }

    @Test
    void storeReferenceIsResolvedThroughTheAgent() throws Exception {
        Certificate stored = Certificate.fromPem(pem("ca.crt"));
        when(c8yAgent.loadCertificateByName("n", "f", TENANT, "conn")).thenReturn(stored);

        Certificate cert = support.loadCertificateFromConfiguration(
                config("nameCertificate", "n", "trustedCertificateFingerprint", "f"));

        assertSame(stored, cert);
    }

    @Test
    void unknownStoreCertificateFailsWithNameAndFingerprintInMessage() {
        ConnectorException e = assertThrows(ConnectorException.class,
                () -> support.loadCertificateFromConfiguration(
                        config("nameCertificate", "missing", "trustedCertificateFingerprint", "ab:cd")));

        assertTrue(e.getMessage().contains("missing") && e.getMessage().contains("ab:cd"), e.getMessage());
    }

    @Test
    void neitherPemNorStoreReferenceIsRejected() {
        assertThrows(ConnectorException.class, () -> support.loadCertificateFromConfiguration(config()));
        // a name without a fingerprint is not enough either
        assertThrows(ConnectorException.class,
                () -> support.loadCertificateFromConfiguration(config("nameCertificate", "n")));
    }

    @Test
    void emptyInlinePemFallsThroughToStoreReference() throws Exception {
        Certificate stored = Certificate.fromPem(pem("other.crt"));
        when(c8yAgent.loadCertificateByName("n", "f", TENANT, "conn")).thenReturn(stored);

        Certificate cert = support.loadCertificateFromConfiguration(config("certificateChainInPemFormat", "",
                "nameCertificate", "n", "trustedCertificateFingerprint", "f"));

        assertSame(stored, cert);
    }

    // ---------- createTrustStore ----------

    @Test
    void emptyTrustStoreWithoutSystemCasContainsOnlyCustomCertificates() throws Exception {
        Certificate chain = Certificate.fromPem(pem("chain.crt"));

        KeyStore ks = support.createTrustStore(false, chain.getX509Certificates(), chain);

        assertEquals(2, ks.size());
        List<String> aliases = Collections.list(ks.aliases());
        assertTrue(aliases.stream().anyMatch(a -> a.startsWith("custom-end-entity-(leaf)-")), aliases.toString());
        assertTrue(aliases.stream().anyMatch(a -> a.startsWith("custom-root-ca-")), aliases.toString());
    }

    @Test
    void trustStoreWithoutCertInfoUsesNumberedAliases() throws Exception {
        KeyStore ks = support.createTrustStore(false, List.of(x509("ca.crt"), x509("other.crt")), null);

        assertEquals(Set.of("custom-cert-0", "custom-cert-1"),
                Set.copyOf(Collections.list(ks.aliases())));
        assertEquals(x509("other.crt"), ks.getCertificate("custom-cert-1"));
    }

    @Test
    void systemCasAreIncludedWhenRequested() throws Exception {
        KeyStore ks = support.createTrustStore(true, List.of(x509("ca.crt")), null);

        assertTrue(ks.size() > 1, "JDK cacerts expected in addition to the custom certificate");
        assertEquals(x509("ca.crt"), ks.getCertificate("custom-cert-0"));
    }

    @Test
    void noCustomCertificatesAndNoSystemCasGivesEmptyStore() throws Exception {
        assertEquals(0, support.createTrustStore(false, null, null).size());
        assertEquals(0, support.createTrustStore(false, List.of(), null).size());
    }

    // ---------- initializeSsl ----------

    @Test
    void initializeWithoutCustomCertificateUsesSystemTrustAndReturnsNoCert() throws Exception {
        ConnectorSslSupport.SslInitResult result = support.initializeSsl(config());

        assertNull(result.cert());
        assertEquals("TLS", result.sslContext().getProtocol());
    }

    @Test
    void initializeWithCustomChainTrustsCertificatesSignedByItsCa() throws Exception {
        ConnectorSslSupport.SslInitResult result = support.initializeSsl(config("trustCustomCertificate", true,
                "certificateChainInPemFormat", pem("ca.crt")));

        assertEquals(1, result.cert().getCertificateCount());
        // the SSLContext was built from the truststore: verify its effective trust decisions
        KeyStore ks = support.createTrustStore(false, result.cert().getX509Certificates(), result.cert());
        X509TrustManager tm = x509TrustManager(support.createTrustManagerFactory(ks));
        tm.checkServerTrusted(new X509Certificate[] { x509("leaf.crt") }, "RSA");
        assertThrows(CertificateException.class,
                () -> tm.checkServerTrusted(new X509Certificate[] { x509("other.crt") }, "RSA"));
    }

    @Test
    void initializeWithStoreReferenceReturnsTheStoredCertificate() throws Exception {
        Certificate stored = Certificate.fromPem(pem("chain.crt"));
        when(c8yAgent.loadCertificateByName("n", "f", TENANT, "conn")).thenReturn(stored);

        ConnectorSslSupport.SslInitResult result = support.initializeSsl(config("trustCustomCertificate", true,
                "nameCertificate", "n", "trustedCertificateFingerprint", "f"));

        assertSame(stored, result.cert());
        assertEquals(2, result.cert().getCertificateCount());
        verify(c8yAgent).loadCertificateByName("n", "f", TENANT, "conn");
    }

    @Test
    void initializeWithCustomCertificateButNoSourceFails() {
        assertThrows(ConnectorException.class, () -> support.initializeSsl(config("trustCustomCertificate", true)));
    }

    @Test
    void initializeWithUnparseablePemFailsInsteadOfSilentlyTrustingOnlySystemCAs() {
        ConnectorException ex = assertThrows(ConnectorException.class,
                () -> support.initializeSsl(config("trustCustomCertificate", true,
                        "certificateChainInPemFormat", "this is not a certificate")));

        assertTrue(ex.getMessage().contains("could not be parsed"), ex.getMessage());
    }

    @Test
    void initializeWithPemWithOnlyMarkersAndNoCertificateFails() {
        assertThrows(ConnectorException.class,
                () -> support.initializeSsl(config("trustCustomCertificate", true,
                        "certificateChainInPemFormat", "-----BEGIN CERTIFICATE-----\n-----END CERTIFICATE-----")));
    }

    @Test
    void trustManagerFromSystemOnlyStoreRejectsUnknownSelfSignedCertificate() throws Exception {
        X509TrustManager tm = x509TrustManager(
                support.createTrustManagerFactory(support.createTrustStore(true, null, null)));

        assertThrows(CertificateException.class,
                () -> tm.checkServerTrusted(new X509Certificate[] { x509("other.crt") }, "RSA"));
    }

    // ---------- hostname verifier ----------

    private SSLSession sessionPresenting(String certName) throws Exception {
        SSLSession session = mock(SSLSession.class);
        when(session.getPeerCertificates()).thenReturn(new java.security.cert.Certificate[] { x509(certName) });
        return session;
    }

    @Test
    void verifierAcceptsCommonNameMatchCaseInsensitively() throws Exception {
        HostnameVerifier v = support.createHostnameVerifier(config());
        SSLSession s = sessionPresenting("leaf.crt");

        assertTrue(v.verify("broker.example.com", s));
        assertTrue(v.verify("BROKER.Example.COM", s));
    }

    @Test
    void verifierAcceptsSubjectAlternativeNamesIncludingWildcards() throws Exception {
        HostnameVerifier v = support.createHostnameVerifier(config());
        SSLSession s = sessionPresenting("leaf.crt");

        assertTrue(v.verify("alt.example.com", s));
        assertTrue(v.verify("a.wild.example.com", s));
    }

    @Test
    void verifierRejectsUnrelatedHostnames() throws Exception {
        HostnameVerifier v = support.createHostnameVerifier(config());
        SSLSession s = sessionPresenting("leaf.crt");

        assertFalse(v.verify("evil.example.net", s));
        assertFalse(v.verify("wild.example.com", s), "wildcard *.wild.example.com must not match its own suffix");
        assertFalse(v.verify("a.example.com", s));
    }

    @Test
    void verifierRejectsWhenPeerCertificatesCannotBeRead() throws Exception {
        SSLSession session = mock(SSLSession.class);
        when(session.getPeerCertificates()).thenThrow(new SSLPeerUnverifiedException("no peer"));

        assertFalse(support.createHostnameVerifier(config()).verify("broker.example.com", session));
    }

    @Test
    void verifierRejectsWhenPeerPresentsNoCertificates() throws Exception {
        SSLSession session = mock(SSLSession.class);
        when(session.getPeerCertificates()).thenReturn(new java.security.cert.Certificate[0]);

        assertFalse(support.createHostnameVerifier(config()).verify("broker.example.com", session));
    }

    @Test
    void disabledValidationAcceptsAnythingWithoutLookingAtTheSession() {
        SSLSession session = mock(SSLSession.class);

        HostnameVerifier v = support.createHostnameVerifier(config("disableHostnameValidation", true));

        assertTrue(v.verify("whatever.invalid", session));
        assertEquals(0, Mockito.mockingDetails(session).getInvocations().size());
    }

    // ---------- diagnostics must not throw ----------

    @Test
    void loggingHelpersHandleChainsAndSingleCertificates() throws Exception {
        Certificate chain = Certificate.fromPem(pem("chain.crt"));
        Certificate single = Certificate.fromPem(pem("other.crt"));

        assertDoesNotThrow(() -> {
            support.logCertificateInfo(chain);
            support.logCertificateInfo(single);
            support.logChainStructure(chain);
            support.logChainStructure(single);
        });
        assertEquals(Set.of("Root CA", "End Entity (Leaf)"), chain.getCertificateInfoList().stream()
                .map(Certificate.CertificateInfo::getCertificateType).collect(Collectors.toSet()));
    }
}
