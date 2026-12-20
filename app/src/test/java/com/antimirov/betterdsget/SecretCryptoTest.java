package com.antimirov.betterdsget;

import com.antimirov.betterdsget.util.SecretCrypto;

import org.junit.Before;
import org.junit.Test;

import java.security.GeneralSecurityException;
import java.util.Base64;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * JVM tests for {@link SecretCrypto} (AES-GCM secret-at-rest format).
 * Android Keystore provisioning itself is exercised on device only.
 */
public class SecretCryptoTest {
    private SecretKey key;

    @Before
    public void setUp() throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        key = generator.generateKey();
    }

    @Test
    public void testRoundTrip() throws Exception {
        String stored = SecretCrypto.encrypt(key, "correct horse battery staple");
        assertTrue(SecretCrypto.isEncrypted(stored));
        assertTrue(stored.startsWith("enc:v1:"));
        assertFalse(stored.contains("correct horse"));
        assertEquals("correct horse battery staple", SecretCrypto.decrypt(key, stored));
    }

    @Test
    public void testRoundTripUnicodeAndEmpty() throws Exception {
        assertEquals("пароль-🔐-密碼", SecretCrypto.decrypt(key, SecretCrypto.encrypt(key, "пароль-🔐-密碼")));
        assertEquals("", SecretCrypto.decrypt(key, SecretCrypto.encrypt(key, "")));
    }

    @Test
    public void testFreshIvPerEncryption() throws Exception {
        String a = SecretCrypto.encrypt(key, "same-password");
        String b = SecretCrypto.encrypt(key, "same-password");
        assertNotEquals(a, b);
        assertEquals("same-password", SecretCrypto.decrypt(key, a));
        assertEquals("same-password", SecretCrypto.decrypt(key, b));
    }

    @Test
    public void testLegacyPlaintextDetectionAndPassthrough() throws Exception {
        assertFalse(SecretCrypto.isEncrypted("hunter2"));
        assertFalse(SecretCrypto.isEncrypted(""));
        assertFalse(SecretCrypto.isEncrypted(null));
        // Migration path: plaintext loads unchanged, caller re-saves encrypted.
        assertEquals("hunter2", SecretCrypto.decryptOrPlaintext(key, "hunter2"));
        assertNull(SecretCrypto.decryptOrPlaintext(key, null));
        String stored = SecretCrypto.encrypt(key, "hunter2");
        assertEquals("hunter2", SecretCrypto.decryptOrPlaintext(key, stored));
    }

    @Test
    public void testTamperedCiphertextRejected() throws Exception {
        String stored = SecretCrypto.encrypt(key, "session-id-123");
        byte[] combined = Base64.getDecoder().decode(
                stored.substring(SecretCrypto.ENCRYPTED_PREFIX.length()));
        combined[combined.length - 1] ^= 0x01;
        String tampered = SecretCrypto.ENCRYPTED_PREFIX
                + Base64.getEncoder().encodeToString(combined);
        try {
            SecretCrypto.decrypt(key, tampered);
            fail("Tampered ciphertext must not decrypt");
        } catch (GeneralSecurityException expected) {
            // GCM tag verification failure.
        }
    }

    @Test
    public void testWrongKeyRejected() throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        SecretKey otherKey = generator.generateKey();
        String stored = SecretCrypto.encrypt(key, "session-id-123");
        try {
            SecretCrypto.decrypt(otherKey, stored);
            fail("Wrong key must not decrypt");
        } catch (GeneralSecurityException expected) {
            // Expected.
        }
    }

    @Test
    public void testMalformedValuesRejected() throws Exception {
        String[] malformed = {
                "enc:v1:not!!base64",
                "enc:v1:" + Base64.getEncoder().encodeToString(new byte[4]),
                "plaintext-without-marker",
        };
        for (String value : malformed) {
            try {
                SecretCrypto.decrypt(key, value);
                fail("Malformed value must not decrypt: " + value);
            } catch (GeneralSecurityException expected) {
                // Expected.
            }
        }
    }
}
