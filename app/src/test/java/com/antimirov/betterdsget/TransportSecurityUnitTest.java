package com.antimirov.betterdsget;

import com.antimirov.betterdsget.api.CertPinStore;
import com.antimirov.betterdsget.api.CertPinning;
import com.antimirov.betterdsget.api.SynologyClient;

import org.junit.Test;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Unit tests for TOFU certificate pinning (#9): decision logic,
 * fingerprinting, hostname matching, and the pinning trust manager
 * driven by a fake platform trust manager. No network.
 */
public class TransportSecurityUnitTest {

    private static class StubCert extends X509Certificate {
        private final byte[] encoded;
        private final String cn;
        private final Collection<List<?>> sans;

        StubCert(String seed, String cn, Collection<List<?>> sans) {
            this.encoded = seed.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            this.cn = cn;
            this.sans = sans;
        }

        @Override public String toString() { return "StubCert(" + cn + ")"; }
        @Override public byte[] getEncoded() { return encoded.clone(); }
        @Override public void verify(PublicKey key) {}
        @Override public void verify(PublicKey key, String sigProvider) {}
        @Override public PublicKey getPublicKey() { return null; }
        @Override public boolean hasUnsupportedCriticalExtension() { return false; }
        @Override public Set<String> getCriticalExtensionOIDs() { return null; }
        @Override public Set<String> getNonCriticalExtensionOIDs() { return null; }
        @Override public byte[] getExtensionValue(String oid) { return null; }
        @Override public void checkValidity() {}
        @Override public void checkValidity(Date date) {}
        @Override public int getVersion() { return 3; }
        @Override public BigInteger getSerialNumber() { return BigInteger.ONE; }
        @Override public Principal getIssuerDN() { return () -> "CN=" + cn; }
        @Override public Principal getSubjectDN() { return () -> "CN=" + cn; }
        @Override public X500Principal getSubjectX500Principal() {
            return new X500Principal("CN=" + cn);
        }
        @Override public Date getNotBefore() { return new Date(0); }
        @Override public Date getNotAfter() { return new Date(Long.MAX_VALUE); }
        @Override public byte[] getTBSCertificate() { return encoded.clone(); }
        @Override public byte[] getSignature() { return new byte[0]; }
        @Override public String getSigAlgName() { return "SHA256withRSA"; }
        @Override public String getSigAlgOID() { return "1.2.840.113549.1.1.11"; }
        @Override public byte[] getSigAlgParams() { return null; }
        @Override public boolean[] getIssuerUniqueID() { return null; }
        @Override public boolean[] getSubjectUniqueID() { return null; }
        @Override public boolean[] getKeyUsage() { return null; }
        @Override public int getBasicConstraints() { return -1; }
        @Override public Collection<List<?>> getSubjectAlternativeNames() { return sans; }
    }

    private static List<?> san(int type, String value) {
        return Arrays.asList(type, value);
    }

    private static class MemoryPinStore implements CertPinStore {
        final Map<String, String> pins = new HashMap<>();
        @Override public String getPin(String hostKey) { return pins.get(hostKey); }
        @Override public void savePin(String hostKey, String fingerprint) { pins.put(hostKey, fingerprint); }
        @Override public void clearPin(String hostKey) { pins.remove(hostKey); }
    }

    private static X509TrustManager fakePlatform(boolean valid) {
        return new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (!valid) throw new CertificateException("self-signed");
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
    }

    @Test
    public void testPinDecision() {
        assertEquals(CertPinning.Decision.ACCEPT_PLATFORM,
                CertPinning.decide(true, "aaaa", "bbbb"));
        assertEquals(CertPinning.Decision.ACCEPT_TOFU_SAVE,
                CertPinning.decide(false, null, "bbbb"));
        assertEquals(CertPinning.Decision.ACCEPT_TOFU_SAVE,
                CertPinning.decide(false, "", "bbbb"));
        assertEquals(CertPinning.Decision.ACCEPT_PINNED,
                CertPinning.decide(false, "AA:BB", "aabb"));
        assertEquals(CertPinning.Decision.REJECT_MISMATCH,
                CertPinning.decide(false, "aaaa", "bbbb"));
    }

    @Test
    public void testFingerprintIsSha256Hex() throws Exception {
        StubCert cert = new StubCert("fake-der-bytes", "nas.local", null);
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest("fake-der-bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder expected = new StringBuilder();
        for (byte b : digest) expected.append(String.format("%02x", b));
        assertEquals(expected.toString(), CertPinning.fingerprint(cert));
        assertEquals(64, CertPinning.fingerprint(cert).length());
    }

    @Test
    public void testHostKey() {
        assertEquals("nas.local:5001", CertPinning.hostKey("NAS.local", 5001));
        assertEquals("nas.local:443", CertPinning.hostKey("nas.local", -1));
        assertEquals("192.168.1.10:5001",
                CertPinning.hostKeyForUrl("https://192.168.1.10:5001/webapi/query.cgi"));
        assertEquals("nas.local:443", CertPinning.hostKeyForUrl("https://nas.local/"));
        assertNull(CertPinning.hostKeyForUrl("http://nas.local:5000/"));
        assertNull(CertPinning.hostKeyForUrl("not a url"));
    }

    @Test
    public void testHostnameMatches() {
        StubCert sanCert = new StubCert("a", "ignored", Arrays.asList(
                san(2, "nas.example.com"), san(7, "192.168.1.10")));
        assertTrue(CertPinning.hostnameMatches("nas.example.com", sanCert));
        assertTrue(CertPinning.hostnameMatches("192.168.1.10", sanCert));
        assertFalse(CertPinning.hostnameMatches("192.168.1.11", sanCert));
        assertFalse(CertPinning.hostnameMatches("evil.example.com", sanCert));

        StubCert wildcard = new StubCert("b", "ignored",
                new ArrayList<>(Arrays.asList(san(2, "*.quickconnect.to"))));
        assertTrue(CertPinning.hostnameMatches("abc.quickconnect.to", wildcard));
        assertFalse(CertPinning.hostnameMatches("a.b.quickconnect.to", wildcard));
        assertFalse(CertPinning.hostnameMatches("quickconnect.to", wildcard));

        StubCert cnOnly = new StubCert("c", "nas.local", null);
        assertTrue(CertPinning.hostnameMatches("nas.local", cnOnly));
        assertFalse(CertPinning.hostnameMatches("other.local", cnOnly));
    }

    @Test
    public void testTrustManagerTofuThenPinThenMismatch() throws Exception {
        MemoryPinStore store = new MemoryPinStore();
        X509TrustManager tm = SynologyClient.createPinningTrustManager(
                "192.168.1.10:5001", "192.168.1.10", store, fakePlatform(false));
        StubCert nasCert = new StubCert("nas-cert-v1", "nas.local", null);
        StubCert attackerCert = new StubCert("attacker-cert", "nas.local", null);

        // First connect: TOFU pin saved.
        tm.checkServerTrusted(new X509Certificate[]{nasCert}, "RSA");
        assertNotNull(store.getPin("192.168.1.10:5001"));

        // Same cert: accepted via pin.
        tm.checkServerTrusted(new X509Certificate[]{nasCert}, "RSA");

        // Different cert: rejected with a clear, findable message.
        try {
            tm.checkServerTrusted(new X509Certificate[]{attackerCert}, "RSA");
            fail("Expected pin mismatch rejection");
        } catch (CertificateException e) {
            assertTrue(e.getMessage().contains("Certificate pin mismatch"));
            assertNotNull(SynologyClient.findPinMismatchMessage(
                    new java.io.IOException("SSL handshake failed", e)));
        }

        // Recovery: clearing the pin re-pins on next connect (cert renewal).
        store.clearPin("192.168.1.10:5001");
        tm.checkServerTrusted(new X509Certificate[]{attackerCert}, "RSA");
        assertEquals(CertPinning.fingerprint(attackerCert),
                store.getPin("192.168.1.10:5001"));
    }

    @Test
    public void testTrustManagerPlatformValidWithMatchingNameSkipsPin() throws Exception {
        MemoryPinStore store = new MemoryPinStore();
        X509TrustManager tm = SynologyClient.createPinningTrustManager(
                "nas.example.com:5001", "nas.example.com", store, fakePlatform(true));
        StubCert publicCert = new StubCert("public-cert", "nas.example.com",
                new ArrayList<>(Arrays.asList(san(2, "nas.example.com"))));
        tm.checkServerTrusted(new X509Certificate[]{publicCert}, "RSA");
        assertNull("Platform-valid certs are not pinned", store.getPin("nas.example.com:5001"));

        // Platform-valid chain but certificate names another host: must
        // fall back to pinning, not accept on chain alone.
        StubCert otherName = new StubCert("other-cert", "evil.example.com",
                new ArrayList<>(Arrays.asList(san(2, "evil.example.com"))));
        tm.checkServerTrusted(new X509Certificate[]{otherName}, "RSA");
        assertNotNull(store.getPin("nas.example.com:5001"));
    }

    private static SSLSession fakeSession(Certificate[] peers) {
        return new SSLSession() {
            @Override public byte[] getId() { return new byte[0]; }
            @Override public SSLSessionContext getSessionContext() { return null; }
            @Override public long getCreationTime() { return 0; }
            @Override public long getLastAccessedTime() { return 0; }
            @Override public void invalidate() {}
            @Override public boolean isValid() { return true; }
            @Override public void putValue(String name, Object value) {}
            @Override public Object getValue(String name) { return null; }
            @Override public void removeValue(String name) {}
            @Override public String[] getValueNames() { return new String[0]; }
            @Override public Certificate[] getPeerCertificates() throws SSLPeerUnverifiedException {
                if (peers == null) throw new SSLPeerUnverifiedException("none");
                return peers;
            }
            @Override public Certificate[] getLocalCertificates() { return new Certificate[0]; }
            @Override public javax.security.cert.X509Certificate[] getPeerCertificateChain() { return new javax.security.cert.X509Certificate[0]; }
            @Override public Principal getPeerPrincipal() { return null; }
            @Override public Principal getLocalPrincipal() { return null; }
            @Override public String getCipherSuite() { return "TLS_AES_128_GCM_SHA256"; }
            @Override public String getProtocol() { return "TLSv1.3"; }
            @Override public String getPeerHost() { return "192.168.1.10"; }
            @Override public int getPeerPort() { return 5001; }
            @Override public int getPacketBufferSize() { return 0; }
            @Override public int getApplicationBufferSize() { return 0; }
        };
    }

    @Test
    public void testPinningHostnameVerifier() throws Exception {
        MemoryPinStore store = new MemoryPinStore();
        AtomicReference<String> sessionPin = new AtomicReference<>();
        String hostKey = "192.168.1.10:5001";
        HostnameVerifier verifier = SynologyClient.createPinningHostnameVerifier(hostKey, store, sessionPin);

        StubCert matchingCert = new StubCert("match-cert", "nas.example.com",
                new ArrayList<>(Arrays.asList(san(2, "nas.example.com"))));
        StubCert selfSignedNas = new StubCert("self-signed-nas", "synology.local", null);
        StubCert attackerCert = new StubCert("attacker", "evil.local", null);

        // Null / empty inputs rejected
        assertFalse(verifier.verify(null, fakeSession(new Certificate[]{matchingCert})));
        assertFalse(verifier.verify("", fakeSession(new Certificate[]{matchingCert})));
        assertFalse(verifier.verify("nas.example.com", null));
        assertFalse(verifier.verify("192.168.1.10", fakeSession(null)));

        // Matching SAN hostname accepted
        assertTrue(verifier.verify("nas.example.com", fakeSession(new Certificate[]{matchingCert})));

        // Mismatched hostname without pin rejected
        assertFalse(verifier.verify("192.168.1.10", fakeSession(new Certificate[]{selfSignedNas})));

        // Once pinned in store, self-signed cert accepted for that hostKey, attacker still rejected
        store.savePin(hostKey, CertPinning.fingerprint(selfSignedNas));
        assertTrue(verifier.verify("192.168.1.10", fakeSession(new Certificate[]{selfSignedNas})));
        assertFalse(verifier.verify("192.168.1.10", fakeSession(new Certificate[]{attackerCert})));

        // Ephemeral session pin works when store is null
        store.clearPin(hostKey);
        HostnameVerifier ephemeralVerifier = SynologyClient.createPinningHostnameVerifier(hostKey, null, sessionPin);
        assertFalse(ephemeralVerifier.verify("192.168.1.10", fakeSession(new Certificate[]{selfSignedNas})));
        sessionPin.set(CertPinning.fingerprint(selfSignedNas));
        assertTrue(ephemeralVerifier.verify("192.168.1.10", fakeSession(new Certificate[]{selfSignedNas})));
        assertFalse(ephemeralVerifier.verify("192.168.1.10", fakeSession(new Certificate[]{attackerCert})));
    }
}
