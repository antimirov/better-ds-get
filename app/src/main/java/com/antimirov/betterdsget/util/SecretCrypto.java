package com.antimirov.betterdsget.util;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * AES-GCM encryption for secrets at rest (NAS password, session id).
 *
 * Pure Java with a caller-supplied key so JVM unit tests can cover it
 * without the Android Keystore; {@link AndroidPrefsStore} provisions the
 * Keystore-backed key on device.
 *
 * Stored format: {@code enc:v1:<base64(iv || ciphertext+tag)>} with a fresh
 * random 12-byte IV per encryption. The marker prefix lets loaders
 * distinguish encrypted values from legacy plaintext (pre-encryption
 * installs) and migrate the latter transparently.
 */
public final class SecretCrypto {
    public static final String ENCRYPTED_PREFIX = "enc:v1:";

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_LENGTH_BYTES = 12;
    private static final int TAG_LENGTH_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private SecretCrypto() {}

    public static boolean isEncrypted(String stored) {
        return stored != null && stored.startsWith(ENCRYPTED_PREFIX);
    }

    public static String encrypt(SecretKey key, String plaintext) throws GeneralSecurityException {
        byte[] iv = new byte[IV_LENGTH_BYTES];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
        byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] combined = new byte[iv.length + ciphertext.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
        return ENCRYPTED_PREFIX + Base64.getEncoder().encodeToString(combined);
    }

    /**
     * Decrypts a value produced by {@link #encrypt}. Throws on tampering,
     * wrong key, or malformed input — callers decide the fallback.
     */
    public static String decrypt(SecretKey key, String stored) throws GeneralSecurityException {
        if (!isEncrypted(stored)) {
            throw new GeneralSecurityException("Value is not in enc:v1 format");
        }
        byte[] combined;
        try {
            combined = Base64.getDecoder().decode(stored.substring(ENCRYPTED_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("Malformed base64 in encrypted value", e);
        }
        if (combined.length <= IV_LENGTH_BYTES) {
            throw new GeneralSecurityException("Encrypted value too short");
        }
        byte[] iv = new byte[IV_LENGTH_BYTES];
        System.arraycopy(combined, 0, iv, 0, IV_LENGTH_BYTES);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
        byte[] plaintext = cipher.doFinal(combined, IV_LENGTH_BYTES, combined.length - IV_LENGTH_BYTES);
        return new String(plaintext, StandardCharsets.UTF_8);
    }

    /**
     * Returns the plaintext for either format: legacy plaintext passes
     * through unchanged (so old installs keep working and can be migrated),
     * {@code enc:v1:} values are decrypted.
     */
    public static String decryptOrPlaintext(SecretKey key, String stored) throws GeneralSecurityException {
        if (stored == null || !isEncrypted(stored)) {
            return stored;
        }
        return decrypt(key, stored);
    }
}
