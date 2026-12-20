package com.antimirov.betterdsget.api;

import java.net.URL;
import java.security.MessageDigest;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java TLS pinning decisions for NAS connections.
 *
 * DSM commonly presents a self-signed certificate, or a certificate whose
 * name does not match the LAN IP / QuickConnect address used to reach it,
 * so platform validation alone would break connecting. Instead:
 *
 * <ol>
 *   <li>If the platform trust manager validates the chain <em>and</em> the
 *       certificate names the host being connected to, accept (no pin is
 *       stored, so public-CA renewals keep working).</li>
 *   <li>Otherwise fall back to trust-on-first-use: the first leaf
 *       certificate seen for a {@code host:port} is pinned by SHA-256
 *       fingerprint; later connections must present the same certificate.</li>
 *   <li>A different certificate for a pinned endpoint is rejected. The
 *       user can explicitly trust the new certificate from the login
 *       screen (e.g. after renewing the NAS certificate), which clears
 *       the pin so the next connection re-pins.</li>
 * </ol>
 *
 * The hostname verifier on the connection stays permissive because
 * identity is bound by the two checks above (platform chain + name, or
 * the pin) rather than by the verifier; see
 * {@link SynologyClient#configurePinnedHttps}.
 */
public final class CertPinning {

    public enum Decision {
        /** Platform chain + hostname valid; accept, store nothing. */
        ACCEPT_PLATFORM,
        /** No pin yet; accept and store this fingerprint (TOFU). */
        ACCEPT_TOFU_SAVE,
        /** Fingerprint matches the stored pin; accept. */
        ACCEPT_PINNED,
        /** Fingerprint differs from the stored pin; reject. */
        REJECT_MISMATCH
    }

    private CertPinning() {}

    public static Decision decide(boolean platformValid, String storedPin, String fingerprint) {
        if (platformValid) {
            return Decision.ACCEPT_PLATFORM;
        }
        if (storedPin == null || storedPin.trim().isEmpty()) {
            return Decision.ACCEPT_TOFU_SAVE;
        }
        return normalizeFingerprint(storedPin).equals(normalizeFingerprint(fingerprint))
                ? Decision.ACCEPT_PINNED
                : Decision.REJECT_MISMATCH;
    }

    /** Lowercase hex SHA-256 of the certificate's DER encoding. */
    public static String fingerprint(X509Certificate cert) throws CertificateEncodingException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (CertificateEncodingException e) {
            throw e;
        } catch (Exception e) {
            throw new CertificateEncodingException("SHA-256 unavailable: " + e.getMessage());
        }
    }

    /** Strips separators/case so pins compare equal across formats. */
    public static String normalizeFingerprint(String fingerprint) {
        if (fingerprint == null) return "";
        return fingerprint.replaceAll("[^0-9a-fA-F]", "").toLowerCase(Locale.US);
    }

    public static String hostKey(String host, int port) {
        String h = host != null ? host.trim().toLowerCase(Locale.US) : "";
        return h + ":" + (port > 0 ? port : 443);
    }

    /** Pin key for an https URL, or null if the URL is not https/parseable. */
    public static String hostKeyForUrl(String url) {
        try {
            URL parsed = new URL(url);
            if (!"https".equalsIgnoreCase(parsed.getProtocol())) return null;
            int port = parsed.getPort() > 0 ? parsed.getPort() : parsed.getDefaultPort();
            return hostKey(parsed.getHost(), port);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Whether the certificate names {@code host} (SAN dNSName / iPAddress,
     * with single-label wildcard support, falling back to the subject CN).
     * Used to decide whether a platform-valid chain may be accepted
     * without pinning: a publicly valid certificate for some other name
     * must not authenticate this NAS.
     */
    public static boolean hostnameMatches(String host, X509Certificate cert) {
        if (host == null || cert == null) return false;
        String h = host.trim().toLowerCase(Locale.US);
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans != null && !sans.isEmpty()) {
                for (List<?> san : sans) {
                    if (san.size() < 2 || !(san.get(1) instanceof String)) continue;
                    int type = san.get(0) instanceof Integer ? (Integer) san.get(0) : -1;
                    // 2 = dNSName, 7 = iPAddress
                    if ((type == 2 || type == 7)
                            && nameMatches(h, ((String) san.get(1)).toLowerCase(Locale.US))) {
                        return true;
                    }
                }
                return false;
            }
        } catch (Exception ignored) {
            // Fall through to CN.
        }
        String dn = cert.getSubjectX500Principal() != null
                ? cert.getSubjectX500Principal().getName() : "";
        for (String part : dn.split(",")) {
            String p = part.trim();
            if (p.regionMatches(true, 0, "CN=", 0, 3)) {
                return nameMatches(h, p.substring(3).trim().toLowerCase(Locale.US));
            }
        }
        return false;
    }

    private static boolean nameMatches(String host, String pattern) {
        if (pattern == null || pattern.isEmpty()) return false;
        if (pattern.startsWith("*.")) {
            String suffix = pattern.substring(1); // ".example.com"
            int dot = host.indexOf('.');
            return dot > 0 && host.substring(dot).equals(suffix);
        }
        return host.equals(pattern);
    }
}
