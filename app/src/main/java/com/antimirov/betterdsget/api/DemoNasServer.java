package com.antimirov.betterdsget.api;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight, in-process loopback-only Synology Download Station server for Demo Mode.
 * Allows users and Google Play reviewers to explore every screen (tasks, live progress,
 * task details, offline GeoIP flags, pause/resume/delete, BT search, and folder picker)
 * without needing a live Synology NAS.
 */
public final class DemoNasServer {

    private static final class DemoTask {
        final String id;
        final String title;
        final long size;
        volatile long downloaded;
        volatile long uploaded;
        volatile long speedDownload;
        volatile long speedUpload;
        volatile String status;
        volatile String destination;
        final long createTime;
        volatile long completedTime;
        final int totalPieces;

        DemoTask(String id, String title, long size, long downloaded, long uploaded,
                 long speedDownload, long speedUpload, String status, String destination,
                 long createTime, long completedTime, int totalPieces) {
            this.id = id;
            this.title = title;
            this.size = size;
            this.downloaded = downloaded;
            this.uploaded = uploaded;
            this.speedDownload = speedDownload;
            this.speedUpload = speedUpload;
            this.status = status;
            this.destination = destination;
            this.createTime = createTime;
            this.completedTime = completedTime;
            this.totalPieces = totalPieces;
        }
    }

    private final List<DemoTask> tasks = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger nextTaskId = new AtomicInteger(100);
    private volatile String defaultDestination = "downloads";
    private volatile String lastSearchQuery = "ubuntu";
    private ServerSocket serverSocket;
    private ExecutorService executor;

    public DemoNasServer() {
        long nowSec = System.currentTimeMillis() / 1000L;
        tasks.add(new DemoTask(
                "dbid_1",
                "ubuntu-24.04.2-desktop-amd64.iso",
                6_100_000_000L,
                3_904_000_000L,
                1_120_000_000L,
                4_850_000L,
                620_000L,
                "downloading",
                "downloads/linux",
                nowSec - 1800,
                0,
                2327
        ));
        tasks.add(new DemoTask(
                "dbid_2",
                "debian-12.9.0-amd64-netinst.iso",
                662_000_000L,
                662_000_000L,
                940_000_000L,
                0L,
                285_000L,
                "seeding",
                "downloads/linux",
                nowSec - 7200,
                nowSec - 6400,
                631
        ));
        tasks.add(new DemoTask(
                "dbid_3",
                "blender-4.3.2-linux-x64.tar.xz",
                368_000_000L,
                128_800_000L,
                24_000_000L,
                0L,
                0L,
                "paused",
                "downloads",
                nowSec - 3600,
                0,
                351
        ));
        tasks.add(new DemoTask(
                "dbid_4",
                "LibreOffice_25.2.1_Linux_x86-64.tar.gz",
                214_000_000L,
                214_000_000L,
                310_000_000L,
                0L,
                0L,
                "finished",
                "downloads",
                nowSec - 86400,
                nowSec - 85900,
                204
        ));
    }

    public synchronized String start() throws IOException {
        if (running.get() && serverSocket != null && !serverSocket.isClosed()) {
            return getBaseUrl();
        }
        serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        running.set(true);
        executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "DemoNasServer");
            t.setDaemon(true);
            return t;
        });
        executor.execute(this::acceptLoop);
        return getBaseUrl();
    }

    public String getBaseUrl() {
        return serverSocket != null ? "http://127.0.0.1:" + serverSocket.getLocalPort() : "";
    }

    public synchronized void stop() {
        running.set(false);
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket client = serverSocket.accept();
                executor.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (!running.get()) break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String fullPath = parts.length > 1 ? parts[1] : "/";

            int contentLength = 0;
            String contentType = "";
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                String lower = line.toLowerCase(Locale.US);
                if (lower.startsWith("content-length:")) {
                    try {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    } catch (NumberFormatException ignored) {
                    }
                } else if (lower.startsWith("content-type:")) {
                    contentType = line.substring(13).trim();
                }
            }

            Map<String, String> params = new LinkedHashMap<>();
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                parseQuery(fullPath.substring(qIdx + 1), params);
            }
            if ("POST".equalsIgnoreCase(method) && contentLength > 0 && contentLength < 1_000_000) {
                char[] bodyChars = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = reader.read(bodyChars, read, contentLength - read);
                    if (n < 0) break;
                    read += n;
                }
                String body = new String(bodyChars, 0, read);
                if (contentType.toLowerCase(Locale.US).contains("application/x-www-form-urlencoded")) {
                    parseQuery(body, params);
                }
            }

            JSONObject resp = routeApi(params);
            byte[] jsonBytes = resp.toString().getBytes(StandardCharsets.UTF_8);
            OutputStream out = s.getOutputStream();
            String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + jsonBytes.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
            out.write(jsonBytes);
            out.flush();
        } catch (Exception ignored) {
        }
    }

    private static void parseQuery(String query, Map<String, String> out) {
        if (query == null || query.isEmpty()) return;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    out.put(k, v);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private JSONObject routeApi(Map<String, String> p) throws Exception {
        String api = p.getOrDefault("api", "");
        String method = p.getOrDefault("method", "");

        if ("SYNO.API.Info".equals(api)) {
            return ok(buildApiInfo());
        }
        if ("SYNO.API.Auth".equals(api)) {
            if ("logout".equals(method)) return ok(new JSONObject());
            return ok(new JSONObject().put("sid", "DEMO_SESSION_TOKEN"));
        }
        if ("SYNO.Core.Desktop.Timeout".equals(api)) {
            return ok(new JSONObject().put("timeout", 60));
        }
        if ("SYNO.DownloadStation.Info".equals(api)) {
            if ("getconfig".equals(method)) {
                return ok(new JSONObject().put("default_destination", defaultDestination));
            }
            if ("setserverconfig".equals(method)) {
                String dest = p.get("default_destination");
                if (dest != null && !dest.isEmpty()) defaultDestination = dest;
                return ok(new JSONObject());
            }
            return ok(new JSONObject().put("version_string", "3.9.9-Demo").put("is_manager", true));
        }
        if ("SYNO.DownloadStation2.Settings.BT".equals(api)) {
            return ok(new JSONObject().put("seeding_ratio", 150));
        }
        if ("SYNO.DownloadStation.Statistic".equals(api)) {
            long dl = 0;
            long ul = 0;
            for (DemoTask t : tasks) {
                if ("downloading".equals(t.status)) dl += t.speedDownload;
                if ("downloading".equals(t.status) || "seeding".equals(t.status)) ul += t.speedUpload;
            }
            return ok(new JSONObject().put("speed_download", dl).put("speed_upload", ul));
        }
        if ("SYNO.DownloadStation.Task".equals(api)) {
            return handleTaskApi(method, p);
        }
        if ("SYNO.DownloadStation.BTSearch".equals(api)) {
            return handleBtSearchApi(method, p);
        }
        if ("SYNO.DownloadStation2.Task.BT.File".equals(api)) {
            if ("set".equals(method)) return ok(new JSONObject());
            return ok(new JSONObject().put("items", buildDemoFiles()));
        }
        if ("SYNO.FileStation.List".equals(api)) {
            return handleFileStation(method, p);
        }
        return ok(new JSONObject());
    }

    private JSONObject handleTaskApi(String method, Map<String, String> p) throws Exception {
        if ("list".equals(method) || "getinfo".equals(method)) {
            // Tick active downloads slightly so live progress is visible
            for (DemoTask t : tasks) {
                if ("downloading".equals(t.status)) {
                    t.downloaded = Math.min(t.size, t.downloaded + 14_500_000L);
                    t.uploaded += 1_800_000L;
                    if (t.downloaded >= t.size) {
                        t.status = "seeding";
                        t.speedDownload = 0;
                        t.completedTime = System.currentTimeMillis() / 1000L;
                    }
                }
            }
            String filterId = p.get("id");
            JSONArray arr = new JSONArray();
            for (DemoTask t : tasks) {
                if (filterId != null && !filterId.isEmpty() && !filterId.contains(t.id)) continue;
                arr.put(taskToJson(t));
            }
            return ok(new JSONObject().put("total", arr.length()).put("offset", 0).put("tasks", arr));
        }
        if ("pause".equals(method)) {
            String ids = p.getOrDefault("id", "");
            JSONArray res = new JSONArray();
            for (DemoTask t : tasks) {
                if (ids.contains(t.id)) {
                    t.status = "paused";
                    t.speedDownload = 0;
                    t.speedUpload = 0;
                    res.put(new JSONObject().put("id", t.id).put("error", 0));
                }
            }
            return ok(res);
        }
        if ("resume".equals(method)) {
            String ids = p.getOrDefault("id", "");
            JSONArray res = new JSONArray();
            for (DemoTask t : tasks) {
                if (ids.contains(t.id)) {
                    t.status = t.downloaded >= t.size ? "seeding" : "downloading";
                    if ("downloading".equals(t.status)) t.speedDownload = 3_600_000L;
                    t.speedUpload = 240_000L;
                    res.put(new JSONObject().put("id", t.id).put("error", 0));
                }
            }
            return ok(res);
        }
        if ("delete".equals(method)) {
            String ids = p.getOrDefault("id", "");
            List<DemoTask> toRemove = new ArrayList<>();
            JSONArray res = new JSONArray();
            for (DemoTask t : tasks) {
                if (ids.contains(t.id)) {
                    toRemove.add(t);
                    res.put(new JSONObject().put("id", t.id).put("error", 0));
                }
            }
            tasks.removeAll(toRemove);
            return ok(res);
        }
        if ("create".equals(method)) {
            String uri = p.getOrDefault("uri", "linux-distro-demo.iso");
            String dest = p.getOrDefault("destination", defaultDestination);
            String title = uri.contains("dn=")
                    ? uri.substring(uri.indexOf("dn=") + 3).split("&")[0]
                    : "demo-download-" + nextTaskId.get() + ".iso";
            if (title.isEmpty()) title = "demo-download.iso";
            String id = "dbid_" + nextTaskId.incrementAndGet();
            tasks.add(0, new DemoTask(
                    id, title, 1_450_000_000L, 42_000_000L, 4_000_000L,
                    5_100_000L, 320_000L, "downloading",
                    dest.isEmpty() ? defaultDestination : dest,
                    System.currentTimeMillis() / 1000L, 0, 553
            ));
            return ok(new JSONObject());
        }
        return ok(new JSONObject());
    }

    private JSONObject handleBtSearchApi(String method, Map<String, String> p) throws Exception {
        if ("getModule".equals(method)) {
            JSONArray mods = new JSONArray();
            mods.put(new JSONObject().put("id", "linuxtracker").put("title", "LinuxTracker (Demo)").put("enabled", true));
            mods.put(new JSONObject().put("id", "fosstorrents").put("title", "FOSS Torrents (Demo)").put("enabled", true));
            return ok(new JSONObject().put("modules", mods));
        }
        if ("start".equals(method)) {
            lastSearchQuery = p.getOrDefault("keyword", "linux");
            return ok(new JSONObject().put("taskid", "demo_search_1"));
        }
        if ("list".equals(method)) {
            String q = lastSearchQuery != null && !lastSearchQuery.trim().isEmpty()
                    ? lastSearchQuery.trim() : "Linux";
            JSONArray items = new JSONArray();
            items.put(new JSONObject()
                    .put("id", 1)
                    .put("title", q + " — Ubuntu 24.04.2 LTS Desktop (64-bit ISO)")
                    .put("size", "6100000000")
                    .put("seeds", 1842)
                    .put("leechs", 94)
                    .put("module_id", "linuxtracker")
                    .put("module_title", "LinuxTracker (Demo)")
                    .put("download_uri", "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Ubuntu-24.04.2-LTS.iso"));
            items.put(new JSONObject()
                    .put("id", 2)
                    .put("title", q + " — Fedora Workstation 41 Live (x86_64 ISO)")
                    .put("size", "2480000000")
                    .put("seeds", 915)
                    .put("leechs", 41)
                    .put("module_id", "fosstorrents")
                    .put("module_title", "FOSS Torrents (Demo)")
                    .put("download_uri", "magnet:?xt=urn:btih:abcdef0123456789abcdef0123456789abcdef01&dn=Fedora-Workstation-41.iso"));
            items.put(new JSONObject()
                    .put("id", 3)
                    .put("title", q + " — Arch Linux 2026.12.01 (x86_64 ISO)")
                    .put("size", "1180000000")
                    .put("seeds", 640)
                    .put("leechs", 28)
                    .put("module_id", "linuxtracker")
                    .put("module_title", "LinuxTracker (Demo)")
                    .put("download_uri", "magnet:?xt=urn:btih:fedcba9876543210fedcba9876543210fedcba98&dn=archlinux-2026.12.01.iso"));
            return ok(new JSONObject().put("finished", true).put("total", items.length()).put("offset", 0).put("items", items));
        }
        return ok(new JSONObject());
    }

    private JSONObject handleFileStation(String method, Map<String, String> p) throws Exception {
        if ("list_share".equals(method)) {
            JSONArray shares = new JSONArray();
            shares.put(new JSONObject().put("name", "downloads").put("path", "/downloads").put("isdir", true));
            shares.put(new JSONObject().put("name", "public").put("path", "/public").put("isdir", true));
            return ok(new JSONObject().put("shares", shares));
        }
        String folderPath = p.getOrDefault("folder_path", "/downloads");
        JSONArray files = new JSONArray();
        if ("/downloads".equals(folderPath)) {
            files.put(new JSONObject().put("name", "linux").put("path", "/downloads/linux").put("isdir", true));
            files.put(new JSONObject().put("name", "iso").put("path", "/downloads/iso").put("isdir", true));
        }
        return ok(new JSONObject().put("files", files));
    }

    private JSONObject taskToJson(DemoTask t) throws Exception {
        int donePieces = t.size > 0 ? (int) Math.min(t.totalPieces, (t.downloaded * t.totalPieces) / t.size) : 0;
        JSONObject detail = new JSONObject()
                .put("destination", t.destination)
                .put("uri", "magnet:?xt=urn:btih:demo&dn=" + t.title)
                .put("create_time", t.createTime)
                .put("completed_time", t.completedTime)
                .put("connected_seeders", "paused".equals(t.status) ? 0 : 18)
                .put("connected_leechers", "downloading".equals(t.status) ? 6 : 2)
                .put("total_peers", 42)
                .put("total_pieces", t.totalPieces);
        JSONObject transfer = new JSONObject()
                .put("size_downloaded", t.downloaded)
                .put("size_uploaded", t.uploaded)
                .put("speed_download", t.speedDownload)
                .put("speed_upload", t.speedUpload)
                .put("downloaded_pieces", donePieces);
        JSONArray trackers = new JSONArray();
        trackers.put(new JSONObject()
                .put("url", "https://185.125.190.56:6969/announce")
                .put("status", "Success")
                .put("seeds", 1240)
                .put("peers", 68));
        trackers.put(new JSONObject()
                .put("url", "udp://130.89.148.77:6969/announce")
                .put("status", "Success")
                .put("seeds", 412)
                .put("peers", 19));
        JSONArray peers = new JSONArray();
        peers.put(new JSONObject().put("address", "185.125.190.56").put("agent", "Transmission 4.0").put("progress", 1.0)
                .put("speed_download", 2_400_000L).put("speed_upload", 120_000L));
        peers.put(new JSONObject().put("address", "130.89.148.77").put("agent", "qBittorrent 5.0").put("progress", 1.0)
                .put("speed_download", 1_650_000L).put("speed_upload", 95_000L));
        peers.put(new JSONObject().put("address", "45.79.112.203").put("agent", "Deluge 2.1").put("progress", 0.72)
                .put("speed_download", 800_000L).put("speed_upload", 405_000L));

        JSONObject additional = new JSONObject()
                .put("detail", detail)
                .put("transfer", transfer)
                .put("tracker", trackers)
                .put("peer", peers)
                .put("file", buildDemoFiles());

        return new JSONObject()
                .put("id", t.id)
                .put("title", t.title)
                .put("size", t.size)
                .put("status", t.status)
                .put("type", "bt")
                .put("username", "demo")
                .put("additional", additional);
    }

    private JSONArray buildDemoFiles() throws Exception {
        JSONArray files = new JSONArray();
        files.put(new JSONObject().put("index", 0).put("filename", "ubuntu-24.04.2-desktop-amd64.iso")
                .put("size", 6_099_000_000L).put("size_downloaded", 3_903_000_000L)
                .put("priority", "normal").put("wanted", true));
        files.put(new JSONObject().put("index", 1).put("filename", "SHA256SUMS")
                .put("size", 1_000_000L).put("size_downloaded", 1_000_000L)
                .put("priority", "high").put("wanted", true));
        return files;
    }

    private JSONObject buildApiInfo() throws Exception {
        JSONObject data = new JSONObject();
        data.put("SYNO.API.Auth", apiEntry("auth.cgi", 1, 7));
        data.put("SYNO.Core.Desktop.Timeout", apiEntry("entry.cgi", 1, 1));
        data.put("SYNO.FileStation.List", apiEntry("entry.cgi", 1, 2));
        data.put("SYNO.DownloadStation.Info", apiEntry("DownloadStation/info.cgi", 1, 2));
        data.put("SYNO.DownloadStation.Statistic", apiEntry("DownloadStation/statistic.cgi", 1, 1));
        data.put("SYNO.DownloadStation.Task", apiEntry("DownloadStation/task.cgi", 1, 3));
        data.put("SYNO.DownloadStation.BTSearch", apiEntry("DownloadStation/btsearch.cgi", 1, 1));
        data.put("SYNO.DownloadStation2.Settings.BT", apiEntry("entry.cgi", 1, 2));
        data.put("SYNO.DownloadStation2.Task.BT.File", apiEntry("entry.cgi", 1, 2));
        return data;
    }

    private static JSONObject apiEntry(String path, int min, int max) throws Exception {
        return new JSONObject().put("path", path).put("minVersion", min).put("maxVersion", max);
    }

    private static JSONObject ok(Object data) throws Exception {
        return new JSONObject().put("success", true).put("data", data);
    }
}
