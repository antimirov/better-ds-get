package com.antimirov.betterdsget.api;

import com.antimirov.betterdsget.api.Models.ConnectionInfo;
import com.antimirov.betterdsget.api.Models.LoginResult;
import com.antimirov.betterdsget.api.Models.StoredCredentials;
import com.antimirov.betterdsget.util.FormatUtils;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the Synology session alive and handles transparent auto-reconnection.
 *
 * Key guarantees:
 * - Periodic keepalive heartbeat (every 2 minutes by default) via SYNO.Core.Desktop.Timeout
 * - Auto-reconnects on session timeout (106/107/119) using stored credentials
 * - Retries transient network errors with exponential backoff without logging the user out
 * - Pluggable {@link CredentialStore} so unit/integration tests can run on the JVM without Android Context
 */
public class SessionManager {
    public enum ConnectionState {
        DISCONNECTED,
        CONNECTING,
        RESOLVING_QC,
        AUTHORIZING,
        FETCHING_INFO,
        CONNECTED,
        RECONNECTING,
        ERROR
    }

    public interface CredentialStore {
        void saveCredentials(StoredCredentials credentials);
        StoredCredentials loadCredentials();
        void clearCredentials();
        void saveActiveSession(String nasUrl, String sid);
        void clearActiveSession();
    }

    public interface StateListener {
        void onStateChanged(ConnectionState newState, ConnectionState previousState, Exception error);
    }

    /** Resolves a QuickConnect ID to ordered reachable candidate URLs. */
    public interface QuickConnectCandidateResolver {
        List<String> resolve(String quickConnectId, QuickConnectResolver.ProgressListener listener) throws Exception;
    }

    /** Short reachability check for an already-known endpoint. */
    public interface EndpointProbe {
        boolean isReachable(String url);
    }

    /** Per-request timeout while restoring: candidates were just probed, so a
     *  long stall means this endpoint is bad — fail over instead of hanging. */
    static final int RESTORE_TIMEOUT_MS = 8000;
    static final int SAVED_ENDPOINT_PROBE_TIMEOUT_MS = 2500;
    static final int MAX_RESTORE_CANDIDATES = 4;

    private final SynologyClient client;
    private final CredentialStore store;
    private volatile DownloadStation ds;
    private volatile ConnectionState state = ConnectionState.DISCONNECTED;
    private volatile StoredCredentials credentials;
    private volatile String originalAddress = "";
    private volatile int reconnectAttempt = 0;
    private int maxReconnectAttempts = 3;
    private long keepaliveIntervalMs = 2 * 60 * 1000L;
    private long baseRetryDelayMs = 1000L;

    private volatile QuickConnectCandidateResolver quickConnectResolver;
    private volatile EndpointProbe endpointProbe;
    private volatile String lastRestoreError = null;

    private final List<StateListener> listeners = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService keepaliveExecutor;
    private ScheduledFuture<?> keepaliveFuture;

    public SessionManager(CredentialStore store) {
        this(new SynologyClient(""), store);
    }

    public SessionManager(SynologyClient client, CredentialStore store) {
        this.client = client;
        this.store = store;
        if (store instanceof CertPinStore) {
            client.setCertPinStore((CertPinStore) store);
        }
        // Default resolution/probing thread the same pin store through
        // QuickConnect candidate probes as the client uses for login.
        this.quickConnectResolver = (id, listener) ->
                QuickConnectResolver.resolveQuickConnectCandidates(
                        id, listener, client.getCertPinStore());
        this.endpointProbe = url -> QuickConnectResolver.isReachable(
                url, SAVED_ENDPOINT_PROBE_TIMEOUT_MS, client.getCertPinStore());
    }

    public SynologyClient getClient() {
        return client;
    }

    public DownloadStation getDs() {
        return ds;
    }

    public ConnectionState getState() {
        return state;
    }

    public boolean isConnected() {
        return state == ConnectionState.CONNECTED;
    }

    public StoredCredentials getCredentials() {
        return credentials;
    }

    public ConnectionInfo getConnectionInfo() {
        String orig = originalAddress != null ? originalAddress : "";
        boolean isQc = FormatUtils.isQuickConnectId(orig);
        return new ConnectionInfo(
                client.getBaseUrl(),
                orig,
                client.isHttps(),
                client.getSid(),
                isQc
        );
    }

    /** Test hook: replace QuickConnect resolution. */
    public void setQuickConnectCandidateResolver(QuickConnectCandidateResolver resolver) {
        if (resolver != null) this.quickConnectResolver = resolver;
    }

    /** Test hook: replace the saved-endpoint reachability probe. */
    public void setEndpointProbe(EndpointProbe probe) {
        if (probe != null) this.endpointProbe = probe;
    }

    /** Why the last {@link #tryRestore} failed, for display on the Login screen. */
    public String getLastRestoreError() {
        return lastRestoreError;
    }

    public void setBaseRetryDelayMs(long baseRetryDelayMs) {
        this.baseRetryDelayMs = Math.max(10L, baseRetryDelayMs);
    }

    public void addStateListener(StateListener listener) {
        if (listener != null) listeners.add(listener);
    }

    public void removeStateListener(StateListener listener) {
        listeners.remove(listener);
    }

    // ── Connection Lifecycle ──────────────────────────────────────

    public synchronized LoginResult connect(String url, String account, String password, String otp, boolean rememberMe, String rawAddress)
            throws Exception {
        setState(ConnectionState.CONNECTING, null);
        this.originalAddress = (rawAddress != null && !rawAddress.isEmpty()) ? rawAddress : url;

        try {
            client.setBaseUrl(url);
            setState(ConnectionState.AUTHORIZING, null);
            LoginResult loginResult = client.login(account, password, otp, null, null);

            this.ds = new DownloadStation(client);

            setState(ConnectionState.FETCHING_INFO, null);
            try {
                this.ds.getInfo();
            } catch (NetworkError e) {
                // Preserve the type: callers fall back to QuickConnect / the next
                // candidate on network failures. Wrapping this as SynologyError
                // used to skip the fallback and drop straight to Login.
                throw e;
            } catch (SynologyError e) {
                throw new SynologyError(
                        "Connection failed: " + (e.getMessage() != null ? e.getMessage() : "No Download Station privileges"),
                        e.getCode(), e.getApiName(), null
                );
            }

            // Persist only after the endpoint fully validated (login + getInfo),
            // so a bad resolved URL never poisons the next cold start.
            this.credentials = new StoredCredentials(url, account, password, this.originalAddress);
            if (rememberMe && store != null) {
                store.saveCredentials(this.credentials);
            }

            this.reconnectAttempt = 0;
            startKeepalive();
            setState(ConnectionState.CONNECTED, null);

            if (store != null) {
                store.saveActiveSession(url, loginResult.sid);
            }
            return loginResult;
        } catch (Exception e) {
            setState(ConnectionState.ERROR, e);
            throw e;
        }
    }

    /** Stop the keepalive heartbeat without logging out (activity destroyed). */
    public void close() {
        stopKeepalive();
    }

    public synchronized void disconnect(boolean clearSaved) {
        stopKeepalive();
        try {
            client.logout();
        } catch (Exception ignored) {}

        this.ds = null;
        if (clearSaved) {
            this.credentials = null;
            if (store != null) {
                store.clearCredentials();
            }
        }
        if (store != null) {
            store.clearActiveSession();
        }
        setState(ConnectionState.DISCONNECTED, null);
    }

    public boolean tryRestore() {
        return tryRestore(null);
    }

    /**
     * Restores the saved session. For QuickConnect accounts the saved concrete
     * URL (last LAN/WAN/relay endpoint) is only trusted after a short probe —
     * a full login against a stale endpoint used to hang under
     * "Authorizing session..." for the whole 15 s+ timeout before QuickConnect
     * was even consulted. QuickConnect candidates are then tried in preference
     * order until one fully connects, with one re-resolution retry (the relay
     * tunnel / NAS is warm by then, which is why manual Connect used to work).
     */
    public boolean tryRestore(QuickConnectResolver.ProgressListener listener) {
        lastRestoreError = null;
        if (store == null) return false;
        StoredCredentials saved = store.loadCredentials();
        if (saved == null || saved.url == null || saved.url.isEmpty()) {
            return false;
        }
        int previousTimeoutMs = client.getDefaultTimeoutMs();
        client.setDefaultTimeoutMs(RESTORE_TIMEOUT_MS);
        try {
            return tryRestoreInternal(saved, listener);
        } finally {
            client.setDefaultTimeoutMs(previousTimeoutMs);
        }
    }

    private boolean tryRestoreInternal(StoredCredentials saved, QuickConnectResolver.ProgressListener listener) {
        if (!FormatUtils.isQuickConnectId(saved.originalAddress)) {
            try {
                connect(saved.url, saved.account, saved.password, null, true, saved.originalAddress);
                return true;
            } catch (Exception e) {
                lastRestoreError = describe(e);
                return false;
            }
        }

        Set<String> tried = new HashSet<>();
        Exception lastError = null;

        // 1. Saved endpoint, but only if it answers a short probe.
        notify(listener, "Checking saved NAS address...");
        if (endpointProbe.isReachable(saved.url)) {
            tried.add(saved.url);
            try {
                connect(saved.url, saved.account, saved.password, null, true, saved.originalAddress);
                return true;
            } catch (Exception e) {
                lastError = e;
                if (isAuthFailure(e)) {
                    lastRestoreError = describe(e);
                    return false;
                }
                notify(listener, "Saved address failed, switching to QuickConnect...");
            }
        } else {
            notify(listener, "Saved address unreachable, switching to QuickConnect...");
        }

        // 2. QuickConnect candidates in preference order; one re-resolution
        //    retry of the best candidate if everything failed.
        for (int round = 0; round < 2; round++) {
            List<String> candidates;
            try {
                candidates = quickConnectResolver.resolve(saved.originalAddress, listener);
            } catch (Exception e) {
                lastError = e;
                break;
            }
            if (candidates == null || candidates.isEmpty()) {
                break;
            }
            int limit = round == 0
                    ? Math.min(candidates.size(), MAX_RESTORE_CANDIDATES)
                    : 1;
            for (int i = 0; i < limit; i++) {
                String candidate = candidates.get(i);
                if (round == 0 && tried.contains(candidate)) {
                    continue;
                }
                tried.add(candidate);
                notify(listener, "Authorizing session...");
                try {
                    connect(candidate, saved.account, saved.password, null, true, saved.originalAddress);
                    return true;
                } catch (Exception e) {
                    lastError = e;
                    if (isAuthFailure(e)) {
                        lastRestoreError = describe(e);
                        return false;
                    }
                }
            }
        }

        lastRestoreError = lastError != null ? describe(lastError) : "Could not reach the NAS";
        return false;
    }

    private static void notify(QuickConnectResolver.ProgressListener listener, String status) {
        if (listener != null) listener.onStatus(status);
    }

    private static boolean isAuthFailure(Exception e) {
        return e instanceof SynologyError
                && (((SynologyError) e).isAuthError() || ((SynologyError) e).isOtpRequired());
    }

    private static String describe(Exception e) {
        String msg = e.getMessage();
        return msg != null && !msg.isEmpty() ? msg : e.getClass().getSimpleName();
    }

    // ── Resilient Request Wrapper ──────────────────────────────────

    public <T> T execute(Callable<T> operation) throws Exception {
        return execute(operation, 2);
    }

    public <T> T execute(Callable<T> operation, int maxRetries) throws Exception {
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                T result = operation.call();
                reconnectAttempt = 0;
                return result;
            } catch (NetworkError netErr) {
                if (attempt < maxRetries) {
                    long delay = Math.min(baseRetryDelayMs * (1L << attempt), 10000L);
                    sleepQuietly(delay);
                    continue;
                }
                // Exhausted retries — propagate error WITHOUT logging out!
                throw netErr;
            } catch (SynologyError synErr) {
                if (synErr.isSessionError()) {
                    if (attempt < maxRetries && tryReconnect()) {
                        continue;
                    }
                    setState(ConnectionState.DISCONNECTED, synErr);
                    throw synErr;
                }
                if (synErr.isAuthError()) {
                    throw synErr;
                }
                if (synErr.isTransient() && attempt < maxRetries) {
                    long delay = Math.min(baseRetryDelayMs * (1L << attempt), 5000L);
                    sleepQuietly(delay);
                    continue;
                }
                throw synErr;
            }
        }
        throw new IllegalStateException("Unreachable");
    }

    private synchronized boolean tryReconnect() {
        if (credentials == null || reconnectAttempt >= maxReconnectAttempts) {
            return false;
        }
        reconnectAttempt++;
        setState(ConnectionState.RECONNECTING, null);

        try {
            return loginAndUpdateSession(credentials.url, credentials.account, credentials.password, credentials.originalAddress, false);
        } catch (NetworkError netErr) {
            if (FormatUtils.isQuickConnectId(credentials.originalAddress)) {
                try {
                    List<String> candidates = quickConnectResolver.resolve(credentials.originalAddress, null);
                    if (candidates != null) {
                        int limit = Math.min(candidates.size(), MAX_RESTORE_CANDIDATES);
                        for (int i = 0; i < limit; i++) {
                            try {
                                return loginAndUpdateSession(candidates.get(i), credentials.account,
                                        credentials.password, credentials.originalAddress, true);
                            } catch (Exception candidateError) {
                                if (isAuthFailure(candidateError)) {
                                    throw candidateError;
                                }
                                // Try the next candidate.
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Fall through to normal retry/backoff
                }
            }
            if (reconnectAttempt >= maxReconnectAttempts) {
                setState(ConnectionState.ERROR, netErr);
                return false;
            }
            long delay = Math.min(baseRetryDelayMs * 2L * (1L << reconnectAttempt), 30000L);
            sleepQuietly(delay);
            return tryReconnect();
        } catch (Exception e) {
            if (reconnectAttempt >= maxReconnectAttempts) {
                setState(ConnectionState.ERROR, e);
                return false;
            }
            long delay = Math.min(baseRetryDelayMs * 2L * (1L << reconnectAttempt), 30000L);
            sleepQuietly(delay);
            return tryReconnect();
        }
    }

    private boolean loginAndUpdateSession(String targetUrl, String account, String password, String origAddress, boolean updateStoredCreds)
            throws SynologyError, NetworkError {
        client.setBaseUrl(targetUrl);
        LoginResult res = client.login(account, password, null, null, null);
        this.ds = new DownloadStation(client);
        // Validate the endpoint end-to-end before persisting it as the saved URL.
        this.ds.getInfo();
        if (updateStoredCreds) {
            this.credentials = new StoredCredentials(targetUrl, account, password, origAddress);
            if (store != null) {
                store.saveCredentials(this.credentials);
            }
        }
        if (store != null) {
            store.saveActiveSession(targetUrl, res.sid);
        }
        setState(ConnectionState.CONNECTED, null);
        reconnectAttempt = 0;
        return true;
    }

    // ── Keepalive ──────────────────────────────────────────────────

    private synchronized void startKeepalive() {
        stopKeepalive();
        keepaliveExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "SynologyKeepalive");
            t.setDaemon(true);
            return t;
        });
        keepaliveFuture = keepaliveExecutor.scheduleAtFixedRate(() -> {
            try {
                boolean alive = client.testSession();
                if (!alive) {
                    tryReconnect();
                }
            } catch (NetworkError ignored) {
                // Transient network warning, retry next tick
            }
        }, keepaliveIntervalMs, keepaliveIntervalMs, TimeUnit.MILLISECONDS);
    }

    private synchronized void stopKeepalive() {
        if (keepaliveFuture != null) {
            keepaliveFuture.cancel(true);
            keepaliveFuture = null;
        }
        if (keepaliveExecutor != null) {
            keepaliveExecutor.shutdownNow();
            keepaliveExecutor = null;
        }
    }

    private void setState(ConnectionState newState, Exception error) {
        ConnectionState prev = this.state;
        this.state = newState;
        for (StateListener l : listeners) {
            try {
                l.onStateChanged(newState, prev, error);
            } catch (Exception ignored) {}
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

