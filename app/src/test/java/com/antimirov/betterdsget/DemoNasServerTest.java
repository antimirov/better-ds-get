package com.antimirov.betterdsget;

import com.antimirov.betterdsget.api.DemoNasServer;
import com.antimirov.betterdsget.api.DownloadStation;
import com.antimirov.betterdsget.api.Models.BtSearchPage;
import com.antimirov.betterdsget.api.Models.SearchModule;
import com.antimirov.betterdsget.api.Models.TaskItem;
import com.antimirov.betterdsget.api.Models.TaskListResult;
import com.antimirov.betterdsget.api.SynologyClient;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * End-to-end test of the in-process DemoNasServer using the real SynologyClient and DownloadStation.
 */
public class DemoNasServerTest {
    private DemoNasServer server;
    private SynologyClient client;

    @Before
    public void setUp() throws Exception {
        server = new DemoNasServer();
        String baseUrl = server.start();
        client = new SynologyClient(baseUrl);
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    public void testDemoLoginTasksAndSearch() throws Exception {
        client.login("demo", "demo", null, null, null);
        assertTrue(client.isAuthenticated());

        DownloadStation ds = new DownloadStation(client);
        TaskListResult list = ds.listTasks(0, -1, Arrays.asList("detail", "transfer", "tracker", "peer"), 5000);
        assertNotNull(list);
        assertEquals(4, list.tasks.size());
        assertEquals("downloading", list.tasks.get(0).status);

        // Pause and resume first task
        String firstId = list.tasks.get(0).id;
        ds.pauseTasks(Collections.singletonList(firstId));
        TaskItem paused = ds.getTaskInfo(Collections.singletonList(firstId), Arrays.asList("detail", "transfer")).get(0);
        assertEquals("paused", paused.status);

        ds.resumeTasks(Collections.singletonList(firstId));
        TaskItem resumed = ds.getTaskInfo(Collections.singletonList(firstId), Arrays.asList("detail", "transfer")).get(0);
        assertEquals("downloading", resumed.status);

        // Search modules and results
        List<SearchModule> modules = ds.btSearchGetModules();
        assertEquals(2, modules.size());
        String searchId = ds.btSearchStart("ubuntu", "all");
        assertNotNull(searchId);
        BtSearchPage page = ds.btSearchList(searchId, 0, 50);
        assertTrue(page.finished);
        assertFalse(page.items.isEmpty());

        // Delete a task
        ds.deleteTasks(Collections.singletonList(firstId), false);
        TaskListResult afterDelete = ds.listTasks(0, -1, Collections.singletonList("transfer"), 5000);
        assertEquals(3, afterDelete.tasks.size());
    }
}
