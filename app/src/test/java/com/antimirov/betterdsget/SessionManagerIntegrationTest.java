package com.antimirov.betterdsget;

import com.antimirov.betterdsget.api.Models.StoredCredentials;
import com.antimirov.betterdsget.api.Models.TaskListResult;
import com.antimirov.betterdsget.api.SessionManager;
import com.antimirov.betterdsget.api.SessionManager.ConnectionState;
import com.antimirov.betterdsget.api.SessionManager.CredentialStore;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Integration tests for {@link SessionManager}:
 * - Auto-reconnect on session timeout (Error 106)
 * - Retry with backoff on transient busy error (Error 117) without logging out
 * - Credential persistence and session restore
 */
public class SessionManagerIntegrationTest {
    private MockWebServer server;
    private InMemoryStore store;
    private SessionManager sessionManager;

    private static class InMemoryStore implements CredentialStore {
        StoredCredentials savedCreds;
        String activeUrl;
        String activeSid;
        String cachedApiUrl;
        String cachedApiJson;
        String lastDirectUrl;

        @Override
        public void saveCredentials(StoredCredentials credentials) {
            this.savedCreds = credentials;
        }

        @Override
        public StoredCredentials loadCredentials() {
            return savedCreds;
        }

        @Override
        public void clearCredentials() {
            savedCreds = null;
            cachedApiUrl = null;
            cachedApiJson = null;
            lastDirectUrl = null;
        }

        @Override
        public void saveActiveSession(String nasUrl, String sid) {
            this.activeUrl = nasUrl;
            this.activeSid = sid;
        }

        @Override
        public void clearActiveSession() {
            this.activeUrl = null;
            this.activeSid = null;
        }

        @Override
        public String loadActiveSid(String expectedNasUrl) {
            return expectedNasUrl != null && expectedNasUrl.equals(activeUrl) ? activeSid : null;
        }

        @Override
        public String loadCachedApiInfo(String nasUrl) {
            return nasUrl != null && nasUrl.equals(cachedApiUrl) ? cachedApiJson : null;
        }

        @Override
        public void saveCachedApiInfo(String nasUrl, String apiInfoJson) {
            this.cachedApiUrl = nasUrl;
            this.cachedApiJson = apiInfoJson;
        }

        @Override
        public String loadLastDirectUrl() {
            return lastDirectUrl;
        }

        @Override
        public void saveLastDirectUrl(String url) {
            this.lastDirectUrl = url;
        }
    }

    private static final String DISCOVERY_BODY = """
            {
              "success": true,
              "data": {
                "SYNO.API.Auth": { "path": "entry.cgi", "minVersion": 1, "maxVersion": 6 },
                "SYNO.DownloadStation.Info": { "path": "DownloadStation/info.cgi", "minVersion": 1, "maxVersion": 2 },
                "SYNO.DownloadStation2.Task": { "path": "entry.cgi", "minVersion": 1, "maxVersion": 2 },
                "SYNO.Core.Desktop.Timeout": { "path": "entry.cgi", "minVersion": 1, "maxVersion": 1 }
              }
            }
            """;

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        store = new InMemoryStore();
        sessionManager = new SessionManager(store);
        sessionManager.setBaseRetryDelayMs(10L); // Fast retries in tests
    }

    @After
    public void tearDown() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true }"));
        sessionManager.disconnect(true);
        server.shutdown();
    }

    @Test
    public void testConnectAndTransparentAutoReloginOnError106() throws Exception {
        String baseUrl = server.url("/").toString().replaceAll("/+$", "");

        // 1. Initial connect: discovery -> login (SID_1) -> DS.getInfo
        server.enqueue(new MockResponse().setResponseCode(200).setBody(DISCOVERY_BODY));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_1\" } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"version\": 3000, \"is_manager\": true } }"));

        sessionManager.connect(baseUrl, "expo", "pass123", null, true, baseUrl);
        assertTrue(sessionManager.isConnected());
        assertEquals("SID_1", sessionManager.getClient().getSid());
        assertNotNull(store.savedCreds);

        // 2. Next operation (listTasks) fails with 106 (Session timeout),
        // triggering auto-relogin -> gets SID_2 -> retries listTasks and succeeds!
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": false, \"error\": { \"code\": 106 } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_2\" } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"version\": 3000 } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(
                "{ \"success\": true, \"data\": { \"total\": 1, \"offset\": 0, \"tasks\": [{ \"id\": \"t1\", \"title\": \"Sample.mkv\", \"status\": \"downloading\" }] } }"
        ));

        TaskListResult result = sessionManager.execute(() ->
                sessionManager.getDs().listTasks(0, 100, Collections.singletonList("transfer"), 5000));

        assertEquals(1, result.tasks.size());
        assertEquals("Sample.mkv", result.tasks.get(0).title);
        assertEquals("SID_2", sessionManager.getClient().getSid());
        assertEquals("SID_2", store.activeSid);
        assertEquals(ConnectionState.CONNECTED, sessionManager.getState());
    }

    @Test
    public void testTransientBusyErrorRetriesWithoutDisconnecting() throws Exception {
        String baseUrl = server.url("/").toString().replaceAll("/+$", "");

        // Connect
        server.enqueue(new MockResponse().setResponseCode(200).setBody(DISCOVERY_BODY));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_A\" } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"version\": 3000 } }"));
        sessionManager.connect(baseUrl, "expo", "pass123", null, true, baseUrl);

        // First call returns 117 (Busy), second call succeeds
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": false, \"error\": { \"code\": 117 } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(
                "{ \"success\": true, \"data\": { \"total\": 0, \"offset\": 0, \"tasks\": [] } }"
        ));

        TaskListResult res = sessionManager.execute(() ->
                sessionManager.getDs().listTasks(0, 50, Collections.emptyList(), 5000));

        assertEquals(0, res.total);
        assertTrue(sessionManager.isConnected());
        assertEquals("SID_A", sessionManager.getClient().getSid());
    }

    /**
     * Regression test for issue #5: the saved concrete endpoint is stale
     * (probe fails), so restore must go straight to QuickConnect candidates
     * instead of hanging on a full login against the stale address.
     */
    @Test
    public void testRestoreFallsBackToQuickConnectWhenSavedEndpointStale() throws Exception {
        String baseUrl = server.url("/").toString().replaceAll("/+$", "");
        store.savedCreds = new StoredCredentials(
                "https://192.0.2.10:5001", "expo", "pass123", "myquickconnect");
        sessionManager.setEndpointProbe(url -> false);
        sessionManager.setQuickConnectCandidateResolver(
                (id, listener) -> Collections.singletonList(baseUrl));

        server.enqueue(new MockResponse().setResponseCode(200).setBody(DISCOVERY_BODY));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_QC\" } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"version\": 3000 } }"));

        assertTrue(sessionManager.tryRestore());
        assertTrue(sessionManager.isConnected());
        assertEquals(baseUrl, store.savedCreds.url);
        assertEquals("myquickconnect", store.savedCreds.originalAddress);
    }

    /**
     * Regression test for issue #5: the first QuickConnect candidate logs in
     * but getInfo drops (NetworkError). Restore must try the next candidate
     * and must not persist the bad candidate as the saved URL.
     */
    @Test
    public void testRestoreTriesNextCandidateWhenGetInfoFails() throws Exception {
        MockWebServer badServer = new MockWebServer();
        badServer.start();
        try {
            String badUrl = badServer.url("/").toString().replaceAll("/+$", "");
            String goodUrl = server.url("/").toString().replaceAll("/+$", "");
            store.savedCreds = new StoredCredentials(
                    "https://192.0.2.10:5001", "expo", "pass123", "myquickconnect");
            sessionManager.setEndpointProbe(url -> false);
            sessionManager.setQuickConnectCandidateResolver(
                    (id, listener) -> Arrays.asList(badUrl, goodUrl));

            // Bad candidate: discovery + login OK, getInfo connection drops.
            badServer.enqueue(new MockResponse().setResponseCode(200).setBody(DISCOVERY_BODY));
            badServer.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_BAD\" } }"));
            badServer.enqueue(new MockResponse().setSocketPolicy(
                    okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START));

            // Good candidate: full discovery + login + getInfo.
            server.enqueue(new MockResponse().setResponseCode(200).setBody(DISCOVERY_BODY));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_GOOD\" } }"));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"version\": 3000 } }"));

            assertTrue(sessionManager.tryRestore());
            assertTrue(sessionManager.isConnected());
            assertEquals("SID_GOOD", sessionManager.getClient().getSid());
            // Only the validated endpoint is persisted.
            assertEquals(goodUrl, store.savedCreds.url);
        } finally {
            badServer.shutdown();
        }
    }

    /** Auth failures must not be retried against every candidate. */
    @Test
    public void testRestoreStopsOnAuthFailure() throws Exception {
        String baseUrl = server.url("/").toString().replaceAll("/+$", "");
        store.savedCreds = new StoredCredentials(
                "https://192.0.2.10:5001", "expo", "wrongpass", "myquickconnect");
        sessionManager.setEndpointProbe(url -> false);
        sessionManager.setQuickConnectCandidateResolver(
                (id, listener) -> Arrays.asList(baseUrl, baseUrl));

        server.enqueue(new MockResponse().setResponseCode(200).setBody(DISCOVERY_BODY));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(
                "{ \"success\": false, \"error\": { \"code\": 400 } }"));

        assertFalse(sessionManager.tryRestore());
        assertFalse(sessionManager.isConnected());
        assertNotNull(sessionManager.getLastRestoreError());
        // Discovery + exactly one login attempt.
        assertEquals(2, server.getRequestCount());
    }

    /**
     * Warm fast-restore: when a saved SID and cached API map exist, tryRestore()
     * validates in 1 single ds.getInfo() request (skipping probe, SYNO.API.Info,
     * and SYNO.API.Auth.login).
     */
    @Test
    public void testFastRestoreReusesValidSidInSingleRequest() throws Exception {
        String baseUrl = server.url("/").toString().replaceAll("/+$", "");

        // Initial connect populates saved creds, active SID, and cached API info.
        server.enqueue(new MockResponse().setResponseCode(200).setBody(DISCOVERY_BODY));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_WARM\" } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"version\": 3000 } }"));
        sessionManager.connect(baseUrl, "expo", "pass123", null, true, "myquickconnect");
        assertNotNull(store.cachedApiJson);
        assertEquals(baseUrl, store.lastDirectUrl);
        int countAfterConnect = server.getRequestCount();

        // Cold start with a brand-new SessionManager backed by the same store.
        SessionManager cold = new SessionManager(store);
        cold.setEndpointProbe(url -> {
            throw new AssertionError("Endpoint probe must not be called when fast-restore succeeds");
        });
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"version\": 3000 } }"));

        assertTrue(cold.tryRestore());
        assertTrue(cold.isConnected());
        assertEquals("SID_WARM", cold.getClient().getSid());
        assertEquals("Warm fast-restore must take exactly 1 HTTP request", 1, server.getRequestCount() - countAfterConnect);
        cold.close();
    }

    /**
     * Expired-SID fast-restore (e.g. after 12h): ds.getInfo() returns error 106,
     * so tryRestore() skips both probe and SYNO.API.Info discovery and re-logs in
     * directly using the cached API map (2 requests total instead of 4).
     */
    @Test
    public void testFastRestoreReloginsDirectlyOnExpiredSidWithoutRediscovery() throws Exception {
        String baseUrl = server.url("/").toString().replaceAll("/+$", "");

        server.enqueue(new MockResponse().setResponseCode(200).setBody(DISCOVERY_BODY));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_OLD\" } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"version\": 3000 } }"));
        sessionManager.connect(baseUrl, "expo", "pass123", null, true, "myquickconnect");
        int countAfterConnect = server.getRequestCount();

        SessionManager cold = new SessionManager(store);
        cold.setEndpointProbe(url -> {
            throw new AssertionError("Endpoint probe must not run when cached SID fast-path reaches NAS");
        });
        // 1. ds.getInfo fails with 106 (session expired after 12h)
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": false, \"error\": { \"code\": 106 } }"));
        // 2. Direct SYNO.API.Auth login returns fresh SID (no SYNO.API.Info call!)
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_FRESH\" } }"));

        assertTrue(cold.tryRestore());
        assertTrue(cold.isConnected());
        assertEquals("SID_FRESH", cold.getClient().getSid());
        assertEquals("SID_FRESH", store.activeSid);
        assertEquals("Expired-SID fast-restore must take exactly 2 HTTP requests", 2, server.getRequestCount() - countAfterConnect);
        cold.close();
    }

    /**
     * Roaming back home: when saved.url is a QuickConnect Relay from mobile data,
     * tryRestore() prefers the remembered direct LAN URL instead of staying stuck
     * on the slow remote relay.
     */
    @Test
    public void testRestoreUpgradesFromRelayBackToLastDirectLanUrl() throws Exception {
        String lanUrl = server.url("/").toString().replaceAll("/+$", "");
        store.savedCreds = new StoredCredentials(
                "https://synr-de7.mybox.direct.quickconnect.to:443", "expo", "pass123", "mybox");
        store.lastDirectUrl = lanUrl;

        sessionManager.setEndpointProbe(url -> lanUrl.equals(url));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(DISCOVERY_BODY));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"sid\": \"SID_LAN\" } }"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ \"success\": true, \"data\": { \"version\": 3000 } }"));

        assertTrue(sessionManager.tryRestore());
        assertTrue(sessionManager.isConnected());
        assertEquals(lanUrl, sessionManager.getClient().getBaseUrl());
        assertEquals(lanUrl, store.savedCreds.url);
    }
}
