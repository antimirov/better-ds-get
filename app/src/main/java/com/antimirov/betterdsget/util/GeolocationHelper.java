package com.antimirov.betterdsget.util;

import android.content.Context;

import com.antimirov.betterdsget.R;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * Offline geolocation utility for mapping peer/tracker IP addresses and hostnames to country flags.
 * Uses a bundled CC0 IPv4-to-country binary table ({@code R.raw.ipv4_country}) with O(log N)
 * binary search and zero third-party network requests.
 */
public final class GeolocationHelper {
    public static class GeoInfo {
        public final String countryCode;
        public final String country;
        public final String flag;

        public GeoInfo(String countryCode, String country) {
            this.countryCode = countryCode;
            this.country = country;
            this.flag = getFlagEmoji(countryCode);
        }
    }

    private static final class IpTable {
        final int[] starts;
        final int[] ends;
        final short[] codes;

        IpTable(int[] starts, int[] ends, short[] codes) {
            this.starts = starts;
            this.ends = ends;
            this.codes = codes;
        }

        String lookup(int ipv4) {
            int lo = 0;
            int hi = starts.length - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                int cmpStart = Integer.compareUnsigned(ipv4, starts[mid]);
                if (cmpStart < 0) {
                    hi = mid - 1;
                } else if (Integer.compareUnsigned(ipv4, ends[mid]) > 0) {
                    lo = mid + 1;
                } else {
                    short packed = codes[mid];
                    char c1 = (char) ((packed >>> 8) & 0xFF);
                    char c2 = (char) (packed & 0xFF);
                    return new String(new char[]{c1, c2});
                }
            }
            return null;
        }
    }

    private static final Map<String, GeoInfo> CACHE = new ConcurrentHashMap<>();
    private static volatile IpTable ipTable;
    private static volatile Context appContext;

    private GeolocationHelper() {}

    /** Registers the application context so the bundled GeoIP table can be loaded lazily. */
    public static void init(Context context) {
        if (context != null) {
            appContext = context.getApplicationContext();
            ensureLoaded();
        }
    }

    /** Loads the gzipped IP4D table from an arbitrary stream (also used by JVM unit tests). */
    public static void loadFromGzipStream(InputStream gzipStream) throws IOException {
        if (gzipStream == null) return;
        byte[] raw;
        try (GZIPInputStream gis = new GZIPInputStream(new BufferedInputStream(gzipStream, 16384));
             ByteArrayOutputStream baos = new ByteArrayOutputStream(2 * 1024 * 1024)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = gis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            raw = baos.toByteArray();
        }
        if (raw.length < 8
                || raw[0] != 'I' || raw[1] != 'P' || raw[2] != '4' || raw[3] != 'D') {
            throw new IOException("Invalid IP4D GeoIP header");
        }
        int count = ((raw[4] & 0xFF) << 24)
                | ((raw[5] & 0xFF) << 16)
                | ((raw[6] & 0xFF) << 8)
                | (raw[7] & 0xFF);
        int[] starts = new int[count];
        int[] ends = new int[count];
        short[] codes = new short[count];

        int pos = 8;
        long prevStart = 0L;
        for (int i = 0; i < count; i++) {
            long delta = 0L;
            int shift = 0;
            while (true) {
                int b = raw[pos++] & 0xFF;
                delta |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
            }
            long span = 0L;
            shift = 0;
            while (true) {
                int b = raw[pos++] & 0xFF;
                span |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
            }
            int c1 = raw[pos++] & 0xFF;
            int c2 = raw[pos++] & 0xFF;

            long start = prevStart + delta;
            long end = start + span;
            starts[i] = (int) start;
            ends[i] = (int) end;
            codes[i] = (short) ((c1 << 8) | c2);
            prevStart = start;
        }
        ipTable = new IpTable(starts, ends, codes);
    }

    private static synchronized void ensureLoaded() {
        if (ipTable != null || appContext == null) return;
        try (InputStream is = appContext.getResources().openRawResource(R.raw.ipv4_country)) {
            loadFromGzipStream(is);
        } catch (Exception ignored) {
            // Non-critical helper
        }
    }

    /**
     * Converts an ISO 3166-1 alpha-2 country code (e.g., "US", "NL") to a regional flag emoji ("🇺🇸", "🇳🇱").
     */
    public static String getFlagEmoji(String countryCode) {
        if (countryCode == null || countryCode.length() != 2) {
            return "";
        }
        String upper = countryCode.toUpperCase(Locale.US);
        char c1 = upper.charAt(0);
        char c2 = upper.charAt(1);
        if (c1 < 'A' || c1 > 'Z' || c2 < 'A' || c2 > 'Z') {
            return "";
        }
        int first = 0x1F1E6 + (c1 - 'A');
        int second = 0x1F1E6 + (c2 - 'A');
        return new String(Character.toChars(first)) + new String(Character.toChars(second));
    }

    public static GeoInfo getCached(String ipOrHost) {
        if (ipOrHost == null) return null;
        return CACHE.get(ipOrHost);
    }

    public static GeoInfo lookupIpCountry(String ipOrHost) {
        if (ipOrHost == null || ipOrHost.isEmpty()
                || "127.0.0.1".equals(ipOrHost) || "::1".equals(ipOrHost) || "localhost".equalsIgnoreCase(ipOrHost)) {
            return null;
        }
        GeoInfo cached = CACHE.get(ipOrHost);
        if (cached != null) return cached;

        IpTable table = ipTable;
        if (table == null) {
            ensureLoaded();
            table = ipTable;
            if (table == null) return null;
        }

        Integer ipv4 = parseIpv4Literal(ipOrHost);
        if (ipv4 == null) {
            ipv4 = resolveHostnameToIpv4(ipOrHost);
        }
        if (ipv4 == null || isPrivateOrReservedIpv4(ipv4)) return null;

        String cc = table.lookup(ipv4);
        if (cc == null || cc.length() != 2) return null;

        String countryName = new Locale("", cc).getDisplayCountry(Locale.US);
        GeoInfo info = new GeoInfo(cc, countryName != null && !countryName.isEmpty() ? countryName : cc);
        CACHE.put(ipOrHost, info);
        return info;
    }

    static boolean isPrivateOrReservedIpv4(int ipv4) {
        int a = (ipv4 >>> 24) & 0xFF;
        int b = (ipv4 >>> 16) & 0xFF;
        return a == 0
                || a == 10
                || a == 127
                || (a == 100 && b >= 64 && b <= 127)
                || (a == 169 && b == 254)
                || (a == 172 && b >= 16 && b <= 31)
                || (a == 192 && b == 168)
                || a >= 224;
    }

    static Integer parseIpv4Literal(String text) {
        if (text == null || text.isEmpty()) return null;
        String s = text.trim();
        // Handle IPv4-mapped IPv6 literals like "::ffff:8.8.8.8"
        if (s.regionMatches(true, 0, "::ffff:", 0, 7)) {
            s = s.substring(7);
        }
        int parts = 0;
        int acc = 0;
        int octet = 0;
        int digits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                octet = octet * 10 + (c - '0');
                if (octet > 255) return null;
                digits++;
            } else if (c == '.') {
                if (digits == 0 || parts >= 3) return null;
                acc = (acc << 8) | octet;
                parts++;
                octet = 0;
                digits = 0;
            } else {
                return null;
            }
        }
        if (digits == 0 || parts != 3) return null;
        return (acc << 8) | octet;
    }

    private static Integer resolveHostnameToIpv4(String host) {
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            for (InetAddress addr : addrs) {
                if (addr instanceof Inet4Address) {
                    byte[] b = addr.getAddress();
                    return ((b[0] & 0xFF) << 24)
                            | ((b[1] & 0xFF) << 16)
                            | ((b[2] & 0xFF) << 8)
                            | (b[3] & 0xFF);
                }
            }
        } catch (Exception ignored) {
            // Non-critical helper
        }
        return null;
    }
}

