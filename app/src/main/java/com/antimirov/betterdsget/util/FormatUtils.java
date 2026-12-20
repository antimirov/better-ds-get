package com.antimirov.betterdsget.util;

import com.antimirov.betterdsget.api.Models.TaskItem;

import java.util.Locale;

/**
 * Pure formatting and URL utility functions used across UI and background services.
 */
public final class FormatUtils {
    private FormatUtils() {}

    public static String formatBytes(long bytes) {
        if (bytes <= 0) return "0 B";
        final String[] units = {"B", "KB", "MB", "GB", "TB"};
        int unitIndex = (int) (Math.log(bytes) / Math.log(1024));
        unitIndex = Math.min(unitIndex, units.length - 1);
        double value = bytes / Math.pow(1024, unitIndex);
        if (unitIndex == 0) {
            return bytes + " B";
        }
        String formatted = String.format(Locale.US, "%.2f", value);
        // Strip trailing zeroes cleanly like JS parseFloat(toFixed(2))
        if (formatted.indexOf('.') > 0) {
            formatted = formatted.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return formatted + " " + units[unitIndex];
    }

    public static String formatSpeed(long bytesPerSec) {
        if (bytesPerSec <= 0) return "0 KB/s";
        if (bytesPerSec > 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.1f KB/s", bytesPerSec / 1024.0);
    }

    public static String formatEta(long seconds) {
        if (seconds < 0) return "Unknown";
        if (seconds == 0) return "Finished";
        long d = seconds / (3600 * 24);
        long h = (seconds % (3600 * 24)) / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;

        StringBuilder sb = new StringBuilder();
        if (d > 0) sb.append(d).append("d ");
        if (h > 0) sb.append(h).append("h ");
        if (m > 0) sb.append(m).append("m ");
        if (s > 0) sb.append(s).append("s");
        String res = sb.toString().trim();
        return res.isEmpty() ? "0s" : res;
    }

    public static String formatPieces(TaskItem info) {
        if ("finished".equals(info.status)) {
            return info.totalPieces > 0
                    ? info.totalPieces + " / " + info.totalPieces
                    : "All complete";
        }
        if (info.downloadedPieces == 0 && info.sizeDownloaded > 0 && !"hash_checking".equals(info.status)) {
            return "Unknown (DSM quirk)";
        }
        String pieceSizeStr = info.pieceLength > 0 ? " x " + formatBytes(info.pieceLength) : "";
        String totalStr = info.totalPieces > 0 ? String.valueOf(info.totalPieces) : "?";
        return info.downloadedPieces + " / " + totalStr + pieceSizeStr;
    }

    public static String formatConnectedPeers(TaskItem info) {
        if ("paused".equals(info.status) || "finished".equals(info.status)) {
            int seeds = Math.max(info.connectedSeeder, info.unconnectedSeeder);
            int peers = Math.max(info.connectedLeecher, info.unconnectedPeers);
            return seeds + " seeds / " + peers + " peers";
        }
        return info.connectedSeeder + " seeds / " + info.connectedLeecher + " leechers";
    }

    public static int computeTotalPeers(TaskItem info) {
        if (info.totalPeers > 0) return info.totalPeers;
        return info.connectedSeeder + info.connectedLeecher;
    }

    public static double computeRatioPercentage(long sizeDownloaded, long sizeUploaded) {
        if (sizeDownloaded <= 0 || sizeUploaded <= 0) return 0.0;
        return (sizeUploaded * 100.0) / sizeDownloaded;
    }

    public static String formatRatio(long sizeDownloaded, long sizeUploaded, int maxRatioPercent) {
        String base = (sizeDownloaded <= 0 && sizeUploaded > 0)
                ? "—"
                : String.format(Locale.US, "%.1f%%", computeRatioPercentage(sizeDownloaded, sizeUploaded));
        if (maxRatioPercent > 0) {
            return base + " (Max: " + maxRatioPercent + "%)";
        }
        if (maxRatioPercent == 0) {
            return base + " (Max: Unlimited)";
        }
        return base;
    }

    public static String formatRatioCompact(long sizeDownloaded, long sizeUploaded, int maxRatioPercent) {
        String base = (sizeDownloaded <= 0 && sizeUploaded > 0)
                ? "—"
                : String.format(Locale.US, "%.1f%%", computeRatioPercentage(sizeDownloaded, sizeUploaded));
        if (maxRatioPercent > 0) {
            return base + " / " + maxRatioPercent + "%";
        }
        return base;
    }

    public static String maskSid(String sid) {
        if (sid == null || sid.isEmpty()) return "N/A";
        if (sid.length() <= 8) return "****";
        return sid.substring(0, 4) + "..." + sid.substring(sid.length() - 4);
    }

    public static boolean isQuickConnectId(String input) {
        if (input == null) return false;
        String trimmed = input.trim();
        return !trimmed.isEmpty()
                && !trimmed.contains(".")
                && !trimmed.contains(":")
                && !trimmed.contains("/")
                && !trimmed.toLowerCase(Locale.US).startsWith("http");
    }

    /**
     * Normalizes a user-typed direct NAS address to a URL.
     *
     * An explicit scheme is honoured as typed. Without one, HTTPS is the
     * default so credentials are never sent in cleartext by accident:
     * bare host -&gt; {@code https://host:5001}, explicit {@code :5000}
     * (DSM's HTTP port) -&gt; {@code http://host:5000}, explicit
     * {@code :5001} or any other port -&gt; {@code https://}. To use
     * cleartext on a non-5000 port, type {@code http://} explicitly.
     * IPv6 literals ({@code [::1]}, {@code [::1]:5000}, bare {@code ::1})
     * and a trailing path are preserved.
     */
    public static String normalizeDirectUrl(String input) {
        if (input == null) return "";
        String formatted = input.trim().replaceAll("/+$", "");
        if (formatted.isEmpty()) return "";
        if (formatted.matches("(?i)^https?://.*")) {
            return formatted;
        }

        int slash = formatted.indexOf('/');
        String authority = slash >= 0 ? formatted.substring(0, slash) : formatted;
        String path = slash >= 0 ? formatted.substring(slash) : "";

        String userInfo = "";
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            userInfo = authority.substring(0, at + 1);
            authority = authority.substring(at + 1);
        }
        if (authority.isEmpty()) return "";

        String host;
        String port = null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) return "https://" + userInfo + authority + path;
            host = authority.substring(0, close + 1);
            String rest = authority.substring(close + 1);
            if (rest.startsWith(":") && rest.length() > 1) {
                port = rest.substring(1);
            }
        } else if (authority.indexOf(':') != authority.lastIndexOf(':')) {
            // Bare IPv6 literal without brackets or port, e.g. ::1
            host = "[" + authority + "]";
        } else if (authority.contains(":")) {
            int colon = authority.indexOf(':');
            host = authority.substring(0, colon);
            port = authority.substring(colon + 1);
        } else {
            host = authority;
        }
        if (host.isEmpty()) return "";

        if (port == null || port.isEmpty()) {
            return "https://" + userInfo + host + ":5001" + path;
        }
        if (!port.matches("\\d+")) {
            // Not a numeric port (e.g. host:abc): don't invent one.
            return "https://" + userInfo + host + ":" + port + path;
        }
        String scheme = "5000".equals(port) ? "http" : "https";
        return scheme + "://" + userInfo + host + ":" + port + path;
    }

    public static String stripLeadingSlash(String path) {
        if (path == null) return null;
        return path.startsWith("/") ? path.substring(1) : path;
    }
}

