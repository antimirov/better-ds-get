package com.antimirov.betterdsget;

import com.antimirov.betterdsget.api.DownloadStation;
import com.antimirov.betterdsget.api.Models.BtSearchPage;
import com.antimirov.betterdsget.api.Models.SearchModule;
import com.antimirov.betterdsget.api.Models.SearchResultItem;
import com.antimirov.betterdsget.api.Models.TaskItem;
import com.antimirov.betterdsget.api.Models.TaskListResult;
import com.antimirov.betterdsget.api.NetworkError;
import com.antimirov.betterdsget.api.SearchController;
import com.antimirov.betterdsget.api.SynologyClient;
import com.antimirov.betterdsget.api.SynologyError;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Regression tests for issues #12 (SearchController start failure/race) and
 * #13 (clear failed tasks misses DS2 error statuses). Uses a fake
 * DownloadStation subclass, so no network/MockWebServer is needed.
 */
public class SearchControllerRaceTest {

    /** Controllable fake: records cleans, can block/fail start and list. */
    static class FakeDs extends DownloadStation {
        final List<String> cleaned = Collections.synchronizedList(new ArrayList<>());
        final List<String> startedKeywords = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger startCount = new AtomicInteger();
        volatile Exception startFailure = null;
        volatile String startReturnOverride = null;
        volatile CountDownLatch startEntered = null;
        volatile CountDownLatch startRelease = null;
        volatile int blockOnStartCall = -1; // 1-based call number to block
        volatile CountDownLatch listEntered = null;
        volatile CountDownLatch listRelease = null;
        volatile int blockOnListCall = -1;
        final AtomicInteger listCount = new AtomicInteger();
        volatile List<TaskItem> tasksToList = new ArrayList<>();
        volatile List<String> deletedIds = null;

        FakeDs() {
            super(new SynologyClient(""));
        }

        @Override
        public List<SearchModule> btSearchGetModules() {
            return Collections.singletonList(
                    new SearchModule("tpb", "The Pirate Bay", true, true));
        }

        @Override
        public String btSearchStart(String keyword, String module)
                throws SynologyError, NetworkError {
            int call = startCount.incrementAndGet();
            startedKeywords.add(keyword);
            if (call == blockOnStartCall) {
                if (startEntered != null) startEntered.countDown();
                await(startRelease);
            }
            if (startFailure != null) {
                if (startFailure instanceof SynologyError) throw (SynologyError) startFailure;
                if (startFailure instanceof NetworkError) throw (NetworkError) startFailure;
                throw new RuntimeException(startFailure);
            }
            if (startReturnOverride != null) return startReturnOverride;
            return "TASK_" + call;
        }

        @Override
        public void btSearchClean(String taskId) {
            cleaned.add(taskId);
        }

        @Override
        public BtSearchPage btSearchList(String taskId, int offset, int limit) {
            int call = listCount.incrementAndGet();
            if (call == blockOnListCall) {
                if (listEntered != null) listEntered.countDown();
                await(listRelease);
                return pageOf("Old result");
            }
            return pageOf("New result");
        }

        @Override
        public TaskListResult listTasks(int offset, int limit,
                                        List<String> additional, int timeoutMs) {
            return new TaskListResult(tasksToList.size(), 0, tasksToList);
        }

        @Override
        public void deleteTasks(List<String> ids, boolean forceComplete) {
            deletedIds = new ArrayList<>(ids);
        }

        private static BtSearchPage pageOf(String title) {
            SearchResultItem item = new SearchResultItem(
                    title, 1000L, 10, 1, 0, "magnet:?x", "", "tpb", "The Pirate Bay", "");
            return new BtSearchPage(1, 0, false, Collections.singletonList(item));
        }

        private static void await(CountDownLatch latch) {
            if (latch == null) return;
            try {
                if (!latch.await(10, TimeUnit.SECONDS)) {
                    throw new RuntimeException("latch timeout");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }
    }

    private static TaskItem taskWithNumericStatus(String id, int statusCode) throws Exception {
        JSONObject raw = new JSONObject();
        raw.put("id", id);
        raw.put("title", id);
        raw.put("status", statusCode);
        return DownloadStation.normalizeTask(raw);
    }

    private static TaskItem taskWithStatus(String id, String status) {
        TaskItem t = new TaskItem();
        t.id = id;
        t.title = id;
        t.status = status;
        return t;
    }

    // ── #12: start failure resets state ─────────────────────────────

    @Test
    public void testStartFailureResetsStateAndCleansOldTask() throws Exception {
        FakeDs ds = new FakeDs();
        SearchController controller = new SearchController(ds);
        assertEquals("TASK_1", controller.startSearch("first"));
        assertTrue(controller.isSearching());

        ds.startFailure = new NetworkError("boom", NetworkError.Category.NETWORK);
        try {
            controller.startSearch("second");
            fail("expected NetworkError");
        } catch (NetworkError expected) {
            // expected
        }
        assertFalse("must not spin forever after failed start", controller.isSearching());
        assertTrue(controller.isFinished());
        assertNull(controller.getActiveTaskId());
        assertEquals("old task must have been cleaned before the failed start",
                Collections.singletonList("TASK_1"), ds.cleaned);
        // Polling after failure is a no-op, not a poll of the dead task.
        BtSearchPage page = controller.pollOnce();
        assertTrue(page.finished);
        assertEquals(0, ds.listCount.get());
    }

    @Test
    public void testEmptyTaskIdResetsState() throws Exception {
        FakeDs ds = new FakeDs();
        ds.startReturnOverride = "";
        SearchController controller = new SearchController(ds);
        try {
            controller.startSearch("query");
            fail("expected SynologyError");
        } catch (SynologyError expected) {
            // expected
        }
        assertFalse(controller.isSearching());
        assertTrue(controller.isFinished());
        assertNull(controller.getActiveTaskId());
    }

    // ── #12: stop during in-flight start ───────────────────────────

    @Test
    public void testStopDuringStartCleansCreatedTask() throws Exception {
        FakeDs ds = new FakeDs();
        ds.blockOnStartCall = 1;
        ds.startEntered = new CountDownLatch(1);
        ds.startRelease = new CountDownLatch(1);
        SearchController controller = new SearchController(ds);

        AtomicReference<String> result = new AtomicReference<>("unset");
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread starter = new Thread(() -> {
            try {
                result.set(controller.startSearch("ubuntu"));
            } catch (Throwable t) {
                error.set(t);
            }
        });
        starter.start();
        assertTrue(ds.startEntered.await(10, TimeUnit.SECONDS));

        controller.stopSearch();
        ds.startRelease.countDown();
        starter.join(10000);
        assertFalse(starter.isAlive());
        assertNull("start should not throw when stopped: " + error.get(), error.get());
        assertNull("stopped start must not adopt the created task", result.get());
        assertEquals("just-created task must be cleaned, not orphaned",
                Collections.singletonList("TASK_1"), ds.cleaned);
        assertFalse(controller.isSearching());
        assertTrue(controller.isFinished());
        assertNull(controller.getActiveTaskId());
    }

    // ── #12: concurrent starts ──────────────────────────────────────

    @Test
    public void testConcurrentStartsDoNotOrphanTasks() throws Exception {
        FakeDs ds = new FakeDs();
        ds.blockOnStartCall = 1;
        ds.startEntered = new CountDownLatch(1);
        ds.startRelease = new CountDownLatch(1);
        SearchController controller = new SearchController(ds);

        AtomicReference<String> first = new AtomicReference<>();
        AtomicReference<String> second = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread t1 = new Thread(() -> {
            try {
                first.set(controller.startSearch("first query"));
            } catch (Throwable t) {
                error.set(t);
            }
        });
        Thread t2 = new Thread(() -> {
            try {
                second.set(controller.startSearch("second query"));
            } catch (Throwable t) {
                error.set(t);
            }
        });
        t1.start();
        assertTrue(ds.startEntered.await(10, TimeUnit.SECONDS));
        t2.start();
        // Give t2 a chance to (incorrectly) race ahead if starts weren't serialized.
        Thread.sleep(200);
        assertEquals("second start must wait for the first (single-flight)",
                1, ds.startCount.get());
        ds.startRelease.countDown();
        t1.join(10000);
        t2.join(10000);
        assertFalse(t1.isAlive());
        assertFalse(t2.isAlive());
        assertNull("no start should throw: " + error.get(), error.get());
        assertEquals("TASK_1", first.get());
        assertEquals("TASK_2", second.get());
        assertEquals("first task cleaned by second start, none orphaned",
                Collections.singletonList("TASK_1"), ds.cleaned);
        assertEquals("TASK_2", controller.getActiveTaskId());
        assertEquals("second query", controller.getKeyword());
        assertTrue(controller.isSearching());
    }

    // ── #12: out-of-order polls ─────────────────────────────────────

    @Test
    public void testOutOfOrderPollDoesNotOverwriteNewerResults() throws Exception {
        FakeDs ds = new FakeDs();
        SearchController controller = new SearchController(ds);
        controller.startSearch("query");

        ds.blockOnListCall = 1;
        ds.listEntered = new CountDownLatch(1);
        ds.listRelease = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread slowPoll = new Thread(() -> {
            try {
                controller.pollOnce();
            } catch (Throwable t) {
                error.set(t);
            }
        });
        slowPoll.start();
        assertTrue(ds.listEntered.await(10, TimeUnit.SECONDS));

        // Newer poll completes first and applies its results.
        controller.pollOnce();
        assertEquals("New result", controller.getSortedResults().get(0).title);

        // Older poll returns afterwards; its stale results must not apply.
        ds.listRelease.countDown();
        slowPoll.join(10000);
        assertFalse(slowPoll.isAlive());
        assertNull("poll should not throw: " + error.get(), error.get());
        assertEquals(1, controller.getSortedResults().size());
        assertEquals("New result", controller.getSortedResults().get(0).title);
    }

    // ── #13: clear failed tasks ─────────────────────────────────────

    @Test
    public void testClearErrorTasksMatchesAllNumericErrorStatuses() throws Exception {
        FakeDs ds = new FakeDs();
        List<TaskItem> tasks = new ArrayList<>();
        // Every numeric DS2 error code 100-116.
        for (int code = 100; code <= 116; code++) {
            tasks.add(taskWithNumericStatus("err_" + code, code));
        }
        // Legacy string statuses.
        tasks.add(taskWithStatus("legacy_error", "error"));
        tasks.add(taskWithStatus("legacy_error_broken", "error_broken"));
        // Non-error statuses that must survive, incl. seeding/finished.
        tasks.add(taskWithNumericStatus("waiting", 1));
        tasks.add(taskWithNumericStatus("downloading", 2));
        tasks.add(taskWithNumericStatus("paused", 3));
        tasks.add(taskWithNumericStatus("finished", 5));
        tasks.add(taskWithNumericStatus("seeding", 8));
        tasks.add(taskWithStatus("extracting", "extracting"));
        ds.tasksToList = tasks;

        int cleared = ds.clearErrorTasks();
        assertEquals(17 + 2, cleared);
        assertEquals(17 + 2, ds.deletedIds.size());
        for (int code = 100; code <= 116; code++) {
            assertTrue("status code " + code + " must be cleared",
                    ds.deletedIds.contains("err_" + code));
        }
        assertTrue(ds.deletedIds.contains("legacy_error_broken"));
        for (String survivor : Arrays.asList(
                "waiting", "downloading", "paused", "finished", "seeding", "extracting")) {
            assertFalse(survivor + " must not be cleared", ds.deletedIds.contains(survivor));
        }
    }

    @Test
    public void testIsErrorStatusSet() {
        for (int code = 100; code <= 116; code++) {
            String status = DownloadStation.STATUS_MAP.get(code);
            assertTrue(code + " -> " + status, DownloadStation.isErrorStatus(status));
        }
        assertFalse(DownloadStation.isErrorStatus("finished"));
        assertFalse(DownloadStation.isErrorStatus("seeding"));
        assertFalse(DownloadStation.isErrorStatus("downloading"));
        assertFalse(DownloadStation.isErrorStatus(null));
        assertFalse(DownloadStation.isErrorStatus(""));
    }

    @Test
    public void testClearCompletedTasksOnlyFinished() throws Exception {
        FakeDs ds = new FakeDs();
        ds.tasksToList = Arrays.asList(
                taskWithNumericStatus("done1", 5),
                taskWithStatus("done2", "finished"),
                taskWithNumericStatus("seeding", 8),
                taskWithNumericStatus("downloading", 2),
                taskWithNumericStatus("failed", 104));
        int cleared = ds.clearCompletedTasks();
        assertEquals(2, cleared);
        assertEquals(Arrays.asList("done1", "done2"), ds.deletedIds);
    }
}
