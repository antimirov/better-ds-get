package com.antimirov.betterdsget.api;

import com.antimirov.betterdsget.api.Models.ApiInfo;
import com.antimirov.betterdsget.api.Models.LoginResult;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Core HTTP/JSON API client for Synology DSM Web API.
 *
 * Improvements over both the original DS Get app and the React Native bridge:
 * - TLS that accepts self-signed NAS certificates via trust-on-first-use
 *   certificate pinning (see {@link CertPinning}), not trust-all
 * - Exact byte-ordered multipart builder in pure Java (zero base64 temp-file workarounds)
 * - Isolated per-request connections tracked in a thread-safe Set so background polling
 *   never clobbers in-flight search or UI requests
 */
public class SynologyClient {
    private static final String SESSION_NAME = "DownloadStation";
    private static final int DEFAULT_TIMEOUT_MS = 15000;
    /** Only the Synology WebAPIs this client uses — ~1.5 KB instead of ~100 KB for query=all. */
    static final String REQUIRED_APIS_QUERY = String.join(",",
            "SYNO.API.Auth",
            "SYNO.Core.Desktop.Timeout",
            "SYNO.Core.File",
            "SYNO.FileStation.List",
            "SYNO.DownloadStation.Info",
            "SYNO.DownloadStation.Statistic",
            "SYNO.DownloadStation.Task",
            "SYNO.DownloadStation.BTSearch",
            "SYNO.DownloadStation2.Task",
            "SYNO.DownloadStation2.Task.List",
            "SYNO.DownloadStation2.Task.List.Polling",
            "SYNO.DownloadStation2.Task.BT.File",
            "SYNO.DownloadStation2.Task.create",
            "SYNO.DownloadStation2.Settings.Location",
            "SYNO.DownloadStation2.Settings.BT",
            "SYNO.DownloadStation2.Settings.BTSearch"
    );
    private static final int MAX_CACHED_SSL_FACTORIES = 16;
    private static final Map<String, PinnedSslConfig> SSL_FACTORY_CACHE = new ConcurrentHashMap<>();
    private static volatile X509TrustManager cachedPlatformTrustManager;

    private static final class PinnedSslConfig {
        final SSLSocketFactory factory;
        final HostnameVerifier hostnameVerifier;

        PinnedSslConfig(SSLSocketFactory factory, HostnameVerifier hostnameVerifier) {
            this.factory = factory;
            this.hostnameVerifier = hostnameVerifier;
        }
    }
    private volatile CertPinStore certPinStore;
    private volatile String baseUrl = "";
    private volatile String sid = null;
    private volatile int defaultTimeoutMs = DEFAULT_TIMEOUT_MS;
    private volatile boolean apisDiscovered = false;
    private final Map<String, ApiInfo> knownApis = new ConcurrentHashMap<>();
    private final Set<HttpURLConnection> activeConnections = ConcurrentHashMap.newKeySet();

    public SynologyClient(String baseUrl) {
        setBaseUrl(baseUrl);
    }

    public void setBaseUrl(String url) {
        String normalized = url != null ? url.trim().replaceAll("/+$", "") : "";
        if (!normalized.equals(this.baseUrl)) {
            // A different endpoint is a different NAS (or a different route to it):
            // the old session and API discovery must not leak across endpoints.
            this.sid = null;
            this.apisDiscovered = false;
            this.knownApis.clear();
        }
        this.baseUrl = normalized;
    }

    public int getDefaultTimeoutMs() {
        return defaultTimeoutMs;
    }

    /** Per-request connect/read timeout for discovery, login and default requests. */
    public void setDefaultTimeoutMs(int timeoutMs) {
        this.defaultTimeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    /** Store for TOFU certificate pins; may be null (pins not persisted). */
    public void setCertPinStore(CertPinStore certPinStore) {
        this.certPinStore = certPinStore;
    }

    public CertPinStore getCertPinStore() {
        return certPinStore;
    }

    public boolean isHttps() {
        return baseUrl.toLowerCase(Locale.US).startsWith("https://");
    }

    public boolean isAuthenticated() {
        return sid != null && !sid.isEmpty();
    }

    public String getSid() {
        return sid;
    }

    public void setSession(String sid) {
        this.sid = sid;
    }

    public void clearCachedApis() {
        this.apisDiscovered = false;
        this.knownApis.clear();
    }

    public boolean isApisDiscovered() {
        return apisDiscovered && !knownApis.isEmpty();
    }

    public List<String> getKnownApiNames() {
        return new ArrayList<>(knownApis.keySet());
    }

    public ApiInfo getApiInfo(String apiName) {
        return knownApis.get(apiName);
    }

    public boolean isApiSupported(String apiName, int version) {
        ApiInfo info = knownApis.get(apiName);
        if (info == null) return false;
        return version >= info.minVersion && version <= info.maxVersion;
    }

    public boolean supportsDS2() {
        return knownApis.containsKey("SYNO.DownloadStation2.Task");
    }

    // ── API Discovery ──────────────────────────────────────────────

    public Map<String, ApiInfo> discoverApis() throws SynologyError, NetworkError {
        String url = baseUrl + "/webapi/query.cgi?api=SYNO.API.Info&version=1&method=query&query="
                + urlEncode(REQUIRED_APIS_QUERY);
        HttpResult http = executeHttp(url, "GET", null, null, defaultTimeoutMs);
        JSONObject json = parseJson(http);

        if (!json.optBoolean("success", false)) {
            JSONObject errObj = json.optJSONObject("error");
            int code = errObj != null ? errObj.optInt("code", -1) : -1;
            throw new SynologyError("API discovery failed", code, "SYNO.API.Info", null);
        }

        JSONObject data = json.optJSONObject("data");
        Map<String, ApiInfo> discovered = parseApiInfoMap(data);
        knownApis.clear();
        knownApis.putAll(discovered);
        apisDiscovered = true;
        return new ConcurrentHashMap<>(knownApis);
    }

    /** Serializes the discovered API map to a compact JSON object for disk caching. */
    public String exportKnownApisJson() {
        if (!apisDiscovered || knownApis.isEmpty()) return null;
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, ApiInfo> entry : knownApis.entrySet()) {
                ApiInfo info = entry.getValue();
                if (info == null) continue;
                JSONObject obj = new JSONObject();
                obj.put("path", info.path);
                obj.put("minVersion", info.minVersion);
                obj.put("maxVersion", info.maxVersion);
                root.put(entry.getKey(), obj);
            }
            return root.toString();
        } catch (JSONException e) {
            return null;
        }
    }

    /** Restores a previously cached API map so cold start can skip SYNO.API.Info discovery. */
    public boolean loadKnownApisFromJson(String json) {
        if (json == null || json.isEmpty()) return false;
        try {
            JSONObject data = new JSONObject(json);
            Map<String, ApiInfo> parsed = parseApiInfoMap(data);
            if (!parsed.containsKey("SYNO.API.Auth") || !parsed.containsKey("SYNO.DownloadStation.Info")) {
                return false;
            }
            knownApis.clear();
            knownApis.putAll(parsed);
            apisDiscovered = true;
            return true;
        } catch (JSONException e) {
            return false;
        }
    }

    private static Map<String, ApiInfo> parseApiInfoMap(JSONObject data) {
        Map<String, ApiInfo> parsed = new ConcurrentHashMap<>();
        if (data == null) return parsed;
        Iterator<String> keys = data.keys();
        while (keys.hasNext()) {
            String name = keys.next();
            JSONObject info = data.optJSONObject(name);
            if (info != null) {
                parsed.put(name, new ApiInfo(
                        info.optString("path", "query.cgi"),
                        info.optInt("minVersion", 1),
                        info.optInt("maxVersion", 1)
                ));
            }
        }
        return parsed;
    }

    // ── Authentication ──────────────────────────────────────────────

    public LoginResult login(String account, String password, String otp, String deviceName, String deviceId)
            throws SynologyError, NetworkError {
        if (!apisDiscovered || knownApis.isEmpty()) {
            discoverApis();
        }

        ApiInfo authInfo = getApiInfo("SYNO.API.Auth");
        if (authInfo == null) {
            throw new SynologyError("SYNO.API.Auth not found on this NAS", -1);
        }

        int authVersion = Math.min(authInfo.maxVersion, 6);

        // A fresh login must not carry the previous session id: DSM can reject
        // or confuse a login that presents a stale/interrupted _sid.
        this.sid = null;

        Map<String, String> params = new LinkedHashMap<>();
        params.put("account", account);
        params.put("passwd", password);
        params.put("session", SESSION_NAME);
        params.put("format", "sid");

        if (otp != null && !otp.trim().isEmpty() && authVersion >= 5) {
            params.put("otp_code", otp.trim());
        }
        if (deviceName != null && !deviceName.isEmpty() && authVersion >= 6) {
            params.put("device_name", deviceName);
            params.put("enable_device_token", "yes");
        }
        if (deviceId != null && !deviceId.isEmpty() && authVersion >= 6) {
            params.put("device_id", deviceId);
        }

        JSONObject result = request("SYNO.API.Auth", "login", authVersion, params);
        String returnedSid = result.optString("sid", "");
        if (returnedSid.isEmpty() && result.optJSONObject("data") != null) {
            returnedSid = result.optJSONObject("data").optString("sid", "");
        }
        if (returnedSid.isEmpty()) {
            throw new SynologyError("Login succeeded but no SID returned", -1, "SYNO.API.Auth", null);
        }

        this.sid = returnedSid;
        String retDeviceId = result.optString("device_id", "");
        boolean isAdmin = result.optBoolean("is_admin", false);
        return new LoginResult(returnedSid, retDeviceId, isAdmin);
    }

    public void logout() {
        if (sid == null) return;
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("session", SESSION_NAME);
            request("SYNO.API.Auth", "logout", 1, params);
        } catch (Exception ignored) {
            // Best-effort logout
        } finally {
            sid = null;
        }
    }

    public boolean testSession() throws NetworkError {
        if (sid == null || sid.isEmpty()) return false;
        try {
            if (isApiSupported("SYNO.Core.Desktop.Timeout", 1)) {
                request("SYNO.Core.Desktop.Timeout", "check", 1, new LinkedHashMap<>());
            } else {
                Map<String, String> params = new LinkedHashMap<>();
                params.put("query", "SYNO.API.Auth");
                request("SYNO.API.Info", "query", 1, params);
            }
            return true;
        } catch (SynologyError e) {
            if (e.isSessionError()) {
                return false;
            }
            return true;
        }
    }

    // ── Generic Request ──────────────────────────────────────────────

    public JSONObject request(String apiName, String method, int version, Map<String, String> params)
            throws SynologyError, NetworkError {
        return request(apiName, method, version, params, defaultTimeoutMs);
    }

    public JSONObject request(String apiName, String method, int version, Map<String, String> params, int timeoutMs)
            throws SynologyError, NetworkError {
        ApiInfo apiInfo = knownApis.get(apiName);
        if (apiInfo == null && !"SYNO.API.Info".equals(apiName)) {
            throw new SynologyError("Unknown API: " + apiName + ". Have you called discoverApis()?", -1, apiName, null);
        }

        String cgiPath = apiInfo != null ? apiInfo.path : "query.cgi";
        String url = baseUrl + "/webapi/" + cgiPath;

        StringBuilder formBody = new StringBuilder();
        appendFormParam(formBody, "api", apiName);
        appendFormParam(formBody, "method", method);
        appendFormParam(formBody, "version", String.valueOf(version));

        if (sid != null && !sid.isEmpty()) {
            appendFormParam(formBody, "_sid", sid);
        }

        if (params != null) {
            for (Map.Entry<String, String> entry : params.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    appendFormParam(formBody, entry.getKey(), entry.getValue());
                }
            }
        }

        byte[] bodyBytes = formBody.toString().getBytes(StandardCharsets.UTF_8);
        HttpResult http = executeHttp(
                url,
                "POST",
                "application/x-www-form-urlencoded; charset=UTF-8",
                bodyBytes,
                timeoutMs > 0 ? timeoutMs : defaultTimeoutMs
        );

        JSONObject json = parseJson(http);
        if (!json.optBoolean("success", false)) {
            JSONObject err = json.optJSONObject("error");
            int code = err != null ? err.optInt("code", -1) : -1;
            Object details = err != null ? err.opt("errors") : null;
            throw SynologyError.fromCode(code, apiName, details);
        }

        JSONObject data = json.optJSONObject("data");
        return data != null ? data : json;
    }

    /**
     * Executes a strict byte-ordered multipart upload (required by SYNO.DownloadStation2.Task.create v2
     * where the 'torrent' file field MUST come after 'api', 'version', 'method', and 'size').
     */
    public JSONObject requestMultipart(
            String apiName,
            String method,
            int version,
            LinkedHashMap<String, String> orderedParams,
            String fileFieldName,
            String fileName,
            String mimeType,
            byte[] fileBytes
    ) throws SynologyError, NetworkError {
        ApiInfo apiInfo = knownApis.get(apiName);
        if (apiInfo == null) {
            throw new SynologyError("Unknown API: " + apiName, -1, apiName, null);
        }

        String uploadUrl = baseUrl + "/webapi/" + apiInfo.path;
        if (sid != null && !sid.isEmpty()) {
            uploadUrl += "?_sid=" + urlEncode(sid);
        }

        byte[] multipartBody = buildOrderedMultipartBody(
                apiName,
                method,
                version,
                orderedParams,
                fileFieldName,
                fileName != null ? fileName : "upload.torrent",
                mimeType != null ? mimeType : "application/x-bittorrent",
                fileBytes != null ? fileBytes : new byte[0]
        );

        HttpResult http = executeHttp(
                uploadUrl,
                "POST",
                "multipart/form-data; boundary=" + MULTIPART_BOUNDARY,
                multipartBody,
                30000
        );

        JSONObject json = parseJson(http);
        if (!json.optBoolean("success", false)) {
            JSONObject err = json.optJSONObject("error");
            int code = err != null ? err.optInt("code", -1) : -1;
            Object details = err != null ? err.opt("errors") : null;
            throw SynologyError.fromCode(code, apiName, details);
        }

        JSONObject data = json.optJSONObject("data");
        return data != null ? data : json;
    }

    public static final String MULTIPART_BOUNDARY = "----WebKitFormBoundary7MA4YWxkTrZu0gW";

    public static byte[] buildOrderedMultipartBody(
            String apiName,
            String method,
            int version,
            LinkedHashMap<String, String> orderedParams,
            String fileFieldName,
            String fileName,
            String mimeType,
            byte[] fileBytes
    ) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            StringBuilder textPart = new StringBuilder();

            LinkedHashMap<String, String> allTextFields = new LinkedHashMap<>();
            allTextFields.put("api", apiName);
            allTextFields.put("version", String.valueOf(version));
            allTextFields.put("method", method);
            if (orderedParams != null) {
                allTextFields.putAll(orderedParams);
            }

            for (Map.Entry<String, String> entry : allTextFields.entrySet()) {
                if (entry.getValue() != null) {
                    textPart.append("--").append(MULTIPART_BOUNDARY).append("\r\n");
                    textPart.append("Content-Disposition: form-data; name=\"").append(entry.getKey()).append("\"\r\n\r\n");
                    textPart.append(entry.getValue()).append("\r\n");
                }
            }

            textPart.append("--").append(MULTIPART_BOUNDARY).append("\r\n");
            textPart.append("Content-Disposition: form-data; name=\"")
                    .append(fileFieldName)
                    .append("\"; filename=\"")
                    .append(fileName)
                    .append("\"\r\n");
            textPart.append("Content-Type: ").append(mimeType).append("\r\n\r\n");

            out.write(textPart.toString().getBytes(StandardCharsets.UTF_8));
            out.write(fileBytes);
            out.write(("\r\n--" + MULTIPART_BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
            return out.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException("Failed to build multipart body", e);
        }
    }

    public void abortAll() {
        for (HttpURLConnection conn : activeConnections) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {}
        }
        activeConnections.clear();
    }

    public int getActiveConnectionCount() {
        return activeConnections.size();
    }

    // ── Internal HTTP & JSON Helpers ───────────────────────────────

    private static class HttpResult {
        final int statusCode;
        final String body;
        final String url;

        HttpResult(int statusCode, String body, String url) {
            this.statusCode = statusCode;
            this.body = body;
            this.url = url;
        }
    }

    private HttpResult executeHttp(String urlStr, String method, String contentType, byte[] body, int timeoutMs)
            throws NetworkError {
        HttpURLConnection conn = null;
        boolean failed = false;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            if (conn instanceof HttpsURLConnection) {
                configurePinnedHttps((HttpsURLConnection) conn, certPinStore);
            }

            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");

            activeConnections.add(conn);

            if (body != null && ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method))) {
                conn.setDoOutput(true);
                if (contentType != null) {
                    conn.setRequestProperty("Content-Type", contentType);
                }
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                    os.flush();
                }
            }

            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String responseText = readStream(stream);
            return new HttpResult(status, responseText, urlStr);
        } catch (SocketTimeoutException e) {
            failed = true;
            throw new NetworkError("Request timed out", NetworkError.Category.TIMEOUT, e);
        } catch (IOException e) {
            failed = true;
            String pinError = findPinMismatchMessage(e);
            if (pinError != null) {
                throw new NetworkError(pinError, NetworkError.Category.NETWORK, e);
            }
            String msg = e.getMessage() != null ? e.getMessage() : "Network error";
            if (msg.toLowerCase(Locale.US).contains("timed out") || msg.toLowerCase(Locale.US).contains("timeout")) {
                throw new NetworkError("Request timed out", NetworkError.Category.TIMEOUT, e);
            }
            throw new NetworkError(msg, NetworkError.Category.NETWORK, e);
        } finally {
            if (conn != null) {
                activeConnections.remove(conn);
                // Only tear down the socket on failure; closing the response stream
                // on a clean response returns the connection to the HTTP keep-alive pool.
                if (failed) {
                    conn.disconnect();
                }
            }
        }
    }

    private JSONObject parseJson(HttpResult http) throws SynologyError {
        String text = http.body != null ? http.body.trim() : "";
        try {
            if (text.isEmpty()) {
                throw new JSONException("Empty response body");
            }
            return new JSONObject(text);
        } catch (JSONException e) {
            String lower = text.toLowerCase(Locale.US);
            if (lower.contains("400 bad request")) {
                throw new SynologyError(
                        "400 Bad Request: You might be sending an HTTP request to an HTTPS port (5001). Try using https:// or port 5000.",
                        -1
                );
            }
            if (http.statusCode == 504 || lower.contains("gateway time-out")) {
                throw new SynologyError(
                        "504 Gateway Time-out: NAS search engine took too long to respond.",
                        -1
                );
            }
            String preview = text.length() > 40 ? text.substring(0, 40) : text;
            throw new SynologyError(
                    "Server returned non-JSON response (HTTP " + http.statusCode + "). Response start: " + preview,
                    -1
            );
        }
    }

    private static String readStream(InputStream in) throws IOException {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = reader.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }

    private static void appendFormParam(StringBuilder sb, String key, String value) {
        if (sb.length() > 0) sb.append('&');
        sb.append(urlEncode(key)).append('=').append(urlEncode(value));
    }

    private static String urlEncode(String val) {
        String safeVal = val != null ? val : "";
        try {
            return URLEncoder.encode(safeVal, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 encoding not supported", e);
        }
    }

    /**
     * Installs the pinning TLS configuration on a connection: platform
     * validation first, TOFU certificate pinning for self-signed /
     * name-mismatched NAS certificates (see {@link CertPinning}).
     *
     * The hostname verifier delegates to the platform default verifier first,
     * and falls back to verifying that the peer leaf certificate's SHA-256
     * fingerprint matches the pin accepted for this {@code host:port} (so
     * LAN-IP and QuickConnect certs still work without an unconditional
     * trust-all verifier).
     */
    public static void configurePinnedHttps(HttpsURLConnection https, CertPinStore pinStore) {
        if (https == null) return;
        URL url = https.getURL();
        String host = url != null ? url.getHost() : "";
        int port = url != null && url.getPort() > 0 ? url.getPort() : 443;
        String hostKey = CertPinning.hostKey(host, port);
        PinnedSslConfig config = getOrCreatePinnedSslConfig(hostKey, host, pinStore);
        if (config != null) {
            https.setSSLSocketFactory(config.factory);
            https.setHostnameVerifier(config.hostnameVerifier);
        } else {
            https.setHostnameVerifier(createPinningHostnameVerifier(hostKey, pinStore, null));
        }
    }

    /**
     * Hostname verifier paired with {@link #createPinningTrustManager}: accepts
     * when the platform default verifier accepts, when the leaf certificate's
     * SAN/CN matches {@code hostname}, or when the peer leaf certificate's
     * SHA-256 fingerprint matches the pin stored/accepted for {@code hostKey}.
     */
    public static HostnameVerifier createPinningHostnameVerifier(
            String hostKey,
            CertPinStore pinStore,
            AtomicReference<String> sessionAcceptedPin) {
        final HostnameVerifier defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
        return (String hostname, SSLSession session) -> {
            if (hostname == null || hostname.isEmpty() || session == null) {
                return false;
            }
            if (defaultVerifier != null && defaultVerifier.verify(hostname, session)) {
                return true;
            }
            try {
                Certificate[] peers = session.getPeerCertificates();
                if (peers == null || peers.length == 0 || !(peers[0] instanceof X509Certificate)) {
                    return false;
                }
                X509Certificate leaf = (X509Certificate) peers[0];
                if (CertPinning.hostnameMatches(hostname, leaf)) {
                    return true;
                }
                String actualFp = CertPinning.fingerprint(leaf);
                String storedPin = pinStore != null ? pinStore.getPin(hostKey) : null;
                if (storedPin != null && !storedPin.trim().isEmpty()
                        && CertPinning.normalizeFingerprint(storedPin).equals(actualFp)) {
                    return true;
                }
                String sessionPin = sessionAcceptedPin != null ? sessionAcceptedPin.get() : null;
                return sessionPin != null && !sessionPin.isEmpty()
                        && CertPinning.normalizeFingerprint(sessionPin).equals(actualFp);
            } catch (Exception e) {
                return false;
            }
        };
    }

    /**
     * Reuses one SSLSocketFactory per (hostKey, pinStore) so Android's
     * HttpURLConnection pool can reuse keep-alive sockets and TLS sessions
     * instead of reloading the system CA store and performing a full TLS
     * handshake on every request. The underlying TrustManager reads
     * {@code pinStore.getPin(hostKey)} dynamically on each handshake.
     */
    static SSLSocketFactory getOrCreatePinnedSslFactory(String hostKey, String host,
                                                        CertPinStore pinStore) {
        PinnedSslConfig config = getOrCreatePinnedSslConfig(hostKey, host, pinStore);
        return config != null ? config.factory : null;
    }

    private static PinnedSslConfig getOrCreatePinnedSslConfig(String hostKey, String host,
                                                              CertPinStore pinStore) {
        String cacheKey = hostKey + "#" + System.identityHashCode(pinStore);
        PinnedSslConfig cached = SSL_FACTORY_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        PinnedSslConfig created = createPinnedSslConfig(hostKey, host, pinStore);
        if (created != null) {
            if (SSL_FACTORY_CACHE.size() >= MAX_CACHED_SSL_FACTORIES) {
                SSL_FACTORY_CACHE.clear();
            }
            PinnedSslConfig existing = SSL_FACTORY_CACHE.putIfAbsent(cacheKey, created);
            return existing != null ? existing : created;
        }
        return null;
    }

    private static PinnedSslConfig createPinnedSslConfig(String hostKey, String host,
                                                         CertPinStore pinStore) {
        try {
            X509TrustManager platform = platformTrustManager();
            AtomicReference<String> lastAccepted = new AtomicReference<>();
            TrustManager[] managers = new TrustManager[]{
                    createPinningTrustManager(hostKey, host, pinStore, platform, lastAccepted)
            };
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, managers, new SecureRandom());
            HostnameVerifier verifier = createPinningHostnameVerifier(hostKey, pinStore, lastAccepted);
            return new PinnedSslConfig(sslContext.getSocketFactory(), verifier);
        } catch (Exception e) {
            return null;
        }
    }

    static X509TrustManager platformTrustManager() throws Exception {
        X509TrustManager cached = cachedPlatformTrustManager;
        if (cached != null) {
            return cached;
        }
        TrustManagerFactory factory =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager) {
                cachedPlatformTrustManager = (X509TrustManager) manager;
                return cachedPlatformTrustManager;
            }
        }
        throw new IllegalStateException("No platform X509TrustManager");
    }

    /**
     * Trust manager implementing the {@link CertPinning} policy for one
     * endpoint. Package-visible for unit tests with a fake platform
     * trust manager.
     */
    public static X509TrustManager createPinningTrustManager(String hostKey, String host,
                                                      CertPinStore pinStore,
                                                      X509TrustManager platform) {
        return createPinningTrustManager(hostKey, host, pinStore, platform, null);
    }

    static X509TrustManager createPinningTrustManager(String hostKey, String host,
                                                      CertPinStore pinStore,
                                                      X509TrustManager platform,
                                                      AtomicReference<String> lastAcceptedOut) {
        return new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                platform.checkClientTrusted(chain, authType);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("Empty certificate chain for " + hostKey);
                }
                boolean platformValid;
                try {
                    platform.checkServerTrusted(chain, authType);
                    platformValid = CertPinning.hostnameMatches(host, chain[0]);
                } catch (CertificateException e) {
                    platformValid = false;
                }
                String fingerprint = CertPinning.fingerprint(chain[0]);
                String storedPin = pinStore != null ? pinStore.getPin(hostKey) : null;
                switch (CertPinning.decide(platformValid, storedPin, fingerprint)) {
                    case ACCEPT_PLATFORM:
                    case ACCEPT_PINNED:
                        if (lastAcceptedOut != null) {
                            lastAcceptedOut.set(fingerprint);
                        }
                        return;
                    case ACCEPT_TOFU_SAVE:
                        if (pinStore != null) {
                            pinStore.savePin(hostKey, fingerprint);
                        }
                        if (lastAcceptedOut != null) {
                            lastAcceptedOut.set(fingerprint);
                        }
                        return;
                    default:
                        throw new CertificateException(
                                "Certificate pin mismatch for " + hostKey
                                        + ": the NAS presented a different certificate than the one "
                                        + "previously trusted. If you renewed the NAS certificate, "
                                        + "use 'Trust new certificate' on the login screen; "
                                        + "otherwise this may be a man-in-the-middle attack.");
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return platform.getAcceptedIssuers();
            }
        };
    }

    /** Finds a pin-mismatch message anywhere in an exception cause chain. */
    public static String findPinMismatchMessage(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg != null && msg.contains("Certificate pin mismatch")) {
                return msg;
            }
        }
        return null;
    }
}
