package com.antimirov.betterdsget.api;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/**
 * Resolves a Synology QuickConnect ID to the fastest reachable direct HTTP/HTTPS NAS URL,
 * falling back to Synology's QuickConnect Relay tunnel when direct/forwarded ports are unreachable.
 */
public class QuickConnectResolver {
    public interface ProgressListener {
        void onStatus(String status);
    }

    private static final String QUICKCONNECT_API_URL = "https://global.quickconnect.to/Serv.php";
    private static final int DIRECT_PROBE_TIMEOUT_MS = 3000;
    private static final int RELAY_PROBE_TIMEOUT_MS = 6000;

    public static String resolveQuickConnect(String quickConnectId) throws Exception {
        return resolveQuickConnect(quickConnectId, QUICKCONNECT_API_URL, null);
    }

    public static String resolveQuickConnect(String quickConnectId, ProgressListener listener) throws Exception {
        return resolveQuickConnect(quickConnectId, QUICKCONNECT_API_URL, listener, null);
    }

    public static String resolveQuickConnect(String quickConnectId, ProgressListener listener,
                                             CertPinStore pinStore) throws Exception {
        return resolveQuickConnect(quickConnectId, QUICKCONNECT_API_URL, listener, pinStore);
    }

    public static String resolveQuickConnect(String quickConnectId, String relayUrl) throws Exception {
        return resolveQuickConnect(quickConnectId, relayUrl, null, null);
    }

    /**
     * Like {@link #resolveQuickConnect(String, ProgressListener)} but returns every
     * endpoint that answered the probe, in preference order (LAN before WAN/DDNS,
     * HTTPS before HTTP, direct before relay), so callers can fall back to the next
     * candidate when the first one cannot sustain a full login.
     */
    public static List<String> resolveQuickConnectCandidates(String quickConnectId, ProgressListener listener) throws Exception {
        return resolveCandidates(quickConnectId, QUICKCONNECT_API_URL, listener, true, null);
    }

    public static List<String> resolveQuickConnectCandidates(String quickConnectId, ProgressListener listener,
                                                             CertPinStore pinStore) throws Exception {
        return resolveCandidates(quickConnectId, QUICKCONNECT_API_URL, listener, true, pinStore);
    }

    public static String resolveQuickConnect(String quickConnectId, String relayUrl, ProgressListener listener) throws Exception {
        return resolveCandidates(quickConnectId, relayUrl, listener, false, null).get(0);
    }

    public static String resolveQuickConnect(String quickConnectId, String relayUrl, ProgressListener listener,
                                             CertPinStore pinStore) throws Exception {
        return resolveCandidates(quickConnectId, relayUrl, listener, false, pinStore).get(0);
    }

    private static List<String> resolveCandidates(String quickConnectId, String relayUrl,
                                                  ProgressListener listener, boolean collectAll,
                                                  CertPinStore pinStore) throws Exception {
        if (quickConnectId == null || quickConnectId.trim().isEmpty()) {
            throw new IllegalArgumentException("Invalid QuickConnect ID");
        }
        String cleanId = quickConnectId.trim();

        notifyStatus(listener, "Querying QuickConnect server...");
        JSONObject payload = new JSONObject();
        payload.put("version", 1);
        payload.put("command", "get_server_info");
        payload.put("serverID", cleanId);
        payload.put("id", "dsm_portal_https");
        payload.put("get_ca_fingerprints", true);

        JSONObject data = postQuickConnectCommand(relayUrl, payload);

        int errno = data.optInt("errno", -1);
        if (errno != 0) {
            throw new Exception("QuickConnect failed. The ID might be incorrect or the NAS is offline. (Error code: " + errno + ")");
        }

        JSONObject serverInfo = data.optJSONObject("server");
        if (serverInfo == null) {
            throw new Exception("Unexpected QuickConnect response: Missing server data.");
        }
        JSONObject serviceInfo = data.optJSONObject("service");

        // Stage 1: Direct LAN / WAN / DDNS candidates (prefers local LAN when on the same Wi-Fi)
        List<String> directCandidates = extractDirectCandidates(serverInfo, serviceInfo);
        if (!directCandidates.isEmpty()) {
            notifyStatus(listener, "Probing direct LAN / WAN addresses...");
            try {
                return collectAll
                        ? probeUrlsAll(directCandidates, DIRECT_PROBE_TIMEOUT_MS, pinStore)
                        : Collections.singletonList(probeUrls(directCandidates, DIRECT_PROBE_TIMEOUT_MS, pinStore));
            } catch (Exception e) {
                if (SynologyClient.findPinMismatchMessage(e) != null) throw e;
                // Direct/port-forwarded endpoints unreachable — fall through to QuickConnect Relay
            }
        }

        // Stage 2a: Use relay endpoint if already provided in get_server_info
        List<String> relayCandidates = extractRelayCandidates(serviceInfo);
        if (!relayCandidates.isEmpty()) {
            notifyStatus(listener, "Connecting via QuickConnect Relay...");
            try {
                return collectAll
                        ? probeUrlsAll(relayCandidates, RELAY_PROBE_TIMEOUT_MS, pinStore)
                        : Collections.singletonList(probeUrls(relayCandidates, RELAY_PROBE_TIMEOUT_MS, pinStore));
            } catch (Exception e) {
                if (SynologyClient.findPinMismatchMessage(e) != null) throw e;
                // Existing relay endpoint stale or unreachable — request a fresh tunnel below
            }
        }

        // Stage 2b: Request a fresh QuickConnect Relay tunnel via control_host
        notifyStatus(listener, "Requesting QuickConnect Relay tunnel...");
        String tunnelEndpoint = relayUrl;
        if (QUICKCONNECT_API_URL.equals(relayUrl)) {
            JSONObject env = data.optJSONObject("env");
            String controlHost = env != null ? env.optString("control_host", "") : "";
            if (!controlHost.isEmpty()) {
                tunnelEndpoint = "https://" + controlHost + "/Serv.php";
            }
        }

        JSONObject tunnelPayload = new JSONObject();
        tunnelPayload.put("version", 1);
        tunnelPayload.put("command", "request_tunnel");
        tunnelPayload.put("serverID", cleanId);
        tunnelPayload.put("id", "dsm_portal_https");
        tunnelPayload.put("platform", "android");

        try {
            JSONObject tunnelData = postQuickConnectCommand(tunnelEndpoint, tunnelPayload);
            if (tunnelData.optInt("errno", -1) == 0) {
                List<String> freshRelayCandidates = extractRelayCandidates(tunnelData.optJSONObject("service"));
                if (!freshRelayCandidates.isEmpty()) {
                    return collectAll
                            ? probeUrlsAll(freshRelayCandidates, RELAY_PROBE_TIMEOUT_MS, pinStore)
                            : Collections.singletonList(probeUrls(freshRelayCandidates, RELAY_PROBE_TIMEOUT_MS, pinStore));
                }
            }
        } catch (Exception e) {
            if (SynologyClient.findPinMismatchMessage(e) != null) throw e;
            // Fall through to final error message
        }

        throw new Exception("Could not reach the NAS on any of the resolved QuickConnect addresses (direct or relay). Ensure it is powered on and QuickConnect is enabled.");
    }

    private static void notifyStatus(ProgressListener listener, String status) {
        if (listener != null) {
            listener.onStatus(status);
        }
    }

    private static JSONObject postQuickConnectCommand(String endpointUrl, JSONObject payload) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpointUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }
            if (conn.getResponseCode() != 200) {
                throw new Exception("QuickConnect API error: HTTP " + conn.getResponseCode());
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }
            return new JSONObject(sb.toString());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static List<String> extractDirectCandidates(JSONObject serverInfo, JSONObject serviceInfo) {
        // Because we query id="dsm_portal_https", service.port is DSM's HTTPS port (typically 5001)
        // and service.ext_port is the external mapped HTTPS port (0 if port forwarding is disabled).
        int lanHttpsPort = (serviceInfo != null && serviceInfo.optInt("port", 0) > 0)
                ? serviceInfo.optInt("port")
                : 5001;
        int extHttpsPort = (serviceInfo != null && serviceInfo.optInt("ext_port", 0) > 0)
                ? serviceInfo.optInt("ext_port")
                : lanHttpsPort;

        Set<String> candidates = new LinkedHashSet<>();

        JSONArray interfaces = serverInfo.optJSONArray("interface");
        if (interfaces != null) {
            for (int i = 0; i < interfaces.length(); i++) {
                JSONObject iface = interfaces.optJSONObject(i);
                if (iface != null) {
                    addHostCandidates(candidates, iface.optString("ip", ""), lanHttpsPort);
                }
            }
        }

        JSONObject external = serverInfo.optJSONObject("external");
        if (external != null) {
            addHostCandidates(candidates, external.optString("ip", ""), extHttpsPort);
        }

        addHostCandidates(candidates, serverInfo.optString("ddns", ""), extHttpsPort);
        return new ArrayList<>(candidates);
    }

    private static void addHostCandidates(Set<String> candidates, String host, int httpsPort) {
        if (host == null || host.isEmpty() || "null".equalsIgnoreCase(host)) return;
        candidates.add("https://" + host + ":" + httpsPort);
        if (httpsPort != 5000) {
            candidates.add("http://" + host + ":5000");
        }
    }

    public static List<String> extractRelayCandidates(JSONObject serviceInfo) {
        Set<String> candidates = new LinkedHashSet<>();
        if (serviceInfo == null) return new ArrayList<>();
        int relayPort = serviceInfo.optInt("relay_port", 0);
        if (relayPort <= 0) return new ArrayList<>();

        String relayDn = serviceInfo.optString("relay_dn", "");
        if (!relayDn.isEmpty() && !"null".equalsIgnoreCase(relayDn)) {
            candidates.add("https://" + relayDn + ":" + relayPort);
        }
        String relayDual = serviceInfo.optString("relay_dualstack", "");
        if (!relayDual.isEmpty() && !"null".equalsIgnoreCase(relayDual)) {
            candidates.add("https://" + relayDual + ":" + relayPort);
        }
        String relayIp = serviceInfo.optString("relay_ip", "");
        if (!relayIp.isEmpty() && !"null".equalsIgnoreCase(relayIp)) {
            candidates.add("https://" + relayIp + ":" + relayPort);
        }
        return new ArrayList<>(candidates);
    }

    /** Returns true if {@code url} points to a Synology QuickConnect Relay host. */
    public static boolean isRelayUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        try {
            String host = new URL(url.trim()).getHost();
            if (host == null) return false;
            String lower = host.toLowerCase(java.util.Locale.US);
            return lower.endsWith(".quickconnect.to")
                    || lower.endsWith(".quickconnect.cn")
                    || lower.equals("quickconnect.to")
                    || lower.equals("quickconnect.cn");
        } catch (Exception e) {
            return false;
        }
    }

    /** Short reachability probe for a single already-known endpoint. */
    public static boolean isReachable(String url, int timeoutMs) {
        return isReachable(url, timeoutMs, null);
    }

    public static boolean isReachable(String url, int timeoutMs, CertPinStore pinStore) {
        try {
            probeOne(url, timeoutMs, pinStore);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String probeOne(String candidate, int timeoutMs, CertPinStore pinStore) throws Exception {
        String cleanUrl = candidate.replaceAll("/+$", "");
        String pingUrl = cleanUrl + "/webapi/query.cgi?api=SYNO.API.Info&version=1&method=query&query=SYNO.API.Auth";
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(pingUrl).openConnection();
            if (conn instanceof HttpsURLConnection) {
                SynologyClient.configurePinnedHttps((HttpsURLConnection) conn, pinStore);
            }
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject json = new JSONObject(sb.toString());
                if (json.optBoolean("success", false)) {
                    return cleanUrl;
                }
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
        throw new Exception("Probe failed for " + cleanUrl);
    }

    public static String probeUrls(List<String> urls, int timeoutMs) throws Exception {
        return probeUrls(urls, timeoutMs, null);
    }

    public static String probeUrls(List<String> urls, int timeoutMs, CertPinStore pinStore) throws Exception {
        List<String> winners = probeUrlsInternal(urls, timeoutMs, false, pinStore);
        return winners.get(0);
    }

    /**
     * Probes all candidates in parallel and returns every success in the original
     * (preference) order. After the first success it waits only a short grace
     * period for near-simultaneous successes, so the happy path stays fast while
     * still yielding fallbacks.
     */
    public static List<String> probeUrlsAll(List<String> urls, int timeoutMs) throws Exception {
        return probeUrlsAll(urls, timeoutMs, null);
    }

    public static List<String> probeUrlsAll(List<String> urls, int timeoutMs, CertPinStore pinStore) throws Exception {
        return probeUrlsInternal(urls, timeoutMs, true, pinStore);
    }

    private static final long PROBE_GRACE_MS = 750L;

    private static List<String> probeUrlsInternal(List<String> urls, int timeoutMs, boolean collectAll,
                                                  CertPinStore pinStore) throws Exception {
        if (urls == null || urls.isEmpty()) {
            throw new Exception("No URLs to probe.");
        }
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(urls.size(), 8));
        CompletionService<String> completionService = new ExecutorCompletionService<>(executor);
        List<Future<String>> futures = new ArrayList<>();
        Map<String, Integer> preference = new ConcurrentHashMap<>();
        for (int i = 0; i < urls.size(); i++) {
            preference.put(urls.get(i).replaceAll("/+$", ""), i);
        }

        try {
            for (String candidate : urls) {
                futures.add(completionService.submit(() -> probeOne(candidate, timeoutMs, pinStore)));
            }

            List<String> successes = new ArrayList<>();
            String pinMismatch = null;
            long deadline = System.currentTimeMillis() + timeoutMs;
            for (int i = 0; i < urls.size(); i++) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                Future<String> completed = completionService.poll(remaining, TimeUnit.MILLISECONDS);
                if (completed == null) break;
                try {
                    String winner = completed.get();
                    if (winner != null) {
                        successes.add(winner);
                        if (!collectAll) {
                            return successes;
                        }
                        if (successes.size() == 1) {
                            // Collect near-simultaneous fallbacks, then stop waiting
                            // on black-holed candidates.
                            deadline = Math.min(deadline, System.currentTimeMillis() + PROBE_GRACE_MS);
                        }
                    }
                } catch (Exception e) {
                    String mismatch = SynologyClient.findPinMismatchMessage(e);
                    if (mismatch != null) {
                        pinMismatch = mismatch;
                    }
                    // Try next completed probe
                }
            }
            if (pinMismatch != null) {
                // A changed certificate must surface (recovery dialog), never
                // silently downgrade to a cleartext candidate. HTTPS successes
                // on other endpoints remain usable; drop cleartext ones.
                successes.removeIf(u -> !u.toLowerCase(java.util.Locale.US).startsWith("https://"));
                if (successes.isEmpty()) {
                    throw new Exception(pinMismatch);
                }
            }
            if (successes.isEmpty()) {
                throw new Exception("Could not reach the NAS on any of the resolved QuickConnect addresses. Ensure it is powered on and accessible.");
            }
            successes.sort((a, b) -> Integer.compare(
                    preference.getOrDefault(a, Integer.MAX_VALUE),
                    preference.getOrDefault(b, Integer.MAX_VALUE)));
            return successes;
        } finally {
            for (Future<String> f : futures) {
                f.cancel(true);
            }
            executor.shutdownNow();
        }
    }
}
