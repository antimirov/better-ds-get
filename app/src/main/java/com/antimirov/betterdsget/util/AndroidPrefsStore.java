package com.antimirov.betterdsget.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import com.antimirov.betterdsget.api.CertPinStore;
import com.antimirov.betterdsget.api.Models.StoredCredentials;
import com.antimirov.betterdsget.api.SessionManager.CredentialStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/**
 * Android SharedPreferences implementation of {@link CredentialStore}
 * and {@link CertPinStore}, plus helpers for recent destination folders
 * and background task state.
 *
 * The NAS password and session id are encrypted at rest with an Android
 * Keystore-backed AES-GCM key (see {@link SecretCrypto}); URL, account and
 * the typed QuickConnect address stay plaintext so the login form can still
 * be prefilled if the key is ever lost. The whole prefs file is excluded
 * from cloud backup and device transfer (res/xml/data_extraction_rules.xml
 * and backup_rules.xml), since the Keystore key does not transfer anyway.
 *
 * Migration/failure behaviour (never crash, never silently lose the login):
 * - Legacy plaintext password/SID values load as-is and are immediately
 *   re-saved encrypted.
 * - If the Keystore is unavailable when saving, the value falls back to
 *   plaintext in this MODE_PRIVATE, backup-excluded file rather than
 *   dropping the saved login; the next successful save encrypts it.
 * - If an encrypted value cannot be decrypted (key invalidated/lost),
 *   credentials load with an empty password (URL/account preserved for
 *   prefill, user re-enters the password) and the SID loads as null.
 */
public class AndroidPrefsStore implements CredentialStore, CertPinStore {
    private static final String PREFS_NAME = "better_ds_get_prefs";
    private static final String KEY_CREDS = "better_ds_get_creds";
    private static final String KEY_ACTIVE_URL = "synology_nas_url";
    private static final String KEY_ACTIVE_SID = "synology_sid";
    private static final String KEY_RECENT_FOLDERS = "recent_folders";
    private static final String KEY_LAST_INTERACTION = "last_interaction_time";
    private static final String KEY_LAST_KNOWN_TASKS = "last_known_tasks";
    private static final String KEYSTORE_ALIAS = "better_ds_get_creds_key";
    private static final String KEY_CERT_PINS = "cert_pins";
    private static final String KEY_CACHED_API_URL = "cached_api_info_url";
    private static final String KEY_CACHED_API_JSON = "cached_api_info_json";
    private static final String KEY_LAST_DIRECT_URL = "last_direct_nas_url";
    private static final String TAG = "AndroidPrefsStore";

    private final SharedPreferences prefs;

    public AndroidPrefsStore(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    @Override
    public void saveCredentials(StoredCredentials credentials) {
        if (credentials == null) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("url", credentials.url);
            obj.put("account", credentials.account);
            obj.put("password", encryptSecret(credentials.password));
            obj.put("originalAddress", credentials.originalAddress);
            prefs.edit().putString(KEY_CREDS, obj.toString()).apply();
        } catch (Exception ignored) {}
    }

    @Override
    public StoredCredentials loadCredentials() {
        String raw = prefs.getString(KEY_CREDS, null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(raw);
            String storedPassword = obj.optString("password", "");
            String password = decryptSecret(storedPassword);
            StoredCredentials credentials = new StoredCredentials(
                    obj.optString("url", ""),
                    obj.optString("account", ""),
                    password != null ? password : "",
                    obj.optString("originalAddress", "")
            );
            if (password != null && !password.isEmpty() && !SecretCrypto.isEncrypted(storedPassword)) {
                // Legacy plaintext: re-save encrypted right away.
                saveCredentials(credentials);
            }
            return credentials;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public void clearCredentials() {
        // commit(), not apply(): credential deletion must be flushed to disk
        // before we return, not whenever the async writer gets to it.
        prefs.edit()
                .remove(KEY_CREDS)
                .remove(KEY_CACHED_API_URL)
                .remove(KEY_CACHED_API_JSON)
                .remove(KEY_LAST_DIRECT_URL)
                .commit();
    }

    @Override
    public void saveActiveSession(String nasUrl, String sid) {
        prefs.edit()
                .putString(KEY_ACTIVE_URL, nasUrl)
                .putString(KEY_ACTIVE_SID, encryptSecret(sid))
                .commit();
    }

    @Override
    public void clearActiveSession() {
        prefs.edit()
                .remove(KEY_ACTIVE_URL)
                .remove(KEY_ACTIVE_SID)
                .commit();
    }

    @Override
    public String loadActiveSid(String expectedNasUrl) {
        if (expectedNasUrl == null || expectedNasUrl.isEmpty()) return null;
        String activeUrl = getActiveNasUrl();
        if (!expectedNasUrl.equals(activeUrl)) return null;
        return getActiveSid();
    }

    @Override
    public String loadCachedApiInfo(String nasUrl) {
        if (nasUrl == null || nasUrl.isEmpty()) return null;
        String cachedUrl = prefs.getString(KEY_CACHED_API_URL, null);
        if (!nasUrl.equals(cachedUrl)) return null;
        return prefs.getString(KEY_CACHED_API_JSON, null);
    }

    @Override
    public void saveCachedApiInfo(String nasUrl, String apiInfoJson) {
        if (nasUrl == null || nasUrl.isEmpty() || apiInfoJson == null || apiInfoJson.isEmpty()) {
            return;
        }
        prefs.edit()
                .putString(KEY_CACHED_API_URL, nasUrl)
                .putString(KEY_CACHED_API_JSON, apiInfoJson)
                .apply();
    }

    @Override
    public String loadLastDirectUrl() {
        return prefs.getString(KEY_LAST_DIRECT_URL, null);
    }

    @Override
    public void saveLastDirectUrl(String url) {
        if (url == null || url.isEmpty()) return;
        prefs.edit().putString(KEY_LAST_DIRECT_URL, url).apply();
    }

    public String getActiveNasUrl() {
        return prefs.getString(KEY_ACTIVE_URL, null);
    }

    public String getActiveSid() {
        String stored = prefs.getString(KEY_ACTIVE_SID, null);
        if (stored == null || stored.isEmpty()) return stored;
        String sid = decryptSecret(stored);
        if (sid != null && !SecretCrypto.isEncrypted(stored)) {
            // Legacy plaintext SID: re-save encrypted right away.
            saveActiveSession(getActiveNasUrl(), sid);
        }
        return sid;
    }

    // ── Secret encryption (Keystore-backed AES-GCM) ───────────────

    private String encryptSecret(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) return plaintext;
        try {
            return SecretCrypto.encrypt(getOrCreateKey(), plaintext);
        } catch (Exception e) {
            if (isInvalidKey(e)) {
                // Key invalidated (e.g. lock-screen/keystore reset): drop it
                // and retry once with a fresh key. Values encrypted under the
                // old key are already undecryptable at this point.
                try {
                    deleteKey();
                    return SecretCrypto.encrypt(getOrCreateKey(), plaintext);
                } catch (Exception retryError) {
                    e = retryError;
                }
            }
            // Keystore unavailable: keep the saved login working in this
            // MODE_PRIVATE, backup-excluded file; a later save retries
            // encryption. Never log the value itself.
            Log.w(TAG, "Could not encrypt secret, storing plaintext fallback", e);
            return plaintext;
        }
    }

    /** Returns plaintext, or null if an encrypted value cannot be decrypted. */
    private String decryptSecret(String stored) {
        if (stored == null || stored.isEmpty() || !SecretCrypto.isEncrypted(stored)) {
            return stored;
        }
        try {
            return SecretCrypto.decrypt(getOrCreateKey(), stored);
        } catch (Exception e) {
            Log.w(TAG, "Could not decrypt stored secret (key lost/invalidated?)", e);
            if (isInvalidKey(e)) {
                // Remove the dead key so the next save creates a fresh one
                // instead of falling back to plaintext forever.
                try {
                    deleteKey();
                } catch (Exception ignored) {}
            }
            return null;
        }
    }

    private static boolean isInvalidKey(Throwable e) {
        while (e != null) {
            if (e instanceof java.security.InvalidKeyException) return true;
            e = e.getCause();
        }
        return false;
    }

    private void deleteKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        keyStore.deleteEntry(KEYSTORE_ALIAS);
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
            return (SecretKey) keyStore.getKey(KEYSTORE_ALIAS, null);
        }
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // No user-auth requirement: session restore and the
                // foreground service must work without a lock-screen prompt,
                // and auth-bound keys are invalidated on lock changes.
                .build());
        return generator.generateKey();
    }

    public List<String> getRecentFolders() {
        List<String> list = new ArrayList<>();
        String raw = prefs.getString(KEY_RECENT_FOLDERS, null);
        if (raw == null) return list;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                String path = arr.optString(i, "");
                if (!path.isEmpty()) list.add(path);
            }
        } catch (Exception ignored) {}
        return list;
    }

    public List<String> addRecentFolder(String folderPath) {
        List<String> current = getRecentFolders();
        List<String> updated = new ArrayList<>();
        if (folderPath != null && !folderPath.isEmpty()) {
            updated.add(folderPath);
        }
        for (String existing : current) {
            if (!existing.equals(folderPath) && updated.size() < 5) {
                updated.add(existing);
            }
        }
        JSONArray arr = new JSONArray(updated);
        prefs.edit().putString(KEY_RECENT_FOLDERS, arr.toString()).apply();
        return updated;
    }

    public void updateInteractionTime() {
        prefs.edit().putLong(KEY_LAST_INTERACTION, System.currentTimeMillis()).apply();
    }

    public long getLastInteractionTime() {
        return prefs.getLong(KEY_LAST_INTERACTION, System.currentTimeMillis());
    }

    public JSONObject getLastKnownTasks() {
        String raw = prefs.getString(KEY_LAST_KNOWN_TASKS, null);
        if (raw == null) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public void saveLastKnownTasks(JSONObject tasksMap) {
        if (tasksMap == null) return;
        prefs.edit().putString(KEY_LAST_KNOWN_TASKS, tasksMap.toString()).apply();
    }

    // ── Certificate pins (TOFU) ────────────────────────────────────
    // Stored as a JSON object {host:port: sha256hex}. commit() rather
    // than apply(): a pin must be durable before the connection that
    // created it is trusted, and clearing one is a security decision.

    @Override
    public synchronized String getPin(String hostKey) {
        String pin = loadCertPins().optString(hostKey, "");
        return pin.isEmpty() ? null : pin;
    }

    @Override
    public synchronized void savePin(String hostKey, String fingerprint) {
        try {
            JSONObject pins = loadCertPins();
            pins.put(hostKey, fingerprint);
            prefs.edit().putString(KEY_CERT_PINS, pins.toString()).commit();
        } catch (Exception ignored) {}
    }

    @Override
    public synchronized void clearPin(String hostKey) {
        JSONObject pins = loadCertPins();
        pins.remove(hostKey);
        prefs.edit().putString(KEY_CERT_PINS, pins.toString()).commit();
    }

    /** Recovery path when the exact pinned endpoint is unknown (QuickConnect). */
    public synchronized void clearAllCertPins() {
        prefs.edit().remove(KEY_CERT_PINS).commit();
    }

    private JSONObject loadCertPins() {
        String raw = prefs.getString(KEY_CERT_PINS, null);
        if (raw == null || raw.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
