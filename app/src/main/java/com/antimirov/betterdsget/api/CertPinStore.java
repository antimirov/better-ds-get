package com.antimirov.betterdsget.api;

/**
 * Persistence for trust-on-first-use (TOFU) TLS certificate pins.
 *
 * Pins are keyed by {@code host:port} (see {@link CertPinning#hostKey}) and
 * hold the lowercase hex SHA-256 fingerprint of the leaf certificate that
 * was accepted for that endpoint. Implemented by the Android prefs store;
 * tests can supply an in-memory fake.
 */
public interface CertPinStore {
    /** @return stored fingerprint for {@code hostKey}, or null if none. */
    String getPin(String hostKey);

    void savePin(String hostKey, String fingerprint);

    void clearPin(String hostKey);
}
