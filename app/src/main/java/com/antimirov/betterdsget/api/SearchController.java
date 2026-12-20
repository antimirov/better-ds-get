package com.antimirov.betterdsget.api;

import com.antimirov.betterdsget.api.Models.BtSearchPage;
import com.antimirov.betterdsget.api.Models.EngineStatus;
import com.antimirov.betterdsget.api.Models.SearchModule;
import com.antimirov.betterdsget.api.Models.SearchResultItem;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure Java controller for Download Station BT Search state, per-user enabled module filtering,
 * per-engine result synthesis, and sorting.
 */
public class SearchController {
    private final DownloadStation ds;
    /** Serializes startSearch calls so concurrent starts cannot orphan NAS tasks. */
    private final Object startLock = new Object();
    /** Serializes module loading without blocking stopSearch on network I/O. */
    private final Object modulesLock = new Object();
    /**
     * Bumped by every startSearch claim and by stopSearch. An in-flight start
     * whose generation no longer matches was stopped/superseded while the NAS
     * request was outstanding: it must clean up the task it created instead
     * of adopting it.
     */
    private long generation = 0;
    /** Monotonic poll sequence; a slower earlier poll must not overwrite a newer one. */
    private long pollSequence = 0;
    private long appliedPollSequence = 0;
    private String keyword = "";
    private String activeTaskId = null;
    private boolean searching = false;
    private boolean finished = true;
    private String sortBy = "seeds"; // "seeds" or "size"
    private boolean sortDesc = true;

    private List<SearchModule> modules = new ArrayList<>();
    private List<EngineStatus> engineStatuses = new ArrayList<>();
    private List<SearchResultItem> rawResults = new ArrayList<>();

    public SearchController(DownloadStation ds) {
        this.ds = ds;
    }

    public List<SearchModule> loadModules() throws SynologyError, NetworkError {
        synchronized (modulesLock) {
            // Network fetch outside the state lock so stopSearch()/getters
            // are not blocked behind it.
            List<SearchModule> loaded = ds.btSearchGetModules();
            synchronized (this) {
                this.modules = new ArrayList<>(loaded);
                List<EngineStatus> statuses = new ArrayList<>();
                for (SearchModule m : getEnabledModules()) {
                    statuses.add(new EngineStatus(m.id, m.title, "waiting", 0));
                }
                this.engineStatuses = statuses;
            }
            return loaded;
        }
    }

    public synchronized List<SearchModule> getEnabledModules() {
        List<SearchModule> enabled = new ArrayList<>();
        for (SearchModule m : modules) {
            if (m.enabled) {
                enabled.add(m);
            }
        }
        return enabled;
    }

    /**
     * Cleans up any previous search task first (preventing the NAS repeated-search 0-result bug),
     * initializes per-engine statuses for enabled modules only, and starts a new search with module="enabled".
     *
     * Single-flight: concurrent calls are serialized, so each start cleans up the
     * previous start's task before creating its own — no orphaned NAS tasks and
     * keyword/results always belong to the adopted task. If stopSearch() runs
     * while the start request is in flight, the just-created task is cleaned up
     * and not adopted; this method then returns {@code null}. On any failure the
     * controller is reset (not searching, finished, no active task) before the
     * exception propagates.
     *
     * @return the new NAS search task id, or {@code null} if stopped mid-start
     */
    public String startSearch(String query) throws SynologyError, NetworkError {
        if (query == null || query.trim().isEmpty()) {
            throw new IllegalArgumentException("Search query cannot be empty");
        }
        String cleanQuery = query.trim();

        synchronized (startLock) {
            boolean modulesEmpty;
            synchronized (this) {
                modulesEmpty = modules.isEmpty();
            }
            if (modulesEmpty) {
                try {
                    loadModules();
                } catch (Exception ignored) {}
            }

            final long gen;
            final String oldTaskId;
            synchronized (this) {
                gen = ++generation;
                oldTaskId = this.activeTaskId;
                this.activeTaskId = null;
                this.keyword = cleanQuery;
                this.searching = true;
                this.finished = false;
                this.rawResults = new ArrayList<>();
                this.appliedPollSequence = this.pollSequence;

                List<EngineStatus> initStatuses = new ArrayList<>();
                for (SearchModule m : getEnabledModules()) {
                    initStatuses.add(new EngineStatus(m.id, m.title, "searching", 0));
                }
                this.engineStatuses = initStatuses;
            }

            try {
                // Crucial: await cleanup of previous search task BEFORE starting a new one
                if (oldTaskId != null && !oldTaskId.isEmpty()) {
                    try {
                        ds.btSearchClean(oldTaskId);
                    } catch (Exception ignored) {}
                }

                synchronized (this) {
                    if (gen != generation) {
                        return null; // stopped while cleaning up; don't create a task
                    }
                }

                String newTaskId = ds.btSearchStart(cleanQuery, "enabled");
                if (newTaskId == null || newTaskId.isEmpty()) {
                    throw new SynologyError("Failed to start search task", -1);
                }

                synchronized (this) {
                    if (gen == generation) {
                        this.activeTaskId = newTaskId;
                        return newTaskId;
                    }
                }
                // Stopped/superseded while the start request was in flight:
                // clean the task we just created instead of adopting it.
                try {
                    ds.btSearchClean(newTaskId);
                } catch (Exception ignored) {}
                return null;
            } catch (SynologyError | NetworkError | RuntimeException e) {
                synchronized (this) {
                    if (gen == generation) {
                        resetAfterFailedStartLocked();
                    }
                }
                throw e;
            }
        }
    }

    /** Caller must hold the state lock. */
    private void resetAfterFailedStartLocked() {
        this.activeTaskId = null;
        this.searching = false;
        this.finished = true;
        for (EngineStatus es : engineStatuses) {
            es.status = "finished";
        }
    }

    /**
     * Polls up to 300 results from the NAS and updates per-engine item counts and completion statuses.
     */
    public BtSearchPage pollOnce() throws SynologyError, NetworkError {
        final String tid;
        final long gen;
        final long seq;
        synchronized (this) {
            tid = this.activeTaskId;
            if (!searching || tid == null || tid.isEmpty()) {
                return new BtSearchPage(rawResults.size(), 0, finished, getSortedResults());
            }
            gen = generation;
            seq = ++pollSequence;
        }

        BtSearchPage page = ds.btSearchList(tid, 0, 300);

        synchronized (this) {
            if (gen != generation || !tid.equals(this.activeTaskId)) {
                // Stale poll response from a cancelled/superseded search
                return page;
            }
            if (seq < appliedPollSequence) {
                // A newer poll already applied its results; don't regress.
                return page;
            }
            appliedPollSequence = seq;
            this.rawResults = new ArrayList<>(page.items);

            // Count items per module ID and module title
            Map<String, Integer> counts = new HashMap<>();
            for (SearchResultItem item : page.items) {
                if (!item.moduleId.isEmpty()) {
                    counts.put(item.moduleId, counts.getOrDefault(item.moduleId, 0) + 1);
                }
                if (!item.moduleTitle.isEmpty() && !item.moduleTitle.equals(item.moduleId)) {
                    counts.put(item.moduleTitle, counts.getOrDefault(item.moduleTitle, 0) + 1);
                }
            }

            for (EngineStatus es : engineStatuses) {
                int count = counts.getOrDefault(es.module, counts.getOrDefault(es.moduleTitle, 0));
                es.items = Math.max(es.items, count);
                if (page.finished || es.isDone() || count > 0) {
                    es.status = "finished";
                } else {
                    es.status = "searching";
                }
            }

            if (page.finished) {
                this.finished = true;
            }
        }
        return page;
    }

    public void stopSearch() {
        String tid;
        synchronized (this) {
            // Invalidate any in-flight start/poll: the start will clean up
            // the task it creates instead of adopting it.
            generation++;
            tid = this.activeTaskId;
            this.activeTaskId = null;
            this.searching = false;
            this.finished = true;
        }
        if (tid != null && !tid.isEmpty()) {
            try {
                ds.btSearchClean(tid);
            } catch (Exception ignored) {}
        }
    }

    public void clearSearch() {
        stopSearch();
        synchronized (this) {
            this.keyword = "";
            this.rawResults.clear();
        }
    }

    public synchronized void setSort(String sortBy, boolean sortDesc) {
        this.sortBy = sortBy != null ? sortBy : "seeds";
        this.sortDesc = sortDesc;
    }

    public synchronized void toggleSort(String field) {
        if (field.equals(this.sortBy)) {
            this.sortDesc = !this.sortDesc;
        } else {
            this.sortBy = field;
            this.sortDesc = true;
        }
    }

    public synchronized String getSortBy() {
        return sortBy;
    }

    public synchronized boolean isSortDesc() {
        return sortDesc;
    }

    public synchronized boolean isSearching() {
        return searching;
    }

    public synchronized boolean isFinished() {
        return finished;
    }

    public synchronized String getKeyword() {
        return keyword;
    }

    public synchronized String getActiveTaskId() {
        return activeTaskId;
    }

    public synchronized List<EngineStatus> getEngineStatuses() {
        return new ArrayList<>(engineStatuses);
    }

    public synchronized int getDoneEngineCount() {
        int done = 0;
        for (EngineStatus e : engineStatuses) {
            if (e.isDone()) done++;
        }
        return done;
    }

    public synchronized List<SearchResultItem> getSortedResults() {
        List<SearchResultItem> copy = new ArrayList<>(rawResults);
        Comparator<SearchResultItem> cmp;
        if ("size".equalsIgnoreCase(sortBy)) {
            cmp = Comparator.comparingLong(a -> a.size);
        } else {
            cmp = Comparator.comparingInt(a -> a.seeds);
        }
        if (sortDesc) {
            cmp = cmp.reversed();
        }
        Collections.sort(copy, cmp);
        return copy;
    }
}

